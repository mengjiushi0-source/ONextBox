package com.mi.onextbox.ui.screens

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.mi.onextbox.R
import com.mi.onextbox.lsp.LspPreferenceStore
import com.mi.onextbox.lsp.NotificationArchiveRules
import com.mi.onextbox.lsp.NotificationArchiveSettings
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
import java.text.Collator

/**
 * Notification archive: one master switch, one transient archive view and a per-app rule list.
 * Rules are plain preferences, so the SystemUI hook picks them up without IPC.
 */
@Composable
internal fun NotificationArchivePage() {
    val app = LocalContext.current.applicationContext
    val locale = LocalConfiguration.current.locales[0]
    val scope = rememberCoroutineScope()
    val writeLock = remember { Mutex() }
    var enabled by remember { mutableStateOf(NotificationArchiveSettings.enabled(app)) }
    var archiveView by remember { mutableStateOf(NotificationArchiveSettings.view(app)) }
    var rules by remember { mutableStateOf(NotificationArchiveSettings.rules(app)) }
    var apps by remember { mutableStateOf(emptyList<ManageableApp>()) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(locale) {
        apps = try {
            withContext(Dispatchers.IO) {
                val collator = Collator.getInstance(locale)
                ManageableAppCatalog.load(app, locale).sortedWith { left, right ->
                    collator.compare(left.label, right.label)
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            emptyList()
        }
    }

    DisposableEffect(app) {
        val prefs = LspPreferenceStore.prefs(app)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (!saving && NotificationArchiveSettings.isArchivePreference(key)) {
                enabled = NotificationArchiveSettings.enabled(app)
                archiveView = NotificationArchiveSettings.view(app)
                rules = NotificationArchiveSettings.rules(app)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val archivedPackages = remember(rules) {
        rules.filter { it.archived && it.channelId == null }
            .mapTo(HashSet()) { rule -> rule.uid to rule.packageName }
    }

    SettingsGroup {
        SettingsToggleRow(
            title = stringResource(R.string.notification_archive_title),
            summary = stringResource(R.string.notification_archive_summary),
            checked = enabled,
            interactionEnabled = !saving,
            onCheckedChange = { next ->
                if (!saving) {
                    saving = true
                    enabled = next
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                writeLock.withLock { NotificationArchiveSettings.set(app, next) }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            enabled = NotificationArchiveSettings.enabled(app)
                        } finally {
                            saving = false
                            enabled = NotificationArchiveSettings.enabled(app)
                        }
                    }
                }
            },
        )
        SettingsDivider()
        SettingsToggleRow(
            title = stringResource(R.string.notification_archive_view_title),
            summary = stringResource(R.string.notification_archive_view_summary),
            checked = archiveView,
            enabled = enabled,
            interactionEnabled = !saving,
            onCheckedChange = { next ->
                if (!saving) {
                    saving = true
                    archiveView = next
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                writeLock.withLock { NotificationArchiveSettings.setView(app, next) }
                            }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            archiveView = NotificationArchiveSettings.view(app)
                        } finally {
                            saving = false
                            archiveView = NotificationArchiveSettings.view(app)
                        }
                    }
                }
            },
        )
    }

    SettingsSection(title = stringResource(R.string.notification_archive_apps_title))
    SettingsGroup {
        apps.forEachIndexed { index, item ->
            val archived = (item.uid to item.packageName) in archivedPackages
            SettingsToggleRow(
                title = item.label,
                summary = item.packageName,
                checked = archived,
                enabled = enabled,
                interactionEnabled = !saving,
                hasDividerAbove = index > 0,
                hasDividerBelow = index < apps.lastIndex,
                onCheckedChange = { next ->
                    if (!saving) {
                        saving = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    writeLock.withLock {
                                        NotificationArchiveSettings.setArchived(
                                            app, item.uid, item.packageName, null, next,
                                        )
                                    }
                                }
                            } catch (cancel: CancellationException) {
                                throw cancel
                            } catch (_: Exception) {
                                // The preference listener resynchronises on the next change.
                            } finally {
                                saving = false
                                rules = NotificationArchiveSettings.rules(app)
                            }
                        }
                    }
                },
            )
        }
    }
}
