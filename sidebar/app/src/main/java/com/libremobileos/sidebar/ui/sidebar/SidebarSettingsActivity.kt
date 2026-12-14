package com.libremobileos.sidebar.ui.sidebar

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.runtime.CompositionLocalProvider
import androidx.core.view.WindowCompat
import com.android.settingslib.spa.framework.theme.LocalPageBackdrop
import com.android.settingslib.spa.framework.theme.SettingsTheme
import com.libremobileos.sidebar.ui.theme.attachStylePage

/**
 * @author KindBrave
 * @since 2023/10/21
 */
class SidebarSettingsActivity : ComponentActivity() {
    private val viewModel: SidebarSettingsViewModel by viewModels { SidebarSettingsViewModel.Factory }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val pageBackdrop = attachStylePage()

        setContent {
            CompositionLocalProvider(LocalPageBackdrop provides pageBackdrop) {
                SettingsTheme {
                    SidebarSettingsPage(viewModel = viewModel)
                }
            }
        }
    }
}
