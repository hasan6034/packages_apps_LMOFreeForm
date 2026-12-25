/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.freeform.island;

import android.os.Bundle;

oneway interface IIslandWindowsListener {
    /** The window asked for by IIslandWindows.open shows its app. */
    void onShown(String packageName);

    /** The window asked for by IIslandWindows.open is not going to. */
    void onFailed(String packageName);

    /** The apps in a window now. */
    void onWindowsChanged(in String[] packages);

    /** A window has started closing into the pill. See IslandLanding in SystemUI. */
    void onLanding(in Bundle landing);
}
