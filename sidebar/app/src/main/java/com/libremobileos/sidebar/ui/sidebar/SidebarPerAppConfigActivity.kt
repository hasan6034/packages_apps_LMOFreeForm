/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */
 
package com.libremobileos.sidebar.ui.sidebar

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.CompositionLocalProvider
import com.android.settingslib.spa.framework.theme.LocalPageBackdrop
import com.android.settingslib.spa.framework.theme.SettingsTheme
import com.libremobileos.sidebar.ui.theme.attachStylePage

class SidebarPerAppConfigActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val pageBackdrop = attachStylePage()

        setContent {
            CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
                SettingsTheme {
                    SidebarPerAppConfigScreen(onBack = { finish() })
                }
            }
        }
    }
}
