/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.island;

import android.app.PendingIntent;
import com.libremobileos.freeform.island.IIslandWindowsListener;

/**
 * Freeform windows for the Dynamic Bar, whose cards open into them. It is the extension of the
 * lmo_freeform binder. Callers need MANAGE_ACTIVITY_TASKS. Lengths are px.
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
}
