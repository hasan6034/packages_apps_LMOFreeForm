/*
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.wm;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.Context;
import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.ServiceManager;
import android.view.InsetsFrameProvider;
import android.view.SurfaceControl;
import android.view.WindowInsets;
import android.window.ScreenCapture;
import android.window.ScreenCaptureInternal;

import java.util.ArrayList;

/**
 * What LMOFreeform does to its windows and displays inside the window manager.
 */
public final class LMOFreeformWindows {

    private LMOFreeformWindows() {}

    /** Puts the overlay of {@code windowToken} above the others, without taking it off screen. */
    public static void raise(@NonNull IBinder windowToken) {
        final WindowManagerService wms = windowManager();
        if (wms == null) return;
        synchronized (wms.mGlobalLock) {
            final WindowState win = wms.mWindowMap.get(windowToken);
            if (win == null || win.mToken == null || win.getDisplayContent() == null) return;
            raise(win.mToken);
            win.getDisplayContent().assignWindowLayers(true /* setLayoutNeeded */);
            wms.mWindowPlacerLocked.requestTraversal();
        }
    }

    @SuppressWarnings("unchecked")
    private static void raise(WindowToken token) {
        final WindowContainer<WindowContainer<?>> parent =
                (WindowContainer<WindowContainer<?>>) (WindowContainer<?>) token.getParent();
        if (parent == null) return;
        parent.positionChildAt(WindowContainer.POSITION_TOP, token, false /* includingParents */);
    }

    /**
     * What the screen shows behind the overlay of {@code windowToken}, as a surface of its own that
     * is not on screen yet. The windows above, such as the status bar, stay out of it.
     */
    @Nullable
    public static SurfaceControl captureBehind(@NonNull IBinder windowToken) {
        final WindowManagerService wms = windowManager();
        if (wms == null) return null;
        final ArrayList<SurfaceControl> above = new ArrayList<>();
        final ScreenCaptureInternal.LayerCaptureArgs args;
        synchronized (wms.mGlobalLock) {
            final WindowState win = wms.mWindowMap.get(windowToken);
            final DisplayContent dc = win == null ? null : win.getDisplayContent();
            if (dc == null || dc.getSurfaceControl() == null) return null;
            dc.forAllWindows(w -> {
                final SurfaceControl surface = w.getSurfaceControl();
                if (surface != null && surface.isValid()) above.add(surface);
                return w == win;
            }, true /* traverseTopToBottom */);
            args = new ScreenCaptureInternal.LayerCaptureArgs.Builder(dc.getSurfaceControl())
                    .setSourceCrop(new Rect(0, 0, dc.getDisplayInfo().logicalWidth,
                            dc.getDisplayInfo().logicalHeight))
                    .setSecureContentPolicy(
                            ScreenCapture.ScreenCaptureParams.SECURE_CONTENT_POLICY_CAPTURE)
                    .setExcludeLayers(above.toArray(new SurfaceControl[0]))
                    .build();
        }
        final ScreenCaptureInternal.ScreenshotHardwareBuffer shot =
                ScreenCaptureInternal.captureLayers(args);
        if (shot == null || shot.getHardwareBuffer() == null) return null;
        final SurfaceControl screen = new SurfaceControl.Builder()
                .setName("LMOFreeform backdrop")
                .setBLASTLayer()
                .setHidden(true)
                .setSecure(shot.containsSecureLayers())
                .setCallsite("LMOFreeformWindows.captureBehind")
                .build();
        new SurfaceControl.Transaction()
                .setBuffer(screen, shot.getHardwareBuffer())
                .setColorSpace(screen, shot.getColorSpace())
                .apply();
        shot.getHardwareBuffer().close();
        return screen;
    }

    /** A live copy of the task {@code taskId}, wherever it is; not on screen yet. */
    @Nullable
    public static SurfaceControl mirrorTask(int taskId) {
        final WindowManagerService wms = windowManager();
        if (wms == null) return null;
        synchronized (wms.mGlobalLock) {
            final Task task = wms.mRoot.anyTaskForId(taskId,
                    RootWindowContainer.MATCH_ATTACHED_TASK_ONLY);
            final SurfaceControl surface = task == null ? null : task.getSurfaceControl();
            return surface == null || !surface.isValid() ? null : SurfaceControl.mirrorSurface(surface);
        }
    }

    /**
     * Tells the apps on {@code displayId}, which is {@code width} by {@code height}, to keep
     * clear of the window's dots at the top and its line at the bottom, as they do of the system
     * bars. {@code owner} stands for the window: the insets go when it does.
     */
    public static void setInsets(int displayId, @NonNull Binder owner, int width, int height,
            int top, int bottom) {
        final WindowManagerService wms = windowManager();
        if (wms == null) return;
        synchronized (wms.mGlobalLock) {
            final DisplayContent dc = wms.mRoot.getDisplayContent(displayId);
            if (dc == null) return;
            final TaskDisplayArea area = dc.getDefaultTaskDisplayArea();
            area.addLocalInsetsFrameProvider(
                    provider(owner, WindowInsets.Type.statusBars(), new Rect(0, 0, width, top)),
                    owner);
            area.addLocalInsetsFrameProvider(
                    provider(owner, WindowInsets.Type.navigationBars(),
                            new Rect(0, height - bottom, width, height)),
                    owner);
            wms.mWindowPlacerLocked.requestTraversal();
        }
    }

    private static InsetsFrameProvider provider(Binder owner, int type, Rect frame) {
        return new InsetsFrameProvider(owner, 0 /* index */, type)
                .setSource(InsetsFrameProvider.SOURCE_ARBITRARY_RECTANGLE)
                .setArbitraryRectangle(frame);
    }

    private static WindowManagerService windowManager() {
        return (WindowManagerService) ServiceManager.getService(Context.WINDOW_SERVICE);
    }
}
