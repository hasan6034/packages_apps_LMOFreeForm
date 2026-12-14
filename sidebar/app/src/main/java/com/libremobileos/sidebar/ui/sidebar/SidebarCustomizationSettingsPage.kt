/*
 * SPDX-FileCopyrightText: DerpFest AOSP
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-FileCopyrightText: 2026 kenway214
 * SPDX-FileCopyrightText: 2026 AlphaDroid
 * SPDX-License-Identifier: Apache-2.0
 */

package com.libremobileos.sidebar.ui.sidebar

import android.content.SharedPreferences
import androidx.compose.runtime.*
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.android.settingslib.spa.framework.compose.LocalNavController
import com.android.settingslib.spa.framework.compose.NavControllerWrapper
import com.android.settingslib.spa.widget.preference.ListPreference
import com.android.settingslib.spa.widget.preference.ListPreferenceModel
import com.android.settingslib.spa.widget.preference.ListPreferenceOption
import com.android.settingslib.spa.widget.preference.Preference
import com.android.settingslib.spa.widget.preference.PreferenceModel
import com.android.settingslib.spa.widget.preference.SliderPreference
import com.android.settingslib.spa.widget.preference.SliderPreferenceModel
import com.android.settingslib.spa.widget.preference.SwitchPreference
import com.android.settingslib.spa.widget.preference.SwitchPreferenceModel
import com.android.settingslib.spa.widget.scaffold.RegularScaffold
import com.android.settingslib.spa.widget.ui.Category
import com.libremobileos.sidebar.R
import kotlin.math.roundToInt

@Composable
fun SidebarCustomizationSettingsPage(
    sharedPrefs: SharedPreferences,
    onBack: () -> Unit = {},
    onSettingChanged: () -> Unit = {}
) {
    // The sliders keep their own position, so a reset composes the rows anew.
    var resets by remember { mutableIntStateOf(0) }

    CompositionLocalProvider(LocalNavController provides remember {
        object : NavControllerWrapper {
            override fun navigate(route: String, popUpCurrent: Boolean) {}
            override fun navigateBack() { onBack() }
        }
    }) {
        RegularScaffold(
            title = stringResource(R.string.sidebar_customization_title)
        ) {
            key(resets) {
                SidebarCustomizationRows(sharedPrefs, onSettingChanged)
            }
            Category {
                Preference(object : PreferenceModel {
                    override val title = stringResource(R.string.sidebar_reset_defaults)
                    override val onClick = {
                        sharedPrefs.edit()
                            .putFloat("slider_transparency", 0.80f)
                            .putInt("slider_length", 200)
                            .putInt("slider_width", 100)
                            .putInt("sideline_position_x", 1)
                            .putInt("sidebar_columns", 1)
                            .putInt("sidebar_icon_size", 40)
                            .putInt("sidebar_icon_padding", 7)
                            .putInt("sidebar_column_spacing", 4)
                            .putFloat("sidebar_corner_radius", 24f)
                            .putFloat("sidebar_background_transparency", 0.80f)
                            .putBoolean("sidebar_show_shadow", true)
                            .putBoolean("sidebar_tap_to_open", false)
                            .putBoolean("sidebar_swipe_to_open", true)
                            .putBoolean("sidebar_hide_on_gamespace", false)
                            .apply()
                        resets++
                        onSettingChanged()
                    }
                })
            }
        }
    }
}

@Composable
private fun SidebarCustomizationRows(
    sharedPrefs: SharedPreferences,
    onSettingChanged: () -> Unit
) {
    // Transparencies are kept in tenths, the steps their sliders take.
    var transparency by remember {
        mutableIntStateOf((sharedPrefs.getFloat("slider_transparency", 0.80f) * 10).roundToInt())
    }
    var sliderLength by remember { mutableIntStateOf(sharedPrefs.getInt("slider_length", 200)) }
    var sliderWidth by remember { mutableIntStateOf(sharedPrefs.getInt("slider_width", 100)) }
    var position by remember { mutableIntStateOf(sharedPrefs.getInt("sideline_position_x", 1)) }
    var columnCount by remember { mutableIntStateOf(sharedPrefs.getInt("sidebar_columns", 1)) }
    var iconSize by remember { mutableIntStateOf(sharedPrefs.getInt("sidebar_icon_size", 40)) }
    var iconPadding by remember { mutableIntStateOf(sharedPrefs.getInt("sidebar_icon_padding", 7)) }
    var columnSpacing by remember {
        mutableIntStateOf(sharedPrefs.getInt("sidebar_column_spacing", 4))
    }
    var cornerRadius by remember {
        mutableIntStateOf(sharedPrefs.getFloat("sidebar_corner_radius", 24f).roundToInt())
    }
    var backgroundTransparency by remember {
        mutableIntStateOf(
            (sharedPrefs.getFloat("sidebar_background_transparency", 0.80f) * 10).roundToInt()
        )
    }
    var showShadow by remember {
        mutableStateOf(sharedPrefs.getBoolean("sidebar_show_shadow", true))
    }
    var tapToOpen by remember {
        mutableStateOf(sharedPrefs.getBoolean("sidebar_tap_to_open", false))
    }
    var swipeToOpen by remember {
        mutableStateOf(sharedPrefs.getBoolean("sidebar_swipe_to_open", true))
    }
    var hideOnGameSpace by remember {
        mutableStateOf(sharedPrefs.getBoolean("sidebar_hide_on_gamespace", false))
    }

    fun save(write: SharedPreferences.Editor.() -> Unit) {
        sharedPrefs.edit().apply(write).apply()
        onSettingChanged()
    }

    Category(title = stringResource(R.string.sidebar_section_slider)) {
        StepSlider(
            label = stringResource(R.string.sidebar_transparency_value, transparency / 10f),
            value = transparency,
            range = 1..10
        ) {
            transparency = it
            save { putFloat("slider_transparency", it / 10f) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_length_value, sliderLength),
            value = sliderLength,
            range = 100..500,
            step = 20
        ) {
            sliderLength = it
            save { putInt("slider_length", it) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_width_value, sliderWidth),
            value = sliderWidth,
            range = 20..200,
            step = 10
        ) {
            sliderWidth = it
            save { putInt("slider_width", it) }
        }
        Choice(
            label = stringResource(R.string.sidebar_position_label),
            choices = listOf(
                ListPreferenceOption(id = -1, text = stringResource(R.string.sidebar_left)),
                ListPreferenceOption(id = 1, text = stringResource(R.string.sidebar_right))
            ),
            selected = if (position == -1) -1 else 1
        ) {
            position = it
            save { putInt("sideline_position_x", it) }
        }
    }

    Category(title = stringResource(R.string.sidebar_section_layout)) {
        Choice(
            label = stringResource(R.string.sidebar_columns_title),
            choices = (1..3).map {
                ListPreferenceOption(
                    id = it,
                    text = pluralStringResource(R.plurals.sidebar_columns_value, it, it)
                )
            },
            selected = columnCount.coerceIn(1, 3)
        ) {
            columnCount = it
            save { putInt("sidebar_columns", it) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_icon_size_value, iconSize),
            value = iconSize,
            range = 30..80,
            step = 5
        ) {
            iconSize = it
            save { putInt("sidebar_icon_size", it) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_icon_padding_value, iconPadding),
            value = iconPadding,
            range = 4..20
        ) {
            iconPadding = it
            save { putInt("sidebar_icon_padding", it) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_column_spacing_value, columnSpacing),
            value = columnSpacing,
            range = 1..12
        ) {
            columnSpacing = it
            save { putInt("sidebar_column_spacing", it) }
        }
        StepSlider(
            label = stringResource(R.string.sidebar_corner_radius_value, cornerRadius),
            value = cornerRadius,
            range = 0..32,
            step = 2
        ) {
            cornerRadius = it
            save { putFloat("sidebar_corner_radius", it.toFloat()) }
        }
        StepSlider(
            label = stringResource(
                R.string.sidebar_bg_transparency_value, backgroundTransparency / 10f
            ),
            value = backgroundTransparency,
            range = 1..10
        ) {
            backgroundTransparency = it
            save { putFloat("sidebar_background_transparency", it / 10f) }
        }
    }

    Category(title = stringResource(R.string.sidebar_section_visual)) {
        Toggle(
            label = stringResource(R.string.sidebar_drop_shadow_title),
            detail = stringResource(R.string.sidebar_drop_shadow_summary),
            on = showShadow
        ) {
            showShadow = it
            save { putBoolean("sidebar_show_shadow", it) }
        }
    }

    Category(title = stringResource(R.string.sidebar_section_miscellaneous)) {
        Toggle(
            label = stringResource(R.string.sidebar_tap_to_open_title),
            detail = stringResource(R.string.sidebar_tap_to_open_summary),
            on = tapToOpen
        ) {
            tapToOpen = it
            save { putBoolean("sidebar_tap_to_open", it) }
        }
        Toggle(
            label = stringResource(R.string.sidebar_swipe_to_open_title),
            detail = stringResource(R.string.sidebar_swipe_to_open_summary),
            on = swipeToOpen
        ) {
            swipeToOpen = it
            save { putBoolean("sidebar_swipe_to_open", it) }
        }
        Toggle(
            label = stringResource(R.string.sidebar_hide_on_gamespace_title),
            detail = stringResource(R.string.sidebar_hide_on_gamespace_summary),
            on = hideOnGameSpace
        ) {
            hideOnGameSpace = it
            save { putBoolean("sidebar_hide_on_gamespace", it) }
        }
    }
}

/** A slider across [range] whose positions are [step] apart; [range]'s ends are multiples of it. */
@Composable
private fun StepSlider(
    label: String,
    value: Int,
    range: IntRange,
    step: Int = 1,
    onChange: (Int) -> Unit
) {
    SliderPreference(object : SliderPreferenceModel {
        override val title = label
        override val initValue = (value + step / 2) / step
        override val valueRange = range.first / step..range.last / step
        override val onValueChange: (Int) -> Unit = { onChange(it * step) }
        override val showSteps = true
    })
}

@Composable
private fun Choice(
    label: String,
    choices: List<ListPreferenceOption>,
    selected: Int,
    onSelect: (Int) -> Unit
) {
    val selection = remember { mutableIntStateOf(selected) }
    ListPreference(object : ListPreferenceModel {
        override val title = label
        override val options = choices
        override val selectedId = selection
        override val onIdSelected: (Int) -> Unit = {
            selection.intValue = it
            onSelect(it)
        }
    })
}

@Composable
private fun Toggle(
    label: String,
    detail: String,
    on: Boolean,
    onChange: (Boolean) -> Unit
) {
    SwitchPreference(object : SwitchPreferenceModel {
        override val title = label
        override val summary = { detail }
        override val checked = { on }
        override val onCheckedChange = onChange
    })
}
