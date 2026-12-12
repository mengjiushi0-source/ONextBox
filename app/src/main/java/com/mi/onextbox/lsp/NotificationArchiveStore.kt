package com.mi.onextbox.lsp

import android.content.Context
import android.content.SharedPreferences

/**
 * Rule storage in the reference module's own location and wire format.
 *
 * Reference: FreeShift `xy2.java`
 *  - `:70` the store is `createDeviceProtectedStorageContext()
 *    .getSharedPreferences("fusionx_notification_archive", 0)` — device-protected so both the
 *    settings process and the notification service can read it before user unlock.
 *  - `:524` the primary key is `app_channel_rules_v2`, with `channel_rules_v1` as the legacy key.
 *  - `vd1.java:205-214` each rule is one JSON array string `[uid, package, channel|null, on]`
 *    inside a StringSet.
 *
 * The legacy ONextBox key (`NotificationArchiveRules.STORAGE_KEY`, mirrored into the framework
 * preferences) is kept in sync on every write, so SystemUI keeps working through
 * [HookConfigSnapshot] and nothing regresses while the reference file becomes authoritative.
 */
internal object NotificationArchiveStore {
    const val FILE = "fusionx_notification_archive"
    const val KEY_V2 = "app_channel_rules_v2"
    const val KEY_V1 = "channel_rules_v1"

    private fun prefs(context: Context): SharedPreferences =
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Reads the reference store; migrates the legacy key once when the file is still empty. */
    fun read(context: Context): Set<NotificationArchiveRules.Rule> {
        val raw = runCatching {
            val p = prefs(context)
            p.getStringSet(KEY_V2, null) ?: p.getStringSet(KEY_V1, null)
        }.getOrNull()

        // Only an actually present key is authoritative; a missing key must fall through to the
        // legacy mirror, otherwise the first read would silently drop existing rules.
        if (raw != null) {
            return raw.mapNotNullTo(LinkedHashSet()) { NotificationArchiveRules.decodeJson(it) }
        }
        return migrateLegacy(context)
    }

    private fun migrateLegacy(context: Context): Set<NotificationArchiveRules.Rule> {
        val legacy = runCatching {
            NotificationArchiveRules.decode(
                LspPreferenceStore.prefs(context)
                    .getStringSet(NotificationArchiveRules.STORAGE_KEY, emptySet()).orEmpty(),
            )
        }.getOrDefault(emptySet())
        if (legacy.isEmpty()) return emptySet()
        runCatching { write(context, legacy) }
        return legacy
    }

    /** Writes the reference store and mirrors the legacy key so the SystemUI snapshot stays valid. */
    fun write(context: Context, rules: Collection<NotificationArchiveRules.Rule>) {
        val encoded = rules.mapTo(LinkedHashSet()) { NotificationArchiveRules.encodeJson(it) }
        runCatching {
            prefs(context).edit().putStringSet(KEY_V2, encoded).commit()
        }
        // Mirror for HookConfigSnapshot readers; failure here must not lose the primary write.
        runCatching {
            LspPreferenceStore.prefs(context).edit()
                .putStringSet(NotificationArchiveRules.STORAGE_KEY, NotificationArchiveRules.encode(rules))
                .commit()
        }
    }

    /** Key filter for the preference listeners (device-protected file and the mirror). */
    fun isStoreKey(key: String?): Boolean =
        key == null || key == KEY_V2 || key == KEY_V1 || key == NotificationArchiveRules.STORAGE_KEY
}
