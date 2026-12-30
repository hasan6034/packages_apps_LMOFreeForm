/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.island;

import android.app.PendingIntent;
import android.os.ResultReceiver;
import com.libremobileos.freeform.island.IIslandWindowsListener;

/**
 * Freeform windows for the Dynamic Bar, whose cards open into them, and for the launcher, whose
 * recents gesture does. It is the extension of the lmo_freeform binder. Callers need MANAGE_ACTIVITY_TASKS. Lengths are px.
 */
interface IIslandWindows {
    /** Where the next window opens: left, top, width, height and corner radius. */
    float[] getOpenBounds();

    /**
     * Opens a window there, without any animation: the caller covers the place, black, until
     * IIslandWindowsListener.onShown.
     *
     * @param target what to open; null for the app as it was left
     */
    oneway void open(String packageName, int userId, in @nullable PendingIntent target);

    /** The apps whose windows close into the pill, and where that is: left, top, width, height. */
    oneway void setDock(in String[] packages, in float[] pill);

    oneway void setListener(in @nullable IIslandWindowsListener listener);

    /** Where a new mini window sits: left, top, width, height and corner radius. */
    float[] getMiniBounds();

    /**
     * Puts a mini window there for a task the caller is still moving to that place. Until
     * onTaskLeft it shows the task's last image only.
     *
     * @param covered told as soon as the window is on screen, so that the caller may let go
     */
    oneway void openMini(int taskId, String packageName, String activityName, int userId,
            in ResultReceiver covered);

    /** The task of openMini has left the screen, and may show up in its window. */
    oneway void onTaskLeft(int taskId);
}
