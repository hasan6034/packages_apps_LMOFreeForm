/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-License-Identifier: Apache-2.0
 */
 
package com.libremobileos.sidebar.ui.sidebar

import android.app.Activity
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.fragment.app.Fragment
import com.android.settingslib.spa.framework.compose.LocalNavController
import com.android.settingslib.spa.framework.compose.NavControllerWrapper
import com.android.settingslib.spa.framework.compose.rememberDrawablePainter
import com.android.settingslib.spa.framework.theme.SettingsDimension
import com.android.settingslib.spa.framework.theme.SettingsTheme
import com.android.settingslib.spa.widget.preference.SwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreferenceModel
import com.android.settingslib.spa.widget.scaffold.SearchScaffold
import com.android.settingslib.spa.widget.ui.LazyCategory
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class SidebarPerAppConfigFragment : Fragment() {

    companion object {
        const val PREF_AUTO_APPS = "sidebar_auto_apps"
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return ComposeView(requireContext()).apply {
            setContent {
                SettingsTheme {
                    val activity = LocalContext.current as? Activity
                    SidebarPerAppConfigScreen(onBack = { activity?.finish() })
                }
            }
        }
    }
}

@Composable
fun SidebarPerAppConfigContent(onBack: () -> Unit = {}) {
    SidebarPerAppConfigScreen(onBack = onBack)
}

@Composable
fun SidebarPerAppConfigScreen(onBack: () -> Unit = {}) {
    val context = LocalContext.current
    val sharedPrefs = context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)

    var apps by remember { mutableStateOf<List<AppInfo>>(emptyList()) }

    LaunchedEffect(Unit) {
        apps = loadInstalledApps(context)
    }

    CompositionLocalProvider(LocalNavController provides remember {
        object : NavControllerWrapper {
            override fun navigate(route: String, popUpCurrent: Boolean) {}
            override fun navigateBack() { onBack() }
        }
    }) {
        SearchScaffold(
            title = stringResource(R.string.sidebar_per_app_config)
        ) { bottomPadding, searchQuery ->
            val query = searchQuery()
            val filteredApps = remember(apps, query) {
                if (query.isBlank()) {
                    apps
                } else {
                    apps.filter { app ->
                        app.label.contains(query, ignoreCase = true) ||
                        app.packageName.contains(query, ignoreCase = true)
                    }
                }
            }
            LazyCategory(
                count = filteredApps.size,
                key = { filteredApps[it].packageName },
                bottomPadding = bottomPadding,
                hasIcon = { true },
            ) { index ->
                SidebarPerAppListItem(
                    appInfo = filteredApps[index],
                    sharedPrefs = sharedPrefs
                )
            }
        }
    }
}

@Composable
fun SidebarPerAppListItem(
    appInfo: AppInfo,
    sharedPrefs: android.content.SharedPreferences
) {
    val autoApps = sharedPrefs.getStringSet(SidebarPerAppConfigFragment.PREF_AUTO_APPS, emptySet()) ?: emptySet()
    var isChecked by rememberSaveable { mutableStateOf(autoApps.contains(appInfo.packageName)) }

    SwitchPreference(
        model = object : SwitchPreferenceModel {
            override val title = appInfo.label
            override val summary = { appInfo.packageName }
            override val icon = @Composable {
                Image(
                    painter = rememberDrawablePainter(appInfo.icon),
                    contentDescription = null,
                    modifier = Modifier.size(SettingsDimension.appIconItemSize)
                )
            }
            override val checked = { isChecked }
            override val onCheckedChange: (Boolean) -> Unit = { newValue ->
                isChecked = newValue
                val currentAutoApps = sharedPrefs.getStringSet(SidebarPerAppConfigFragment.PREF_AUTO_APPS, emptySet())?.toMutableSet() ?: mutableSetOf()

                if (newValue) {
                    currentAutoApps.add(appInfo.packageName)
                } else {
                    currentAutoApps.remove(appInfo.packageName)
                }

                sharedPrefs.edit()
                    .putStringSet(SidebarPerAppConfigFragment.PREF_AUTO_APPS, currentAutoApps)
                    .apply()
            }
        }
    )
}

data class AppInfo(
    val label: String,
    val packageName: String,
    val icon: android.graphics.drawable.Drawable
)

private suspend fun loadInstalledApps(context: Context): List<AppInfo> = withContext(Dispatchers.IO) {
    val pm = context.packageManager
    val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
    
    apps.asSequence()
        .filter { app ->
            // Filter out system apps and the current app
            (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 && 
            app.packageName != context.packageName
        }
        .map { app ->
            AppInfo(
                label = app.loadLabel(pm).toString(),
                packageName = app.packageName,
                icon = app.loadIcon(pm)
            )
        }
        .sortedBy { it.label.lowercase() }
        .toList()
}
