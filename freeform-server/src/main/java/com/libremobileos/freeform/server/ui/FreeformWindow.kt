package com.libremobileos.freeform.server.ui

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Insets
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.graphics.PixelFormat
import android.graphics.BLASTBufferQueue
import android.os.Binder
import android.os.Handler
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.Slog
import android.view.Display
import android.view.DisplayInfo
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceControl
import android.view.WindowManager
import android.window.ScreenCaptureInternal
import com.android.internal.policy.ScreenDecorationsUtils
import com.android.internal.util.ScreenshotHelper
import com.android.internal.util.ScreenshotRequest
import com.android.server.LocalServices
import com.android.server.ServiceThread
import com.android.server.wm.LMOFreeformImeHelper
import com.android.server.wm.LMOFreeformWindows
import com.android.server.wm.WindowManagerInternal
import com.libremobileos.freeform.ILMOFreeformDisplayCallback
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.IslandWindows
import com.libremobileos.freeform.server.LMOFreeformServiceHolder
import com.libremobileos.freeform.server.SystemServiceHolder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** An app that is on its way into a mini window: its last image, and whom to tell once that is up. */
class PulledTask(val image: Bitmap?, val covered: Runnable)

class FreeformWindow(
    private val handler: Handler,
    val context: Context,
    private val appConfig: AppConfig,
    val freeformConfig: FreeformConfig,
    /** The Dynamic Bar covers the window until its app has drawn. */
    private val fromIsland: Boolean = false,
    /** The launcher has pulled a full screen app into the corner, where this takes over from it. */
    private val pulled: PulledTask? = null,
): ILMOFreeformDisplayCallback.Stub(), FreeformStage.Callback,
    WindowManagerInternal.DisplaySecureContentListener {

    val packageName get() = appConfig.packageName
    /** Whether it is on screen to stay. */
    val isOpen get() = !isClosing
    var freeformTaskStackListener: FreeformTaskStackListener? = null
    val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    val windowManagerInt = LocalServices.getService(WindowManagerInternal::class.java)
    private var resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
    private var stage: FreeformStage? = null
    private var appMenu: FreeformMenu? = null
    private val screenshotHelper by lazy { ScreenshotHelper(context) }
    var displayId = Display.INVALID_DISPLAY
        private set
    private var screenWidth = 0f
    private var screenHeight = 0f
    private val defaultDisplayInfo = DisplayInfo()
    private val lastConfig = Configuration(context.resources.configuration)
    // The freeform display draws here for the whole life of the window, and the layer is
    // shown by the stage.
    private var contentSurfaceControl: SurfaceControl? = null
    private var contentBufferQueue: BLASTBufferQueue? = null
    private var contentSurface: Surface? = null
    private val insetsOwner = Binder()
    private var isDisplayRequested = false
    // The veil, or the Dynamic Bar, covers the content until the app draws its first frame.
    private var isAwaitingFirstFrame = false
    private val revealContentRunnable = Runnable {
        // Whatever was started went elsewhere or nowhere: nothing will ever show here.
        if (!isRelaunching && isWithoutApp()) destroy("no app came") else revealContent()
    }
    // Set from force stopping the app to restart it until it is launched again.
    private var isRestarting = false
    // Set from launching the app again until its first frame, which must not be the empty one
    // the display draws once the app is gone.
    private var isRelaunching = false
    private var hasTopFocus = false
    @Volatile private var isClosing = false
    private var isHiddenForRecents = false
    private var isSecure = false
    // The app is going full screen: its last frame stays up until it is there.
    private var isMaximizing = false
    // The Dynamic Bar still waits for the window.
    private var isIslandWaiting = fromIsland
    // The launcher still has the task on screen: it may only move once that let go of it.
    private var isTaskHeld = pulled != null
    private val takeTaskRunnable = Runnable { takeTask() }
    // Set when the task went away on its own, so closing only has to animate the window out.
    private var isTaskRemoved = false
    private val finishCloseRunnable = Runnable {
        stage?.release()
        if (isTaskRemoved) destroy("onTaskRemoved", shouldRemoveTask = true)
        else if (isSidebarAllApps()) removeTask()
        else moveTaskHome()
    }
    private val focusChangeListener = WindowManagerInternal.WindowFocusChangeListener {
        val id = displayId
        if (id == Display.INVALID_DISPLAY) return@WindowFocusChangeListener
        val focused = windowManagerInt.topFocusedDisplayId == id
        // The IME can only be up while this display has the top focus, so any IME request left
        // when gaining or losing it is stale.
        if (hasTopFocus != focused) {
            dlog(TAG, "top focus ${if (focused) "entered" else "left"} display $id")
            LMOFreeformImeHelper.clearImeRequests(id)
            handler.post { stage?.setFocused(focused) }
        }
        hasTopFocus = focused
    }
    private val configReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val newConfig = context.resources.configuration
            val diff = lastConfig.diff(newConfig)
            lastConfig.setTo(newConfig)
            if (diff and LOOK_CONFIG_CHANGES != 0) {
                dlog(TAG, "config changed: ${Configuration.configurationDiffToString(diff)}")
                onLookChanged(diff)
            }
        }
    }
    // Set once the task went back to the default display, which then must not remove it.
    private var isTaskMovedHome = false
    private val destroyRunnable = Runnable { destroy("destroyRunnable", !isTaskMovedHome) }
    // Blocking ATM/DM calls go here so the window thread keeps draining input.
    private val workerThread =
        ServiceThread("FreeformWindow", Process.THREAD_PRIORITY_DISPLAY, false /*allowIo*/)
            .apply { start() }
    private val workerHandler = workerThread.threadHandler
    private val releaseDisplayRunnable = Runnable {
        runCatching {
            LMOFreeformServiceHolder.releaseFreeform(this@FreeformWindow)
        }.onFailure { exception ->
            Slog.e(TAG, "releaseFreeform failed", exception)
        }
        handler.post {
            stage?.release()
            releaseContentSurface()
        }
        workerThread.quitSafely()
    }
    
    private var appIcon: Drawable? = null
    private var isInitialized = false

    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val displayListener = object : DisplayManager.DisplayListener {
        private val info = DisplayInfo()

        override fun onDisplayAdded(displayId: Int) {}

        override fun onDisplayRemoved(displayId: Int) {}

        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            if (!displayManager.getDisplay(displayId).getDisplayInfo(info)) return
            val width = info.logicalWidth.toFloat()
            val height = info.logicalHeight.toFloat()
            if (width == screenWidth && height == screenHeight) return
            dlog(TAG, "default display changed: ${info.logicalWidth}x${info.logicalHeight}")
            screenWidth = width
            screenHeight = height
            dismissAppMenu(false)
            stage?.move { onScreenChanged(width, height) }
            onShapeChanged()
        }
    }

    companion object {
        private const val TAG = "LMOFreeform/FreeformWindow"
        private const val FREEFORM_PACKAGE = "com.libremobileos.freeform"
        private const val WINDOW_DESTROY_WAIT_MS = 10000L
        // How long closing may take, in case its animation never ends.
        private const val CLOSE_TIMEOUT_MS = 2000L
        // How long an app gets to show up full screen before the window over it goes.
        private const val FULL_SCREEN_HANDOVER_MS = 300L
        private const val BACKDROP_TIMEOUT_MS = 200L
        private const val FIRST_FRAME_TIMEOUT_MS = 2000L
        private const val TASK_HELD_TIMEOUT_MS = 1500L
        // A few frames for the window to be on screen.
        private const val SHOW_DELAY_MS = 50L
        // Room the app leaves for the dots and the line, dp on screen.
        private const val TOP_INSET_DP = 24f
        private const val BOTTOM_INSET_DP = 16f
        private const val SIDEBAR_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APP_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        // Long enough for the transition that moves the task off this display to finish.
        private const val DISPLAY_RELEASE_DELAY_MS = 500L
        private const val LOOK_CONFIG_CHANGES = ActivityInfo.CONFIG_UI_MODE or
                ActivityInfo.CONFIG_DENSITY or ActivityInfo.CONFIG_FONT_SCALE or
                ActivityInfo.CONFIG_ASSETS_PATHS
    }

    init {
        if (LMOFreeformServiceHolder.ping()) {
            Slog.i(TAG, "FreeformWindow init")
            extractPackageInfo()
            populateFreeformConfig()
            handler.post {
                if (openWindow()) {
                    isInitialized = true
                } else {
                    destroy("init:openWindow failed")
                }
            }
        } else {
            Slog.e(TAG, "FreeformWindow init failed: service not running")
            destroy("init:service not running")
        }
    }

    override fun onDisplayPaused() {
        //NOT USED
    }

    override fun onDisplayResumed() {
        //NOT USED
    }

    override fun onDisplayStopped() {
        //NOT USED
    }

    /**
     * Called in system handler
     */
    private fun createContentSurface(): Boolean {
        val sc = SurfaceControl.Builder()
            .setName("LMOFreeform content ${getFreeformId()}")
            .setBLASTLayer()
            .setHidden(false)
            .setCallsite("FreeformWindow.createContentSurface")
            .build()
        val bufferQueue = BLASTBufferQueue("LMOFreeform ${getFreeformId()}",
            false /* updateDestinationFrame */)
        contentSurfaceControl = sc
        contentBufferQueue = bufferQueue
        bufferQueue.update(sc, freeformConfig.freeformWidth, freeformConfig.freeformHeight,
            PixelFormat.RGBA_8888)
        isAwaitingFirstFrame = awaitFirstFrame()
        contentSurface = bufferQueue.createSurface()
        return contentSurface?.isValid == true
    }

    /**
     * Called in system handler
     */
    private fun releaseContentSurface() {
        isAwaitingFirstFrame = false
        handler.removeCallbacks(revealContentRunnable)
        contentSurface?.release()
        contentSurface = null
        contentBufferQueue?.clearSyncTransaction()
        contentBufferQueue?.destroy()
        contentBufferQueue = null
        contentSurfaceControl?.let { SurfaceControl.Transaction().remove(it).apply() }
        contentSurfaceControl = null
    }

    /**
     * Holds back the next frame of the display until [onFirstFrame].
     */
    private fun awaitFirstFrame(): Boolean {
        val bufferQueue = contentBufferQueue ?: return false
        return bufferQueue.syncNextTransaction { t ->
            t.apply()
            handler.post { onFirstFrame() }
        }
    }

    /**
     * Called in system handler
     */
    private fun onFirstFrame() {
        if (!isAwaitingFirstFrame) return
        if ((isRelaunching || isIslandWaiting || pulled != null) && isWithoutApp()) {
            awaitFirstFrame()
            return
        }
        revealContent()
    }

    private fun isWithoutApp() = (freeformTaskStackListener?.taskId ?: -1) == -1

    /**
     * Uncovers the app once it drew, or after a while if it does not.
     * Called in system handler
     */
    private fun revealContent() {
        handler.removeCallbacks(revealContentRunnable)
        if (!isAwaitingFirstFrame) return
        isAwaitingFirstFrame = false
        isRelaunching = false
        contentBufferQueue?.clearSyncTransaction()
        stage?.hideVeil()
        if (isIslandWaiting) {
            isIslandWaiting = false
            stage?.move { show() }
            handler.postDelayed({ IslandWindows.onShown(appConfig.packageName) }, SHOW_DELAY_MS)
        }
    }

    override fun onDisplayAdd(displayId: Int) {
        Slog.i(TAG, "onDisplayAdd displayId=$displayId, $appConfig")
        handler.post {
            if (isClosing || this.displayId != Display.INVALID_DISPLAY) return@post
            if (displayId == Display.INVALID_DISPLAY) {
                destroy("onDisplayAdd:display unavailable")
                return@post
            }
            this.displayId = displayId
            setContentInsets()
            val listener = FreeformTaskStackListener(displayId, this)
            freeformTaskStackListener = listener
            if (!isTaskHeld) launch(listener)
        }
    }

    private fun launch(listener: FreeformTaskStackListener) {
        val id = displayId
        workerHandler.post {
            if (isClosing) return@post
            val launched = runCatching { launchOnDisplay(id, listener) }
                .onFailure { Slog.e(TAG, "Could not launch the freeform task", it) }
                .getOrDefault(false)
            if (!launched) handler.post { destroy("onDisplayAdd:launch failed") }
        }
    }

    /** Whether it waits for [taskId] to leave the screen. */
    fun isWaitingFor(taskId: Int) = isTaskHeld && appConfig.taskId == taskId && isOpen

    /**
     * The task has left the screen, so it can come here.
     * Called in system handler
     */
    fun takeTask() {
        if (!isTaskHeld) return
        isTaskHeld = false
        handler.removeCallbacks(takeTaskRunnable)
        if (isClosing) return
        handler.removeCallbacks(revealContentRunnable)
        if (isAwaitingFirstFrame) handler.postDelayed(revealContentRunnable, FIRST_FRAME_TIMEOUT_MS)
        freeformTaskStackListener?.let { launch(it) }
    }

    /**
     * Called in worker handler
     */
    private fun launchOnDisplay(displayId: Int, listener: FreeformTaskStackListener): Boolean {
        val taskManager = SystemServiceHolder.activityTaskManager
        taskManager.registerTaskStackListener(listener)
        if (appConfig.taskId != -1) {
            dlog(TAG, "moving taskId=${appConfig.taskId} to freeform display")
            listener.taskId = appConfig.taskId
            val moved = runCatching { taskManager.moveRootTaskToDisplay(appConfig.taskId, displayId) }
                .onFailure { Slog.w(TAG, "Could not move task ${appConfig.taskId} to display $displayId", it) }
                .isSuccess
            if (moved) return true
            listener.taskId = -1
        }
        if (isClosing) return false
        if (appConfig.userId == -100) {
            return LMOFreeformServiceHolder.startPendingIntent(appConfig.pendingIntent, displayId)
        }
        return LMOFreeformServiceHolder.startApp(context, appConfig, displayId)
    }

    private fun startApp() {
        val id = displayId
        if (id == Display.INVALID_DISPLAY) {
            Slog.e(TAG, "cannot startApp: displayId not yet set!")
            return
        }
        workerHandler.post {
            if (isClosing) return@post
            if (!LMOFreeformServiceHolder.startApp(context, appConfig, id)) {
                handler.post { destroy("startApp failed") }
            }
        }
    }

    override fun onDisplayHasSecureWindowOnScreenChanged(displayId: Int, hasSecureWindowOnScreen: Boolean) {
        if (displayId != this.displayId) return;
        dlog(TAG, "onDisplayHasSecureWindowOnScreenChanged: $hasSecureWindowOnScreen")
        handler.post {
            isSecure = hasSecureWindowOnScreen
            stage?.setSecure(hasSecureWindowOnScreen)
        }
    }

    override fun onAppTouch(event: MotionEvent) {
        if (displayId != Display.INVALID_DISPLAY) {
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN)
            runCatching { LMOFreeformServiceHolder.touch(event, displayId) }
                .onFailure { Slog.w(TAG, "Could not forward touch to display $displayId", it) }
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) onUserInteraction()
    }

    override fun onReleased(action: CardAction) {
        when (action) {
            CardAction.MENU -> showAppMenu()
            CardAction.MAXIMIZE -> maximize()
            CardAction.CLOSE -> close()
            CardAction.NONE -> {}
        }
        if (action != CardAction.CLOSE) onUserInteraction()
    }

    override fun onSettled() {
        if (!isClosing) return
        handler.removeCallbacks(finishCloseRunnable)
        finishCloseRunnable.run()
    }

    private fun populateFreeformConfig() {
        context.display.getDisplayInfo(defaultDisplayInfo)
        screenWidth = defaultDisplayInfo.logicalWidth.toFloat()
        screenHeight = defaultDisplayInfo.logicalHeight.toFloat()
        measureContent(openBounds(density, screenWidth, screenHeight))
        val maxRefreshRate = context.display.supportedModes
            .maxOfOrNull { it.refreshRate } ?: defaultDisplayInfo.refreshRate
        freeformConfig.apply {
            refreshRate = maxRefreshRate
            presentationDeadlineNanos = if (maxRefreshRate > 0f) {
                (1_000_000_000L / maxRefreshRate).toLong()
            } else {
                defaultDisplayInfo.presentationDeadlineNanos
            }
            dlog(TAG, "populateFreeformConfig: $this")
        }
    }

    private val density get() = context.resources.displayMetrics.density

    /**
     * Gives the app a display as wide as the screen in the shape of [window], which shows it
     * scaled down. Resizing the window keeps its shape, so the app never notices.
     */
    private fun measureContent(window: CardRect) {
        val scale = min(min(screenWidth, screenHeight) / min(window.width, window.height),
            max(screenWidth, screenHeight) / max(window.width, window.height))
        freeformConfig.freeformWidth = (window.width * scale).roundToInt()
        freeformConfig.freeformHeight = (window.height * scale).roundToInt()
    }

    private fun newModel() = CardModel(density, screenWidth, screenHeight,
        openBounds(density, screenWidth, screenHeight),
        ScreenDecorationsUtils.getWindowCornerRadius(context))

    /**
     * Called in system handler
     */
    private fun openWindow(): Boolean {
        if (!createContentSurface()) {
            Slog.e(TAG, "createContentSurface failed")
            return false
        }
        val content = contentSurfaceControl ?: return false
        val newStage = FreeformStage(context, handler, windowManager, appConfig.packageName, appIcon,
            newModel(), this)
        stage = newStage
        runCatching {
            newStage.show(content, freeformConfig.freeformWidth, freeformConfig.freeformHeight)
            if (pulled != null) {
                newStage.showImage(pulled.image, veilColor(), pulled.covered)
                newStage.move { showMini() }
                handler.postDelayed(takeTaskRunnable, TASK_HELD_TIMEOUT_MS)
            } else if (!fromIsland) {
                // Behind the Dynamic Bar's card it only shows up once that can uncover it.
                if (isAwaitingFirstFrame) newStage.showVeil(veilColor())
                newStage.move { popIn() }
            }
            isDisplayRequested = true
            LMOFreeformServiceHolder.createDisplay(freeformConfig, appConfig, contentSurface, this)
            FreeformWindowManager.moveToTop(this)
            if (FreeformWindowManager.isHiddenForRecents()) updateHiddenForRecents(true)
            if (isAwaitingFirstFrame && !isTaskHeld) {
                handler.postDelayed(revealContentRunnable, FIRST_FRAME_TIMEOUT_MS)
            }
            displayManager.registerDisplayListener(displayListener, handler)
            windowManagerInt.registerDisplaySecureContentListener(this)
            windowManagerInt.registerWindowFocusChangeListener(focusChangeListener)
            context.registerReceiver(configReceiver,
                IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED), null, handler)
        }.onFailure {
            Slog.e(TAG, "openWindow failed", it)
            newStage.release()
            return false
        }
        return true
    }

    private fun veilColor() = context.getColor(
        if (context.resources.configuration.isNightModeActive)
            com.android.internal.R.color.system_surface_container_dark
        else com.android.internal.R.color.system_surface_container_light)

    /**
     * Called in system handler
     */
    private fun onLookChanged(diff: Int) {
        if (isClosing) return
        dismissAppMenu(false)
        resourceHolder = RemoteResourceHolder(context, FREEFORM_PACKAGE)
        if (diff and ActivityInfo.CONFIG_DENSITY != 0) {
            stage?.setModel(newModel())
            onShapeChanged()
        }
    }

    fun setHiddenForRecents(hidden: Boolean) {
        handler.post { updateHiddenForRecents(hidden) }
    }

    /**
     * Fades the window out while recents is shown and lets touches through to it.
     * Called in system handler
     */
    private fun updateHiddenForRecents(hidden: Boolean) {
        if (isClosing || isHiddenForRecents == hidden) return
        isHiddenForRecents = hidden
        if (hidden) dismissAppMenu()
        stage?.setTouchable(!hidden)
        stage?.move { this.hidden = hidden }
    }

    /**
     * Raises the window above the other freeform windows once the user interacted with it.
     * Called in system handler
     */
    private fun onUserInteraction() {
        if (isClosing || !FreeformWindowManager.moveToTop(this)) return
        dlog(TAG, "bring ${getFreeformId()} to front")
        stage?.raise()
    }

    /** The app was asked for again: shows its window large, above the others. */
    fun bringBack() {
        if (isClosing) return
        stage?.move { if (isMini) toggleMini() }
        onUserInteraction()
    }

    /**
     * The task went away without closing the window, e.g. the app finished or it was removed
     * from recents. Animate the window out like a closing one instead of dropping it.
     */
    fun onTaskRemoved() {
        handler.post {
            if (isRestarting) return@post
            if (isClosing) {
                destroy("onTaskRemoved", shouldRemoveTask = true)
                return@post
            }
            isTaskRemoved = true
            close()
        }
    }

    /** The mini form of the window, or back from it. */
    fun toggleMini() {
        stage?.move { toggleMini() }
    }

    /**
     * The app wants to be shown [landscape] or not.
     * Called in system handler
     */
    fun onAppOrientation(landscape: Boolean) {
        if (isClosing || isMaximizing) return
        val now = stage?.window ?: return
        val turned = turned(now, landscape, density, screenWidth, screenHeight)
        if (turned == now) return
        stage?.move { setWindow(turned) }
        onShapeChanged()
    }

    /**
     * Fits the display of the app to the shape of the window.
     * Called in system handler
     */
    private fun onShapeChanged() {
        measureContent(stage?.window ?: return)
        val width = freeformConfig.freeformWidth
        val height = freeformConfig.freeformHeight
        workerHandler.post {
            LMOFreeformServiceHolder.resizeFreeform(this, width, height, freeformConfig.densityDpi)
            handler.post {
                val sc = contentSurfaceControl ?: return@post
                contentBufferQueue?.update(sc, width, height, PixelFormat.RGBA_8888)
                stage?.setContentSize(width, height)
                setContentInsets()
            }
        }
    }

    /**
     * Called in system handler
     */
    private fun setContentInsets() {
        val id = displayId
        val window = stage?.window ?: return
        if (id == Display.INVALID_DISPLAY) return
        val width = freeformConfig.freeformWidth
        val height = freeformConfig.freeformHeight
        val scale = density * width / window.width
        workerHandler.post {
            LMOFreeformWindows.setInsets(id, insetsOwner, width, height,
                (TOP_INSET_DP * scale).roundToInt(), (BOTTOM_INSET_DP * scale).roundToInt())
        }
    }

    /**
     * Called in system handler
     */
    private fun showAppMenu() {
        if (isClosing || isSidebarAllApps()) return
        val bounds = stage?.bounds ?: return
        dismissAppMenu(false)
        appMenu = FreeformMenu(this, resourceHolder).also { it.show(bounds) }
    }

    /**
     * Called in system handler
     */
    private fun dismissAppMenu(animate: Boolean = true) {
        appMenu?.dismiss(animate)
        appMenu = null
    }

    /**
     * Moves the task to the default display while the window grows over it, which closes the
     * window.
     * Called in system handler
     */
    fun maximize() {
        val taskId = freeformTaskStackListener?.taskId ?: -1
        if (isClosing || isMaximizing) return
        if (taskId == -1) {
            Slog.e(TAG, "taskId is -1, cannot move")
            stage?.move { backToWindow() }
            return
        }
        isMaximizing = true
        dismissAppMenu()
        stage?.move { maximize() }
        workerHandler.post {
            val screen = runCatching { stage?.captureBackdrop() }
                .onFailure { Slog.w(TAG, "No backdrop: $it") }.getOrNull()
            val color = veilColor()
            handler.runWithScissors({ stage?.showBackdrop(screen, color) }, BACKDROP_TIMEOUT_MS)
            runCatching {
                // The display is empty as soon as the app leaves.
                LMOFreeformServiceHolder.setFreeformFrozen(this, true)
                SystemServiceHolder.activityTaskManager.moveRootTaskToDisplay(taskId, Display.DEFAULT_DISPLAY)
            }.onFailure {
                Slog.e(TAG, "moveRootTaskToDisplay failed: $it")
                LMOFreeformServiceHolder.setFreeformFrozen(this, false)
                handler.post { onMaximizeFailed() }
            }
        }
    }

    private fun onMaximizeFailed() {
        isMaximizing = false
        stage?.hideBackdrop()
        stage?.move { backToWindow() }
    }

    /**
     * The app is on the default display now.
     * Called in system handler
     */
    fun onMovedToDefaultDisplay() {
        if (isMaximizing) freeformTaskStackListener?.taskId?.let { stage?.showFullScreenApp(it) }
        handler.postDelayed({
            stage?.hideBackdrop()
            stage?.move { fadeOut() }
        }, if (isMaximizing) FULL_SCREEN_HANDOVER_MS else 0)
        destroy("onTaskDisplayChanged: to main display", delayDisplayRelease = true)
    }

    /** Whether a screenshot may show the content, which a secure window does not allow. */
    fun canTakeScreenshot() = !isSecure

    /**
     * Hands the content of the window to the screenshot UI of SystemUI.
     * Called in system handler
     */
    fun takeScreenshot() {
        if (isClosing || !canTakeScreenshot()) return
        val sc = contentSurfaceControl ?: return
        val bounds = stage?.bounds ?: return
        val taskId = freeformTaskStackListener?.taskId ?: -1
        val userId = if (appConfig.userId >= 0) appConfig.userId else ActivityManager.getCurrentUser()
        val topComponent = if (appConfig.activityName.isEmpty()) null
            else ComponentName(appConfig.packageName, appConfig.activityName)
        postOnWorkerHandler {
            if (!sc.isValid) return@postOnWorkerHandler
            val bitmap = runCatching {
                ScreenCaptureInternal.captureLayers(
                    ScreenCaptureInternal.LayerCaptureArgs.Builder(sc)
                        .setChildrenOnly(false)
                        .build()
                )?.asBitmap()?.let {
                    // SystemUI receives the image as a HardwareBuffer.
                    if (it.config == Bitmap.Config.HARDWARE) it
                    else it.copy(Bitmap.Config.HARDWARE, false)
                }
            }.onFailure { Slog.e(TAG, "captureLayers failed: $it") }.getOrNull()
            if (bitmap == null) return@postOnWorkerHandler
            val request = ScreenshotRequest.Builder(
                WindowManager.TAKE_SCREENSHOT_PROVIDED_IMAGE,
                WindowManager.ScreenshotSource.SCREENSHOT_OTHER)
                .setTopComponent(topComponent)
                .setTaskId(taskId)
                .setUserId(userId)
                .setBitmap(bitmap)
                .setBoundsOnScreen(bounds)
                .setInsets(Insets.NONE)
                .build()
            runCatching { screenshotHelper.takeScreenshot(request, workerHandler, null) }
                .onFailure { Slog.e(TAG, "takeScreenshot failed: $it") }
        }
    }

    /** Opens the app info page of the app in a window of its own. */
    fun openAppInfo() {
        val userId = if (appConfig.userId >= 0) appConfig.userId else ActivityManager.getCurrentUser()
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", appConfig.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val settingsPackage = context.packageManager
            .resolveActivityAsUser(intent, 0, userId)?.activityInfo?.packageName
        if (settingsPackage == null) {
            Slog.e(TAG, "openAppInfo: no app info activity")
            return
        }
        val pendingIntent = PendingIntent.getActivityAsUser(context, 0, intent,
            PendingIntent.FLAG_IMMUTABLE, null, UserHandle.of(userId))
        FreeformWindowManager.addWindow(handler, context, settingsPackage, "", -100, -1,
            pendingIntent, freeformConfig.densityDpi)
    }

    /** Whether the app can be launched again, which a pending intent might not allow. */
    fun canRestartApp() = appConfig.userId != -100

    /**
     * Force stops the app and launches it again in this window, behind the veil.
     * Called in system handler
     */
    fun restartApp() {
        if (isClosing || isRestarting || !canRestartApp()) return
        isRestarting = true
        handler.removeCallbacks(revealContentRunnable)
        contentBufferQueue?.clearSyncTransaction()
        isAwaitingFirstFrame = true
        stage?.showVeil(veilColor())
        forceStopApp(removeTask = true) { relaunchApp() }
    }

    /**
     * Called in system handler
     */
    private fun relaunchApp() {
        if (!isRestarting || isClosing) return
        isRestarting = false
        isRelaunching = true
        freeformTaskStackListener?.taskId = -1
        awaitFirstFrame()
        handler.postDelayed(revealContentRunnable, FIRST_FRAME_TIMEOUT_MS)
        startApp()
    }

    /**
     * Force stopping finishes the activities of the app but leaves its task on this display.
     */
    private fun forceStopApp(removeTask: Boolean, onStopped: (() -> Unit)? = null) {
        val userId = if (appConfig.userId >= 0) appConfig.userId else UserHandle.USER_CURRENT
        val taskId = freeformTaskStackListener?.taskId ?: -1
        postOnWorkerHandler {
            runCatching {
                SystemServiceHolder.activityManager.forceStopPackage(appConfig.packageName, userId)
            }.onFailure { Slog.e(TAG, "forceStopPackage failed: $it") }
            if (removeTask && taskId != -1) {
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(taskId) }
                    .onFailure { Slog.e(TAG, "removeTask failed: $it") }
            }
            onStopped?.let { handler.post(it) }
        }
    }

    private fun isSidebarAllApps() =
        appConfig.packageName == SIDEBAR_PACKAGE && appConfig.activityName == ALL_APP_ACTIVITY

    fun getFreeformId(): String {
        return "${appConfig.packageName},${appConfig.activityName},${appConfig.userId}"
    }

    fun postOnHandler(action: FreeformWindow.() -> Unit) {
        handler.post { action() }
    }

    fun postOnWorkerHandler(action: FreeformWindow.() -> Unit) {
        workerHandler.post { action() }
    }

    /**
     * Closes the window before sending the task home, so the app does not disappear ahead of it:
     * into the Dynamic Bar if that has something of the app, or else fading out in place.
     */
    fun close() {
        dlog(TAG, "close()")
        handler.post {
            if (isClosing) return@post
            isClosing = true
            isRestarting = false
            dismissAppMenu()
            handler.postDelayed(finishCloseRunnable, CLOSE_TIMEOUT_MS)
            val packageName = appConfig.packageName
            val pill = if (isIslandWaiting) null else IslandWindows.pillFor(packageName)
            if (pill != null) {
                stage?.move { land(pill) }?.let { IslandWindows.onLanding(packageName, it) }
            } else {
                stage?.move { fadeOut() }
            }
            FreeformWindowManager.onClosing(this)
        }
    }

    /**
     * Sends the task behind home on the default display, so closing the window works like
     * going home and keeps the app in recents instead of removing it.
     */
    private fun moveTaskHome() {
        val taskId = freeformTaskStackListener?.taskId ?: -1
        if (taskId == -1) {
            removeTask()
            return
        }
        workerHandler.post {
            runCatching {
                SystemServiceHolder.activityTaskManager.moveRootTaskToDisplayOnTopOrBottom(
                    taskId, Display.DEFAULT_DISPLAY, false /* onTop */)
            }.onSuccess {
                handler.post {
                    if (!isInitialized) return@post
                    isTaskMovedHome = true
                    handler.removeCallbacks(destroyRunnable)
                    handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
                }
            }.onFailure { exception ->
                Slog.e(TAG, "moveTaskHome failed, removing task: ", exception)
                removeTask()
            }
        }
    }

    private fun removeTask() {
        workerHandler.post {
            runCatching {
                SystemServiceHolder.activityTaskManager.removeTask(freeformTaskStackListener!!.taskId)
                handler.removeCallbacks(destroyRunnable)
                handler.postDelayed(destroyRunnable, WINDOW_DESTROY_WAIT_MS)
            }.onFailure { exception ->
                Slog.e(TAG, "removeTask failed: ", exception)
                handler.post { destroy("window.close() fallback") }
            }
        }
    }

    @JvmOverloads
    fun destroy(
        callReason: String,
        shouldRemoveTask: Boolean = false,
        delayDisplayRelease: Boolean = false,
    ) {
        Slog.i(TAG, "destroy ${getFreeformId()}, displayId=$displayId callReason: $callReason")
        if (!isInitialized) {
            Slog.w(TAG, "destroy called on uninitialized window")
            workerThread.quitSafely()
            // Once requested, the display owns the content until releaseDisplayRunnable.
            if (!isDisplayRequested) handler.post { releaseContentSurface() }
            leaveManager()
            return
        }
        
        handler.removeCallbacks(destroyRunnable)
        handler.removeCallbacks(finishCloseRunnable)
        handler.post { dismissAppMenu(false) }
        
        // After the worker thread registered it.
        freeformTaskStackListener?.let { listener ->
            workerHandler.post {
                runCatching { SystemServiceHolder.activityTaskManager.unregisterTaskStackListener(listener) }
                    .onFailure { Slog.w(TAG, "Could not unregister the freeform task listener", it) }
            }
        }
        
        displayManager.unregisterDisplayListener(displayListener)
        runCatching { context.unregisterReceiver(configReceiver) }
        
        leaveManager()
        windowManagerInt.unregisterDisplaySecureContentListener(this)
        windowManagerInt.unregisterWindowFocusChangeListener(focusChangeListener)
        // The task leaving this display still hangs from its hierarchy until the transition ends.
        workerHandler.removeCallbacks(releaseDisplayRunnable)
        workerHandler.postDelayed(releaseDisplayRunnable,
            if (delayDisplayRelease) DISPLAY_RELEASE_DELAY_MS else 0)
        
        freeformTaskStackListener?.taskId?.let {
            if (it != -1 && shouldRemoveTask) {
                Slog.i(TAG, "destroy: remove taskId $it again")
                runCatching { SystemServiceHolder.activityTaskManager.removeTask(it) }
            }
        }
        
        isInitialized = false
    }
    
    private fun leaveManager() {
        FreeformWindowManager.removeWindow(this)
        if (!isIslandWaiting) return
        isIslandWaiting = false
        IslandWindows.onFailed(appConfig.packageName)
    }

    private fun extractPackageInfo() {
        try {
            val pm = context.packageManager
            val ai = pm.getApplicationInfo(appConfig.packageName, 0)
            appIcon = pm.getApplicationIcon(ai)
        } catch (e: Exception) {
            Slog.e(TAG, "Failed to retrieve app info: ${e.message}")
            appIcon = null
        }
    }
}
