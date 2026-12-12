package com.mi.onextbox.lsp

import android.content.Context
import com.mi.onextbox.lsp.compat.HookConfigSnapshot

/**
 * Aicy suggestion configuration: one master switch, one enhancement switch and the per-scene
 * switches. Keys keep the FreeShift names (`suggestion_*`) so every entry stays traceable to the
 * reverse-engineering notes.
 *
 * Gate: scene = master && enhancement && scene switch. The enhancement switch defaults to the
 * master switch, exactly like the reference implementation.
 */
internal object AicySuggestionSettings {
    const val MASTER = "suggestion_enabled"
    const val ENHANCEMENT = "suggestion_enhancement_enabled"

    val sceneKeys = listOf(
        "suggestion_rotation",
        "suggestion_flashlight",
        "suggestion_hold_screen",
        "suggestion_hang_up",
        "suggestion_install",
        "suggestion_music",
        "suggestion_original_app",
        "suggestion_app_link",
        "suggestion_clipboard",
        "suggestion_calendar",
        "suggestion_phone",
    )

    val keys: Set<String> = setOf(MASTER, ENHANCEMENT) + sceneKeys

    fun enabled(context: Context): Boolean = LspPreferenceStore.readBoolean(context, MASTER, false)

    fun enhanced(context: Context): Boolean =
        LspPreferenceStore.prefs(context).getBoolean(ENHANCEMENT, enabled(context))

    fun sceneEnabled(context: Context, key: String): Boolean =
        // FreeShift y84.java:46 defaults every scene key to true; only the master switch is false.
        LspPreferenceStore.prefs(context).getBoolean(key, true)

    fun setEnabled(context: Context, value: Boolean) =
        ModernXposedPreferenceSync.setBooleanAndSync(context, MASTER, value)

    fun setEnhanced(context: Context, value: Boolean) =
        ModernXposedPreferenceSync.setBooleanAndSync(context, ENHANCEMENT, value)

    fun setScene(context: Context, key: String, value: Boolean) =
        ModernXposedPreferenceSync.setBooleanAndSync(context, key, value)

    fun enabledXposed(): Boolean = HookConfigSnapshot.boolean(MASTER, false) == true

    fun enhancedXposed(): Boolean = HookConfigSnapshot.boolean(ENHANCEMENT, true) == true

    /** True only when the master, the enhancement switch and the scene itself are all on. */
    fun activeXposed(key: String): Boolean =
        enabledXposed() && enhancedXposed() && HookConfigSnapshot.boolean(key, true) == true
}
