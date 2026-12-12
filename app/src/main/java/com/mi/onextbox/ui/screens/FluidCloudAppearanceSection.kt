package com.mi.onextbox.ui.screens

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mi.onextbox.R
import com.mi.onextbox.lsp.FluidCloudAppearanceRules
import com.mi.onextbox.lsp.LspConfig
import com.mi.onextbox.ui.settings.SettingsGroup
import com.mi.onextbox.ui.settings.SettingsSection
import com.mi.onextbox.ui.settings.SettingsToggleRow
import io.github.suqi8.coui.kmp.preference.SliderPreference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Appearance tuning block for the Fluid Cloud feature page.
 *
 * Kept in its own file so the main page changes by a single call, and so this block can be dropped
 * without touching the material / media / browser / recents sections.
 */
@Composable
internal fun FluidCloudAppearanceSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var tuning by remember(context) { mutableStateOf(LspConfig.isFluidCloudAppearanceTuningEnabled(context)) }
    var highlight by remember(context) { mutableStateOf(LspConfig.isFluidCloudHighlightFollowsMedia(context)) }
    var removeIslandMask by remember(context) { mutableStateOf(LspConfig.isFluidCloudRemoveIslandMask(context)) }
    var removeLockscreenMask by remember(context) { mutableStateOf(LspConfig.isFluidCloudRemoveLockscreenMask(context)) }
    var removeShadeMask by remember(context) { mutableStateOf(LspConfig.isFluidCloudRemoveShadeMask(context)) }
    var island by remember(context) { mutableIntStateOf(LspConfig.fluidCloudOpacityIsland(context)) }
    var lockscreen by remember(context) { mutableIntStateOf(LspConfig.fluidCloudOpacityLockscreen(context)) }
    var immersive by remember(context) { mutableIntStateOf(LspConfig.fluidCloudOpacityImmersive(context)) }
    var blur by remember(context) { mutableIntStateOf(LspConfig.fluidCloudBlurPercent(context)) }
    var immersiveFp by remember(context) { mutableStateOf(LspConfig.isFluidCloudImmersiveFpEnabled(context)) }
    var hideFpOnCapsule by remember(context) { mutableStateOf(LspConfig.isFluidCloudHideFpOnCapsule(context)) }
    var aodTranslucent by remember(context) { mutableStateOf(LspConfig.isFluidCloudAodNotifTranslucent(context)) }
    var capsuleAlign by remember(context) { mutableStateOf(LspConfig.isFluidCloudCapsuleAlignEnabled(context)) }
    var capsuleOffset by remember(context) { mutableIntStateOf(LspConfig.fluidCloudCapsuleOffset(context)) }
    var applying by remember { mutableStateOf(false) }

    val saveFailed = { Toast.makeText(context, R.string.fluid_appearance_save_failed, Toast.LENGTH_LONG).show() }

    fun save(action: () -> Unit) {
        if (applying) return
        applying = true
        scope.launch {
            try {
                val ok = withContext(Dispatchers.IO) { runCatching(action).isSuccess }
                if (!ok) saveFailed()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                saveFailed()
            } finally {
                // Re-read so the UI never keeps a value the store rejected.
                tuning = LspConfig.isFluidCloudAppearanceTuningEnabled(context)
                highlight = LspConfig.isFluidCloudHighlightFollowsMedia(context)
                removeIslandMask = LspConfig.isFluidCloudRemoveIslandMask(context)
                removeLockscreenMask = LspConfig.isFluidCloudRemoveLockscreenMask(context)
                removeShadeMask = LspConfig.isFluidCloudRemoveShadeMask(context)
                island = LspConfig.fluidCloudOpacityIsland(context)
                lockscreen = LspConfig.fluidCloudOpacityLockscreen(context)
                immersive = LspConfig.fluidCloudOpacityImmersive(context)
                blur = LspConfig.fluidCloudBlurPercent(context)
                immersiveFp = LspConfig.isFluidCloudImmersiveFpEnabled(context)
                hideFpOnCapsule = LspConfig.isFluidCloudHideFpOnCapsule(context)
                aodTranslucent = LspConfig.isFluidCloudAodNotifTranslucent(context)
                capsuleAlign = LspConfig.isFluidCloudCapsuleAlignEnabled(context)
                capsuleOffset = LspConfig.fluidCloudCapsuleOffset(context)
                applying = false
            }
        }
    }

    SettingsSection(title = stringResource(R.string.fluid_appearance_group))
    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_tuning_title),
            summary = stringResource(R.string.fluid_appearance_tuning_summary),
            checked = tuning,
            interactionEnabled = !applying,
            onCheckedChange = { checked ->
                tuning = checked
                save { LspConfig.setFluidCloudAppearanceTuningEnabled(context, checked) }
            },
        )
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_highlight_title),
            summary = stringResource(R.string.fluid_appearance_highlight_summary),
            checked = highlight,
            enabled = tuning,
            interactionEnabled = tuning && !applying,
            onCheckedChange = { checked ->
                highlight = checked
                save { LspConfig.setFluidCloudHighlightFollowsMedia(context, checked) }
            },
        )
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_remove_island_mask_title),
            summary = stringResource(R.string.fluid_appearance_remove_island_mask_summary),
            checked = removeIslandMask,
            enabled = tuning,
            interactionEnabled = tuning && !applying,
            onCheckedChange = { checked ->
                removeIslandMask = checked
                save { LspConfig.setFluidCloudRemoveIslandMask(context, checked) }
            },
        )
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_remove_lockscreen_mask_title),
            summary = stringResource(R.string.fluid_appearance_remove_lockscreen_mask_summary),
            checked = removeLockscreenMask,
            enabled = tuning,
            interactionEnabled = tuning && !applying,
            onCheckedChange = { checked ->
                removeLockscreenMask = checked
                save { LspConfig.setFluidCloudRemoveLockscreenMask(context, checked) }
            },
        )
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_remove_shade_mask_title),
            summary = stringResource(R.string.fluid_appearance_remove_shade_mask_summary),
            checked = removeShadeMask,
            enabled = tuning,
            interactionEnabled = tuning && !applying,
            onCheckedChange = { checked ->
                removeShadeMask = checked
                save { LspConfig.setFluidCloudRemoveShadeMask(context, checked) }
            },
        )
    }

    SettingsSection(title = stringResource(R.string.fluid_appearance_fingerprint_group))
    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_immersive_fp_title),
            summary = stringResource(R.string.fluid_appearance_immersive_fp_summary),
            checked = immersiveFp,
            interactionEnabled = !applying,
            onCheckedChange = { checked ->
                immersiveFp = checked
                save { LspConfig.setFluidCloudImmersiveFpEnabled(context, checked) }
            },
        )
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_hide_fp_on_capsule_title),
            summary = stringResource(R.string.fluid_appearance_hide_fp_on_capsule_summary),
            checked = hideFpOnCapsule,
            interactionEnabled = !applying,
            onCheckedChange = { checked ->
                hideFpOnCapsule = checked
                save { LspConfig.setFluidCloudHideFpOnCapsule(context, checked) }
            },
        )
    }

    SettingsSection(title = stringResource(R.string.fluid_appearance_capsule_group))
    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_capsule_align_title),
            summary = stringResource(R.string.fluid_appearance_capsule_align_summary),
            checked = capsuleAlign,
            interactionEnabled = !applying,
            onCheckedChange = { checked ->
                capsuleAlign = checked
                save { LspConfig.setFluidCloudCapsuleAlignEnabled(context, checked) }
            },
        )
        OffsetRow(
            title = stringResource(R.string.fluid_appearance_capsule_offset_title),
            hint = stringResource(R.string.fluid_appearance_capsule_offset_hint),
            value = capsuleOffset,
            enabled = !applying,
            onChange = { next -> capsuleOffset = next; save { LspConfig.setFluidCloudCapsuleOffset(context, next) } },
        )
    }

    SettingsSection(title = stringResource(R.string.fluid_appearance_aod_group))
    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.fluid_appearance_aod_translucent_title),
            summary = stringResource(R.string.fluid_appearance_aod_translucent_summary),
            checked = aodTranslucent,
            interactionEnabled = !applying,
            onCheckedChange = { checked ->
                aodTranslucent = checked
                save { LspConfig.setFluidCloudAodNotifTranslucent(context, checked) }
            },
        )
    }

    if (!tuning) return

    SettingsSection(title = stringResource(R.string.fluid_appearance_percent_group))
    SettingsGroup {
        PercentRow(
            title = stringResource(R.string.fluid_appearance_opacity_island_title),
            hint = stringResource(R.string.fluid_appearance_opacity_hint),
            value = island,
            range = FluidCloudAppearanceRules.MIN_OPACITY..FluidCloudAppearanceRules.MAX_OPACITY,
            enabled = !applying,
            onChange = { next -> island = next; save { LspConfig.setFluidCloudOpacityIsland(context, next) } },
        )
        PercentRow(
            title = stringResource(R.string.fluid_appearance_opacity_lockscreen_title),
            hint = stringResource(R.string.fluid_appearance_opacity_hint),
            value = lockscreen,
            range = FluidCloudAppearanceRules.MIN_OPACITY..FluidCloudAppearanceRules.MAX_OPACITY,
            enabled = !applying,
            onChange = { next -> lockscreen = next; save { LspConfig.setFluidCloudOpacityLockscreen(context, next) } },
        )
        PercentRow(
            title = stringResource(R.string.fluid_appearance_opacity_immersive_title),
            hint = stringResource(R.string.fluid_appearance_immersive_opacity_hint),
            value = immersive,
            range = FluidCloudAppearanceRules.MIN_OPACITY..FluidCloudAppearanceRules.MAX_OPACITY,
            enabled = !applying,
            onChange = { next -> immersive = next; save { LspConfig.setFluidCloudOpacityImmersive(context, next) } },
        )
    }

    SettingsSection(title = stringResource(R.string.fluid_appearance_blur_group))
    SettingsGroup {
        PercentRow(
            title = stringResource(R.string.fluid_appearance_blur_title),
            hint = stringResource(R.string.fluid_appearance_blur_hint),
            value = blur,
            range = FluidCloudAppearanceRules.MIN_BLUR..FluidCloudAppearanceRules.MAX_BLUR,
            enabled = !applying,
            onChange = { next -> blur = next; save { LspConfig.setFluidCloudBlurPercent(context, next) } },
        )
    }
}

/** Signed pixel offset slider for the capsule position knob (C17 `pref_offset_hint`). */
@Composable
private fun OffsetRow(
    title: String,
    hint: String? = null,
    value: Int,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var draft by remember(value) { mutableIntStateOf(value) }
    SliderPreference(
        value = draft.toFloat(),
        onValueChange = { draft = it.toInt() },
        title = title,
        summary = hint,
        valueText = if (draft > 0) "+$draft px" else "$draft px",
        enabled = enabled,
        valueRange = -150f..150f,
        steps = 59,
        onValueChangeFinished = {
            if (draft != value) onChange(draft)
        },
    )
}

/**
 * Labelled percentage slider built on the vendored COUI [SliderPreference], so it matches the card
 * rhythm and typography of the surrounding rows without introducing Material3 widgets.
 *
 * The local draft keeps the thumb responsive while the preference write is deferred to
 * `onValueChangeFinished` (dragging must not hammer SharedPreferences).
 */
@Composable
private fun PercentRow(
    title: String,
    hint: String? = null,
    value: Int,
    range: IntRange,
    enabled: Boolean,
    onChange: (Int) -> Unit,
) {
    var draft by remember(value) { mutableIntStateOf(value) }
    SliderPreference(
        value = draft.toFloat(),
        onValueChange = { draft = it.toInt() },
        title = title,
        summary = hint,
        valueText = "$draft%",
        enabled = enabled,
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = ((range.last - range.first) / 5 - 1).coerceAtLeast(0),
        onValueChangeFinished = {
            if (draft != value) onChange(draft)
        },
    )
}
