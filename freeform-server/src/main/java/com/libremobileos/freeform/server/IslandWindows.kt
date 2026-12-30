/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server

import android.Manifest
import android.animation.ValueAnimator
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.ResultReceiver
import android.os.SystemClock
import android.os.UserHandle
import android.util.Slog
import android.view.Display
import android.window.TaskSnapshotManager
import com.libremobileos.freeform.island.IIslandWindows
import com.libremobileos.freeform.island.IIslandWindowsListener
import com.libremobileos.freeform.server.ui.CardLanding
import com.libremobileos.freeform.server.ui.CardRect
import com.libremobileos.freeform.server.ui.FreeformWindowManager
import com.libremobileos.freeform.server.ui.MINI_CORNER
import com.libremobileos.freeform.server.ui.PulledTask
import com.libremobileos.freeform.server.ui.WINDOW_CORNER
import com.libremobileos.freeform.server.ui.miniBounds
import com.libremobileos.freeform.server.ui.openBounds

/**
 * The Dynamic Bar's side of freeform windows: it opens them, and they close into it. The launcher
 * also comes here, with an app its recents gesture pulls into a mini window.
 */
object IslandWindows {
    private const val TAG = "LMOFreeform/IslandWindows"

    private class Dock(val packages: Set<String>, val pill: CardRect)

    @Volatile private var listener: IIslandWindowsListener? = null
    @Volatile private var dock: Dock? = null
    private var deathRecipient: IBinder.DeathRecipient? = null

    fun binder(context: Context, handler: Handler): IBinder = object : IIslandWindows.Stub() {
        override fun getOpenBounds(): FloatArray {
            enforceCaller()
            val metrics = context.resources.displayMetrics
            val size = android.graphics.Point().also { context.display.getRealSize(it) }
            val rect = openBounds(metrics.density, size.x.toFloat(), size.y.toFloat())
            return floatArrayOf(rect.left, rect.top, rect.width, rect.height,
                WINDOW_CORNER * metrics.density)
        }

        override fun open(packageName: String, userId: Int, target: PendingIntent?) {
            enforceCaller()
            handler.post { openWindow(context, handler, packageName, userId, target) }
        }

        override fun setDock(packages: Array<String>, pill: FloatArray) {
            enforceCaller()
            dock = if (packages.isEmpty() || pill.size != 4 || pill[2] <= 0f || pill[3] <= 0f) null
                else Dock(packages.toSet(), CardRect(pill[0], pill[1], pill[2], pill[3]))
        }

        override fun setListener(newListener: IIslandWindowsListener?) {
            enforceCaller()
            replaceListener(newListener)
        }

        override fun getMiniBounds(): FloatArray {
            enforceCaller()
            val metrics = context.resources.displayMetrics
            val size = android.graphics.Point().also { context.display.getRealSize(it) }
            val width = size.x.toFloat()
            val height = size.y.toFloat()
            val rect = miniBounds(metrics.density, width, height,
                openBounds(metrics.density, width, height), right = true)
            return floatArrayOf(rect.left, rect.top, rect.width, rect.height,
                MINI_CORNER * metrics.density)
        }

        override fun openMini(
            taskId: Int, packageName: String, activityName: String, userId: Int,
            covered: ResultReceiver,
        ) {
            enforceCaller()
            val identity = Binder.clearCallingIdentity()
            // Still where the caller has it. An app that hides its content only gives its colors.
            val image = try {
                TaskSnapshotManager.getInstance().takeTaskSnapshot(taskId, true)?.wrapToBitmap()
            } catch (e: Exception) {
                Slog.w(TAG, "no image of task $taskId", e)
                null
            } finally {
                Binder.restoreCallingIdentity(identity)
            }
            handler.post {
                FreeformWindowManager.addWindow(handler, context, packageName, activityName, userId,
                    taskId, null, context.resources.displayMetrics.densityDpi,
                    pulled = PulledTask(image) { covered.send(0, null) })
            }
        }

        override fun onTaskLeft(taskId: Int) {
            enforceCaller()
            handler.post { FreeformWindowManager.onTaskLeft(taskId) }
        }

        private fun enforceCaller() = context.enforceCallingOrSelfPermission(
            Manifest.permission.MANAGE_ACTIVITY_TASKS, TAG)
    }

    @Synchronized
    private fun replaceListener(newListener: IIslandWindowsListener?) {
        deathRecipient?.let { runCatching { listener?.asBinder()?.unlinkToDeath(it, 0) } }
        deathRecipient = null
        listener = newListener
        if (newListener == null) {
            dock = null
            return
        }
        val recipient = IBinder.DeathRecipient { onDied(newListener) }
        if (runCatching { newListener.asBinder().linkToDeath(recipient, 0) }.isFailure) {
            onDied(newListener)
            return
        }
        deathRecipient = recipient
        onWindowsChanged(FreeformWindowManager.openPackages())
    }

    @Synchronized
    private fun onDied(dead: IIslandWindowsListener) {
        if (listener?.asBinder() != dead.asBinder()) return
        listener = null
        deathRecipient = null
        dock = null
    }

    private fun openWindow(
        context: Context, handler: Handler, packageName: String, userId: Int, target: PendingIntent?,
    ) {
        val user = if (userId >= 0) userId else ActivityManager.getCurrentUser()
        val density = context.resources.displayMetrics.densityDpi
        val existing = FreeformWindowManager.findWindow(packageName)
        if (existing != null) {
            existing.bringBack()
            onShown(packageName)
            return
        }
        if (target != null) {
            FreeformWindowManager.addWindow(handler, context, packageName,
                "island-${SystemClock.uptimeMillis()}", -100, -1, target, density, fromIsland = true)
            return
        }
        val launch = context.createContextAsUser(UserHandle.of(user), 0).packageManager
            .getLaunchIntentForPackage(packageName)?.component
        val taskId = runningTask(packageName, user)
        if (launch == null && taskId == -1) {
            Slog.w(TAG, "nothing to open for $packageName")
            onFailed(packageName)
            return
        }
        FreeformWindowManager.addWindow(handler, context, packageName, launch?.className.orEmpty(),
            user, taskId, null, density, fromIsland = true)
    }

    /** The app's task behind the others, which then opens as it was left. */
    private fun runningTask(packageName: String, userId: Int): Int = runCatching {
        SystemServiceHolder.activityTaskManager
            .getAllRootTaskInfosOnDisplay(Display.DEFAULT_DISPLAY)
            .firstOrNull {
                it.userId == userId && it.numActivities > 0 &&
                        (it.baseActivity ?: it.topActivity)?.packageName == packageName
            }?.taskId ?: -1
    }.onFailure { Slog.w(TAG, "runningTask failed", it) }.getOrDefault(-1)

    /** Where a window of [packageName] closes to, if the Dynamic Bar has something of it. */
    fun pillFor(packageName: String): CardRect? =
        dock?.takeIf { listener != null && packageName in it.packages }?.pill

    fun onShown(packageName: String) = tell { onShown(packageName) }

    fun onFailed(packageName: String) = tell { onFailed(packageName) }

    fun onWindowsChanged(packages: Set<String>) = tell { onWindowsChanged(packages.toTypedArray()) }

    fun onLanding(packageName: String, landing: CardLanding) = tell {
        onLanding(Bundle().apply {
            putString("package", packageName)
            putLong("start_uptime_ms", SystemClock.uptimeMillis())
            putFloat("duration_scale", ValueAnimator.getDurationScale())
            putFloat("left", landing.from.left)
            putFloat("top", landing.from.top)
            putFloat("right", landing.from.right)
            putFloat("bottom", landing.from.bottom)
            putFloat("velocity_x", landing.velocityX)
            putFloat("velocity_y", landing.velocityY)
            putFloat("stiffness_x", landing.stiffnessX)
            putFloat("stiffness_y", landing.stiffnessY)
            putFloat("stiffness_size", landing.stiffnessSize)
        })
    }

    private fun tell(what: IIslandWindowsListener.() -> Unit) {
        val to = listener ?: return
        runCatching { to.what() }.onFailure { Slog.w(TAG, "SystemUI is gone: $it") }
    }
}
