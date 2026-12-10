package com.mi.onextbox.lsp

import android.content.Context
import com.mi.onextbox.lsp.compat.HookConfigSnapshot

/**
 * Notification archive configuration.
 *
 * Both the master switch and the rule set live in the normal ONextBox preferences, which are
 * mirrored into the framework preferences. SystemUI therefore reads them through
 * [HookConfigSnapshot] with no IPC and no extra permission. A local preference change publishes
 * itself, so [saveRules] needs no explicit sync call.
 */
internal object NotificationArchiveSettings {
    const val KEY = "notification_archive_enabled"
    const val VIEW_KEY = "notification_archive_view_active"

    fun enabled(context: Context): Boolean = LspPreferenceStore.readBoolean(context, KEY, false)

    fun enabledXposed(): Boolean = HookConfigSnapshot.boolean(KEY, false) == true

    /** Local read of the transient archive view, used by the settings screen only. */
    fun view(context: Context): Boolean = LspPreferenceStore.readBoolean(context, VIEW_KEY, false)

    fun viewXposed(): Boolean = HookConfigSnapshot.boolean(VIEW_KEY, false) == true

    /** Call off the main thread, exactly like every other framework-mirrored switch. */
    fun set(context: Context, value: Boolean) =
        ModernXposedPreferenceSync.setBooleanAndSync(context, KEY, value)

    fun setView(context: Context, value: Boolean) =
        ModernXposedPreferenceSync.setBooleanAndSync(context, VIEW_KEY, value)

    fun isArchivePreference(key: String?): Boolean =
        key == null || key == KEY || key == VIEW_KEY || key == NotificationArchiveRules.STORAGE_KEY

    fun rules(context: Context): Set<NotificationArchiveRules.Rule> =
        NotificationArchiveRules.decode(
            LspPreferenceStore.prefs(context)
                .getStringSet(NotificationArchiveRules.STORAGE_KEY, emptySet()).orEmpty(),
        )

    fun saveRules(context: Context, rules: Collection<NotificationArchiveRules.Rule>) {
        check(
            LspPreferenceStore.prefs(context).edit()
                .putStringSet(NotificationArchiveRules.STORAGE_KEY, NotificationArchiveRules.encode(rules))
                .commitOrReport(),
        )
    }

    // The framework snapshot is replaced atomically, so its identity is a sufficient cache key:
    // hook callbacks run once per notification and must not decode the rule set every time.
    @Volatile private var cachedIdentity: Any? = null
    @Volatile private var cachedRules: Set<NotificationArchiveRules.Rule> = emptySet()

    fun rulesXposed(): Set<NotificationArchiveRules.Rule> {
        val identity = HookConfigSnapshot.identity ?: return emptySet()
        if (identity === cachedIdentity) return cachedRules
        val decoded = NotificationArchiveRules.decode(
            HookConfigSnapshot.stringSet(NotificationArchiveRules.STORAGE_KEY, emptySet()).orEmpty(),
        )
        cachedIdentity = identity
        cachedRules = decoded
        return decoded
    }

    fun archivedXposed(target: NotificationArchiveRules.Target): Boolean =
        NotificationArchiveRules.archived(rulesXposed(), target)

    /** Toggle one app-level rule and persist the whole set. */
    fun setArchived(context: Context, uid: Int, packageName: String, channelId: String?, archived: Boolean) {
        val target = NotificationArchiveRules.target(uid, packageName, channelId) ?: return
        val rule = NotificationArchiveRules.Rule(target.uid, target.packageName, target.channelId, archived)
        saveRules(context, NotificationArchiveRules.withRule(rules(context), rule))
    }
}
