/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Matrix
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Region
import android.graphics.drawable.Drawable
import android.os.Handler
import android.util.Slog
import android.view.Choreographer
import android.view.CompositionSamplingListener
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View
import android.view.ViewRootImpl
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowManager
import com.android.server.wm.LMOFreeformWindows
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * A freeform window on screen: an overlay the size of the screen that only takes the touches on
 * the window, and the layer of its app below it. The overlay never moves, so the app and what is
 * drawn around it always move in the same frame.
 *
 * All of it runs on the thread of [handler].
 */
class FreeformStage(
    context: Context,
    private val handler: Handler,
    private val windowManager: WindowManager,
    private val name: String,
    icon: Drawable?,
    private var model: CardModel,
    private val callback: Callback,
) : ViewRootImpl.SurfaceChangedCallback {

    interface Callback {
        fun onAppTouch(event: MotionEvent)
        /** The finger let go of the window. */
        fun onReleased(action: CardAction)
        /** The window has got where it was going. */
        fun onSettled()
    }

    private val density = context.resources.displayMetrics.density
    private val view = FreeformFrameView(context, icon, ::onTouch).also { it.model = model }
    private val choreographer = Choreographer.getInstance()

    /** The card: black, rounded, with a shadow. The app's layer is its child. */
    private val card: SurfaceControl = SurfaceControl.Builder()
        .setName("LMOFreeform card $name")
        .setColorLayer()
        // Without a parent it would cover the screen.
        .setHidden(true)
        .setCallsite("FreeformStage")
        .build()
    private var content: SurfaceControl? = null
    /** The screen as it was behind the window, while the app takes its place there. */
    private var backdrop: SurfaceControl? = null
    /** The app where it is now, full screen, for the window to show as it grows. */
    private var mirror: SurfaceControl? = null
    private var contentWidth = 1
    private var contentHeight = 1

    private var root: ViewRootImpl? = null
    private var isReleased = false
    private var isTicking = false
    private var lastFrameNanos = 0L
    private var isTouchedByApp = false
    private var pointerId = 0
    private val touchable = Region()
    private var isFocused = false

    private val veil = CardSpring(0f)
    private val dotsOnLight = CardSpring(0f)
    private val lineOnLight = CardSpring(0f)
    private val dotsLuma = Luma(dotsOnLight)
    private val lineLuma = Luma(lineOnLight)

    val bounds: Rect get() = model.rect.toRect()
    /** The window when it is not mini. */
    val window: CardRect get() = model.window

    private val params = WindowManager.LayoutParams().apply {
        type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        width = WindowManager.LayoutParams.MATCH_PARENT
        height = WindowManager.LayoutParams.MATCH_PARENT
        gravity = Gravity.TOP or Gravity.START
        flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        privateFlags = privateFlags or
                WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                WindowManager.LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0
        format = PixelFormat.TRANSLUCENT
        windowAnimations = 0
        title = "LMOFreeform $name"
    }

    private val touchableInsets = ViewTreeObserver.OnComputeInternalInsetsListener { info ->
        info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION)
        info.touchableRegion.set(touchable)
    }

    /** Puts [appLayer] on screen. Throws if there cannot be a window. */
    fun show(appLayer: SurfaceControl, width: Int, height: Int) {
        content = appLayer
        contentWidth = width
        contentHeight = height
        SurfaceControl.Transaction()
            .setColor(card, floatArrayOf(0f, 0f, 0f))
            .reparent(appLayer, card)
            .setLayer(appLayer, 1)
            .apply()
        // The view has no root before it is attached, which is right before its surface is made.
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (isReleased) return
                v.viewTreeObserver.addOnComputeInternalInsetsListener(touchableInsets)
                root = v.viewRootImpl?.also { it.addSurfaceChangedCallback(this@FreeformStage) }
            }

            override fun onViewDetachedFromWindow(v: View) {}
        })
        view.setOnApplyWindowInsetsListener { _, insets ->
            updateKeyboard(insets)
            insets
        }
        windowManager.addView(view, params)
        updateTouchable()
        animate()
    }

    fun release() {
        if (isReleased) return
        isReleased = true
        choreographer.removeFrameCallback(tick)
        dotsLuma.stop()
        lineLuma.stop()
        root?.removeSurfaceChangedCallback(this)
        root = null
        if (view.isAttachedToWindow) {
            view.viewTreeObserver.removeOnComputeInternalInsetsListener(touchableInsets)
        }
        // Not attached yet if it goes right after it came, but in the window manager all the same.
        runCatching { windowManager.removeViewImmediate(view) }
            .onFailure { Slog.w(TAG, "removeView failed: $it") }
        val t = SurfaceControl.Transaction()
        backdrop?.let { t.remove(it) }
        mirror?.let { t.remove(it) }
        backdrop = null
        mirror = null
        t.remove(card).apply()
    }

    override fun surfaceCreated(t: SurfaceControl.Transaction) {
        val parent = root?.surfaceControl ?: return
        // Below the overlay's own drawing.
        t.reparent(card, parent).setLayer(card, -1).show(card)
        backdrop?.let { t.reparent(it, parent).setLayer(it, -2) }
        place(t)
    }

    override fun surfaceReplaced(t: SurfaceControl.Transaction) = surfaceCreated(t)

    override fun surfaceDestroyed() {
        if (card.isValid) SurfaceControl.Transaction().reparent(card, null).apply()
    }

    /**
     * Holds the screen behind the window as it looks now, so that the app does not show up there
     * before the window has grown over it. Takes a moment: not for the thread that draws.
     */
    fun captureBackdrop(): SurfaceControl? = view.windowToken?.let { LMOFreeformWindows.captureBehind(it) }

    /** Shows [screen] behind the window, which is now [color] where its app does not reach. */
    fun showBackdrop(screen: SurfaceControl?, color: Int) {
        val parent = root?.surfaceControl
        val t = SurfaceControl.Transaction()
        if (isReleased || parent == null || !parent.isValid) {
            screen?.let { t.remove(it).apply() }
            return
        }
        t.setColor(card, floatArrayOf(Color.red(color) / 255f, Color.green(color) / 255f, Color.blue(color) / 255f))
        if (screen != null) {
            t.reparent(screen, parent).setLayer(screen, -2).show(screen)
            backdrop = screen
        }
        t.apply()
    }

    fun hideBackdrop() {
        backdrop?.let { SurfaceControl.Transaction().remove(it).apply() }
        backdrop = null
    }

    /** The app of [taskId] is full screen behind the window now, which shows it below its last frame. */
    fun showFullScreenApp(taskId: Int) {
        if (isReleased || mirror != null || !card.isValid) return
        mirror = LMOFreeformWindows.mirrorTask(taskId)?.also {
            SurfaceControl.Transaction().reparent(it, card).setLayer(it, 0).show(it).apply()
        }
        animate()
    }

    /** The app now draws at this size. */
    fun setContentSize(width: Int, height: Int) {
        contentWidth = width
        contentHeight = height
        animate()
    }

    /** Keeps the content of the window out of screenshots and recordings. */
    fun setSecure(secure: Boolean) {
        if (card.isValid) SurfaceControl.Transaction().setSecure(card, secure).apply()
    }

    /** Lets touches through, to whatever is below. */
    fun setTouchable(isTouchable: Boolean) {
        val flags = if (isTouchable) params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            else params.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        if (flags == params.flags || isReleased) return
        params.flags = flags
        runCatching { windowManager.updateViewLayout(view, params) }
            .onFailure { Slog.w(TAG, "updateViewLayout failed: $it") }
    }

    fun showVeil(color: Int) {
        view.veilColor = color
        veil.snap(1f)
        animate()
    }

    /** Covers the app, or [color] if there is none, with [image], and tells once that is on screen. */
    fun showImage(image: Bitmap?, color: Int, shown: Runnable) {
        view.veilImage = image
        showVeil(color)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) =
                v.viewTreeObserver.registerFrameCommitCallback { handler.postDelayed(shown, FEW_FRAMES_MS) }

            override fun onViewDetachedFromWindow(v: View) {}
        })
    }

    fun hideVeil() {
        veil.aim(0f, 300f, 1f)
        animate()
    }

    /** Moves the window above the other freeform ones. */
    fun raise() {
        view.windowToken?.let { LMOFreeformWindows.raise(it) }
    }

    /** Changes where the window is going with [change], and goes there. */
    fun <T> move(change: CardModel.() -> T): T {
        val result = model.change()
        updateTouchable()
        animate()
        return result
    }

    fun setModel(newModel: CardModel) {
        model = newModel
        view.model = newModel
        move { show() }
    }

    // ---- Frames ----

    private fun animate() {
        dotsLuma.stop()
        lineLuma.stop()
        schedule()
    }

    private fun schedule() {
        if (isTicking || isReleased) return
        isTicking = true
        choreographer.postFrameCallback(tick)
    }

    private val tick = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            isTicking = false
            if (isReleased) return
            val seconds = if (lastFrameNanos == 0L) FIRST_STEP
                else ((frameTimeNanos - lastFrameNanos) / 1e9f).coerceIn(0f, LONGEST_STEP)
            lastFrameNanos = frameTimeNanos
            val scale = ValueAnimator.getDurationScale()
            val time = if (scale > 0f) seconds / scale else SETTLED
            var moving = model.step(time)
            for (spring in arrayOf(veil, dotsOnLight, lineOnLight)) {
                spring.step(time, 0.01f)
                if (!spring.atRest) moving = true
            }
            view.veil = veil.value
            view.dotsOnLight = dotsOnLight.value
            view.lineOnLight = lineOnLight.value
            view.invalidate()
            val t = SurfaceControl.Transaction()
            place(t)
            root?.applyTransactionOnDraw(t) ?: t.apply()
            if (moving) {
                schedule()
            } else {
                lastFrameNanos = 0L
                if (veil.value == 0f) view.veilImage = null
                if (!model.isHeld) sampleContent()
                callback.onSettled()
            }
        }
    }

    /** Puts the card where the model has it, filled by the app from its top edge down. */
    private fun place(t: SurfaceControl.Transaction) {
        val app = content ?: return
        if (!card.isValid || !app.isValid) return
        val rect = model.rect
        val scale = contentScale()
        t.setPosition(card, rect.left, rect.top)
            .setWindowCrop(card, ceil(rect.width).toInt(), ceil(rect.height).toInt())
            .setCornerRadius(card, model.corner)
            .setShadowRadius(card, SHADOW * density)
            // Nothing but the veil shows before the app has drawn.
            .setAlpha(card, model.alpha)
            .setMatrix(app, scale, 0f, 0f, scale)
            .setPosition(app, (rect.width - contentWidth * scale) / 2f, 0f)
        mirror?.let {
            val shrunk = rect.width / view.width.coerceAtLeast(1)
            t.setMatrix(it, shrunk, 0f, 0f, shrunk)
        }
        if (model.isBare) t.unsetColor(card)
    }

    private fun contentScale() = model.appScale(contentWidth.toFloat(), contentHeight.toFloat())

    // ---- Touch ----

    private fun onTouch(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = event.getPointerId(0)
                val handle = model.down(event.x, event.y, event.eventTime)
                isTouchedByApp = handle == Handle.CONTENT
                if (handle == Handle.NONE) return false
            }
            MotionEvent.ACTION_MOVE -> if (!isTouchedByApp) {
                val index = event.findPointerIndex(pointerId)
                if (index >= 0) {
                    model.move(event.getX(index), event.getY(index), event.eventTime)
                    animate()
                }
            }
            MotionEvent.ACTION_POINTER_UP -> if (!isTouchedByApp &&
                    event.getPointerId(event.actionIndex) == pointerId) {
                // The rest of the fingers never held the window.
                model.cancel()
                animate()
            }
            MotionEvent.ACTION_UP -> if (!isTouchedByApp) {
                val action = model.up(event.eventTime)
                updateTouchable()
                animate()
                callback.onReleased(action)
            }
            MotionEvent.ACTION_CANCEL -> if (!isTouchedByApp) {
                model.cancel()
                animate()
            }
        }
        if (isTouchedByApp) forward(event)
        return true
    }

    private fun forward(event: MotionEvent) {
        val rect = model.rect
        val scale = contentScale()
        val toApp = MotionEvent.obtain(event)
        toApp.transform(Matrix().apply {
            setTranslate(-rect.left - (rect.width - contentWidth * scale) / 2f, -rect.top)
            postScale(1f / scale, 1f / scale)
        })
        callback.onAppTouch(toApp)
        toApp.recycle()
    }

    /**
     * Whether the app in the window is the one in use. A back gesture then is meant for it, but
     * starts at the edge of the screen: a touch on what is behind there would take the focus away
     * first.
     */
    fun setFocused(focused: Boolean) {
        if (isFocused == focused || isReleased) return
        isFocused = focused
        if (focused) raise()
        updateTouchable()
        // Has the dots and the line measured by the window in front only: the system stops
        // looking at the lowest window that asks, which would tell the others what is behind it.
        animate()
        view.rootWindowInsets?.let { updateKeyboard(it) }
    }

    /** Keeps the window clear of the keyboard while its app is the one typed into. */
    private fun updateKeyboard(insets: WindowInsets) {
        val height = insets.getInsets(WindowInsets.Type.ime()).bottom
        move { setKeyboard(if (isFocused && height > 0) (view.height - height).toFloat() else null) }
    }

    /** The window takes touches where it is going, a little beyond its edge at its handles. */
    private fun updateTouchable() {
        touchable.setEmpty()
        val rect = model.restingRect
        if (rect != null) {
            touchable.set(rect.toRect())
            if (!model.isMini) {
                val reach = (CardModel.CORNER_REACH * density).roundToInt()
                val below = (CardModel.LINE_OUTSIDE * density).roundToInt()
                val half = (CardModel.LINE_HALF_WIDTH * density).roundToInt()
                val r = rect.toRect()
                touchable.op(r.left - reach, r.bottom - reach, r.left + reach, r.bottom + reach, Region.Op.UNION)
                touchable.op(r.right - reach, r.bottom - reach, r.right + reach, r.bottom + reach, Region.Op.UNION)
                touchable.op(r.centerX() - half, r.bottom, r.centerX() + half, r.bottom + below, Region.Op.UNION)
                if (isFocused) {
                    val edges = view.rootWindowInsets?.getInsets(WindowInsets.Type.systemGestures()) ?: Insets.NONE
                    touchable.op(0, 0, edges.left, view.height - edges.bottom, Region.Op.UNION)
                    touchable.op(view.width - edges.right, 0, view.width, view.height - edges.bottom, Region.Op.UNION)
                }
            }
        }
        view.requestLayout()
    }

    // ---- Dots and line light on dark content, dark on light ----

    private fun sampleContent() {
        val stop = root?.surfaceControl ?: return
        if (!isFocused) return
        val rect = model.restingRect
        if (rect == null || model.isMini || !stop.isValid) return
        val dots = rect.top + (FreeformFrameView.DOTS_TOP + FreeformFrameView.DOT_SIZE / 2) * density
        val line = rect.bottom - (FreeformFrameView.LINE_BOTTOM + FreeformFrameView.LINE_HEIGHT / 2) * density
        dotsLuma.start(stop, around(rect.centerX, dots, 20f))
        lineLuma.start(stop, around(rect.centerX, line, FreeformFrameView.LINE_WIDTH / 2))
    }

    private fun around(x: Float, y: Float, halfWidth: Float) = Rect(
        (x - halfWidth * density).roundToInt(), (y - 6 * density).roundToInt(),
        (x + halfWidth * density).roundToInt(), (y + 6 * density).roundToInt())

    private inner class Luma(private val onLight: CardSpring) {
        private val listener = object : CompositionSamplingListener({ handler.post(it) }) {
            override fun onSampleCollected(medianLuma: Float) {
                if (isReleased || !isRunning) return
                val target = when {
                    medianLuma > 0.58f -> 1f
                    medianLuma < 0.46f -> 0f
                    else -> onLight.target
                }
                if (target == onLight.target) return
                onLight.aim(target, 200f, 1f)
                schedule()
            }
        }
        private var isRunning = false

        fun start(stopLayer: SurfaceControl, area: Rect) {
            if (isRunning) return
            isRunning = true
            CompositionSamplingListener.register(listener, Display.DEFAULT_DISPLAY, stopLayer, area)
        }

        fun stop() {
            if (!isRunning) return
            isRunning = false
            CompositionSamplingListener.unregister(listener)
        }
    }

    private fun CardRect.toRect() = Rect(floor(left).toInt(), floor(top).toInt(),
        ceil(right).toInt(), ceil(bottom).toInt())

    private companion object {
        const val TAG = "LMOFreeform/FreeformStage"
        const val SHADOW = 18f
        const val FIRST_STEP = 1 / 120f
        const val FEW_FRAMES_MS = 35L
        const val LONGEST_STEP = 1 / 20f
        /** Long enough for every spring to have arrived. */
        const val SETTLED = 10f
    }
}
