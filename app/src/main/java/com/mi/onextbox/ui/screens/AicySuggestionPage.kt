package com.mi.onextbox.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mi.onextbox.R
import com.mi.onextbox.lsp.AicySuggestionSettings
import com.mi.onextbox.ui.settings.SettingsDivider
import com.mi.onextbox.ui.settings.SettingsGroup
import com.mi.onextbox.ui.settings.SettingsSection
import com.mi.onextbox.ui.settings.SettingsToggleRow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One Aicy scene; [capability] is the FreeShift capability id it was ported from. */
internal data class AicyScene(
    val key: String,
    val capability: String,
    val title: Int,
    val summary: Int,
)

internal val aicyScenes = listOf(
    AicyScene("suggestion_rotation", "rotation", R.string.aicy_scene_rotation_title, R.string.aicy_scene_rotation_summary),
    AicyScene("suggestion_flashlight", "flashlight", R.string.aicy_scene_flashlight_title, R.string.aicy_scene_flashlight_summary),
    AicyScene("suggestion_hold_screen", "hold_screen", R.string.aicy_scene_hold_screen_title, R.string.aicy_scene_hold_screen_summary),
    AicyScene("suggestion_hang_up", "hang_up", R.string.aicy_scene_hang_up_title, R.string.aicy_scene_hang_up_summary),
    AicyScene("suggestion_install", "install", R.string.aicy_scene_install_title, R.string.aicy_scene_install_summary),
    AicyScene("suggestion_music", "music", R.string.aicy_scene_music_title, R.string.aicy_scene_music_summary),
    AicyScene("suggestion_original_app", "original_app", R.string.aicy_scene_original_app_title, R.string.aicy_scene_original_app_summary),
    AicyScene("suggestion_app_link", "app_link", R.string.aicy_scene_app_link_title, R.string.aicy_scene_app_link_summary),
    AicyScene("suggestion_clipboard", "clipboard", R.string.aicy_scene_clipboard_title, R.string.aicy_scene_clipboard_summary),
    AicyScene("suggestion_calendar", "calendar", R.string.aicy_scene_calendar_title, R.string.aicy_scene_calendar_summary),
    AicyScene("suggestion_phone", "phone", R.string.aicy_scene_phone_title, R.string.aicy_scene_phone_summary),
)

@Composable
internal fun AicySuggestionPage() {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val writeLock = remember { Mutex() }
    var master by remember { mutableStateOf(AicySuggestionSettings.enabled(app)) }
    var enhanced by remember { mutableStateOf(AicySuggestionSettings.enhanced(app)) }
    var scenes by remember { mutableStateOf(AicySuggestionSettings.sceneKeys.associateWith { false }) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(app) {
        scenes = AicySuggestionSettings.sceneKeys.associateWith { key ->
            AicySuggestionSettings.sceneEnabled(app, key)
        }
    }

    fun write(action: suspend () -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { writeLock.withLock { action() } }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // Fall through to the re-read below.
            } finally {
                saving = false
                master = AicySuggestionSettings.enabled(app)
                enhanced = AicySuggestionSettings.enhanced(app)
                scenes = AicySuggestionSettings.sceneKeys.associateWith { key ->
                    AicySuggestionSettings.sceneEnabled(app, key)
                }
            }
        }
    }

    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.aicy_suggestion_title),
            summary = stringResource(R.string.aicy_suggestion_summary),
            checked = master,
            interactionEnabled = !saving,
            onCheckedChange = { next ->
                master = next
                write { AicySuggestionSettings.setEnabled(app, next) }
            },
        )
        SettingsDivider()
        SettingsToggleRow(
            title = stringResource(R.string.aicy_enhancement_title),
            summary = stringResource(R.string.aicy_enhancement_summary),
            checked = enhanced,
            enabled = master,
            interactionEnabled = !saving,
            onCheckedChange = { next ->
                enhanced = next
                write { AicySuggestionSettings.setEnhanced(app, next) }
            },
        )
    }

    SettingsSection(title = stringResource(R.string.aicy_scenes_title))
    SettingsGroup {
        val sceneReady = master && enhanced
        aicyScenes.forEachIndexed { index, scene ->
            SettingsToggleRow(
                title = stringResource(scene.title),
                summary = stringResource(scene.summary),
                checked = scenes[scene.key] == true,
                enabled = sceneReady,
                interactionEnabled = !saving,
                hasDividerAbove = index > 0,
                hasDividerBelow = index < aicyScenes.lastIndex,
                onCheckedChange = { next ->
                    scenes = scenes + (scene.key to next)
                    write { AicySuggestionSettings.setScene(app, scene.key, next) }
                },
            )
        }
    }
}
