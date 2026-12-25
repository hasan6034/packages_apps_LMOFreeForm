package com.libremobileos.freeform.server.ui

data class FreeformConfig(
    var densityDpi: Int,
    var secure: Boolean = true,
    var ownContentOnly: Boolean = true,
    var shouldShowSystemDecorations: Boolean = false,
    var refreshRate: Float = 60.0f,
    var presentationDeadlineNanos: Long = 1666666L,
    /** Size of the display the app is on, which the window shows scaled down. */
    var freeformWidth: Int = 1080,
    var freeformHeight: Int = 1920,
)
