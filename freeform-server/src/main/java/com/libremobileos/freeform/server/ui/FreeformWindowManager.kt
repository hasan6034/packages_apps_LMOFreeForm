/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.server.ui

import android.app.PendingIntent
import android.content.Context
import android.os.Handler
import com.libremobileos.freeform.server.Debug.dlog
import com.libremobileos.freeform.server.IslandWindows

object FreeformWindowManager {
    private const val TAG = "FreeformWindowManager"

    private val freeformWindows = HashMap<String, FreeformWindow>(1)
    // Bottom to top, as they are stacked on screen.
    private val windowOrder = ArrayList<FreeformWindow>()
    private var hiddenForRecents = false

    @JvmStatic
    @Synchronized
    fun addWindow(
        handler: Handler, context: Context,
        packageName: String, activityName: String, userId: Int, taskId: Int,
        pendingIntent: PendingIntent?, densityDpi: Int, fromIsland: Boolean = false,
        pulled: PulledTask? = null,
    ) {
        val appConfig = AppConfig(packageName, activityName, pendingIntent, userId, taskId)
        val freeformConfig = FreeformConfig(densityDpi)
        val window = FreeformWindow(handler, context, appConfig, freeformConfig, fromIsland, pulled)
        dlog(TAG, "addWindow: $packageName/$activityName, freeformId=${window.getFreeformId()}" +
                ", existing freeformWindows=$freeformWindows")
        freeformWindows[window.getFreeformId()]?.let { oldWindow ->
            oldWindow.close()
            oldWindow.destroy("addWindow", false)
        }
        freeformWindows[window.getFreeformId()] = window
        windowOrder.add(window)
        tellIsland()
    }

    @Synchronized
    fun findWindow(packageName: String): FreeformWindow? =
        windowOrder.lastOrNull { it.packageName == packageName && it.isOpen }

    /** The task of a window that has been waiting for it left the screen. */
    @Synchronized
    fun onTaskLeft(taskId: Int) {
        windowOrder.lastOrNull { it.isWaitingFor(taskId) }?.takeTask()
    }

    @Synchronized
    fun openPackages(): Set<String> =
        windowOrder.filter { it.isOpen }.mapTo(LinkedHashSet()) { it.packageName }

    /** [window] is still on screen, but on its way out. */
    @Synchronized
    fun onClosing(window: FreeformWindow) {
        if (window in windowOrder) tellIsland()
    }

    private fun tellIsland() = IslandWindows.onWindowsChanged(openPackages())

    /** Hides all windows while recents is shown, as they would cover it otherwise. */
    @JvmStatic
    @Synchronized
    fun setHiddenForRecents(hidden: Boolean) {
        if (hiddenForRecents == hidden) return
        hiddenForRecents = hidden
        windowOrder.forEach { it.setHiddenForRecents(hidden) }
    }

    @JvmStatic
    @Synchronized
    fun isHiddenForRecents(): Boolean = hiddenForRecents

    /**
     * Records [window] as the top one.
     *
     * @return whether it was below another window
     */
    @JvmStatic
    @Synchronized
    fun moveToTop(window: FreeformWindow): Boolean {
        val index = windowOrder.indexOf(window)
        if (index < 0 || index == windowOrder.lastIndex) return false
        windowOrder.removeAt(index)
        windowOrder.add(window)
        return true
    }

    /**
     * @param freeformId packageName,activityName,userId
     */
    @JvmStatic
    @Synchronized
    fun closeWindow(freeformId: String) {
        freeformWindows[freeformId]?.close()
    }

    @Synchronized
    fun removeWindow(window: FreeformWindow) {
        freeformWindows.remove(window.getFreeformId(), window)
        if (windowOrder.remove(window)) tellIsland()
    }
}
