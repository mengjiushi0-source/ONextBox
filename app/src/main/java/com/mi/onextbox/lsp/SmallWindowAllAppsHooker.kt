package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernMethodHook
import com.mi.onextbox.lsp.compat.ModernReflect

/**
 * M1 — allow every app to enter a flexible (floating) window.
 *
 * The anchor classes and method names are taken verbatim from the FreeShift reverse-engineering
 * notes, which were produced on the same ColorOS 17 / SDK 37 generation as the target device.
 * FreeShift resolves these vendor classes by their unobfuscated names (`Class.forName`), not by
 * dex scanning, so the same approach is used here:
 *
 *  - `com.android.server.wm.FlexibleWindowUtils.isSupportFlexibleWindow(..)` → true
 *  - `com.android.server.wm.FlexibleWindowUtils.isInFlexibleTaskBlackList(..)` → false
 *
 * Every step is candidate-based and non-throwing. When a symbol cannot be resolved the module only
 * logs and leaves stock behaviour in place, so a system update degrades instead of breaking.
 * `SymbolDiagnostic` resolves and prints signatures without installing any hook.
 */
internal object SmallWindowAllAppsHooker {
    private const val TAG = "ONextBox-SmallWindowAllApps"

    /** Ordered candidates; the first one present in the process wins. */
    private val classCandidates = listOf(
        "com.android.server.wm.FlexibleWindowUtils",
        "com.oplus.flexiblewindow.FlexibleWindowUtils",
        "com.android.server.wm.FlexibleWindowManagerService",
    )

    private const val ADMISSION = "isSupportFlexibleWindow"

    /**
     * Second gate. This build has no `isInFlexibleTaskBlackList`; the constant stays so a system
     * update that restores it is picked up, and the miss is logged instead of silent.
     */
    private const val BLACKLIST = "isInFlexibleTaskBlackList"

    private fun allApps() = enabled(LspConfig.SmallWindowFeature.AllApps)

    private fun diagnostic() = enabled(LspConfig.SmallWindowFeature.SymbolDiagnostic)

    private fun enabled(feature: LspConfig.SmallWindowFeature) =
        LspConfig.isSmallWindowFeatureEnabledXposed(feature)

    fun hook(loader: ClassLoader) {
        HookLog.i(TAG, "Requested (allApps=${allApps()} diagnostic=${diagnostic()})")
        SystemUiHookActivation.installReversible(
            "small-window:all-apps",
            setOf(
                LspConfig.SmallWindowFeature.AllApps.key,
                LspConfig.SmallWindowFeature.SymbolDiagnostic.key,
            ),
            { allApps() || diagnostic() },
        ) { install(loader) }
    }

    private fun install(loader: ClassLoader) {
        val type = classCandidates.firstNotNullOfOrNull { name ->
            val resolved = runCatching { ModernReflect.findClass(name, loader) }.getOrNull()
            if (resolved != null) HookLog.i(TAG, "Resolved $name")
            resolved
        }
        if (type == null) {
            HookLog.w(TAG, "FlexibleWindowUtils absent in this build; admission stays stock")
            return
        }
        val admission = type.declaredMethods.filter { it.name == ADMISSION && isBoolean(it) }
        val blacklist = type.declaredMethods.filter { it.name == BLACKLIST && isBoolean(it) }
        admission.forEach { HookLog.i(TAG, "candidate ${describe(it)}") }
        blacklist.forEach { HookLog.i(TAG, "candidate ${describe(it)}") }
        if (blacklist.isEmpty()) {
            // Verified on PLJ110 (oplus-services classes3.dex): FlexibleWindowUtils exposes 445
            // member names and none of them is `isInFlexibleTaskBlackList`. Siblings are reported
            // but not hooked: choosing one without evidence would change admission semantics.
            val siblings = type.declaredMethods.map { it.name }
                .filter { it.contains("BlackList", ignoreCase = true) }
                .distinct()
            HookLog.w(TAG, "$BLACKLIST absent; blacklist siblings=$siblings")
        }
        if (admission.isEmpty() && blacklist.isEmpty()) {
            HookLog.w(TAG, "No admission or blacklist method matched in ${type.name}")
            return
        }
        if (diagnostic() && !allApps()) {
            HookLog.i(TAG, "Diagnostic mode: signatures logged, nothing hooked")
            return
        }
        admission.forEach { hookReturning(it, "admission", true) }
        blacklist.forEach { hookReturning(it, "blacklist", false) }
        HookLog.i(TAG, "All-app small-window admission hook installed")
    }

    private fun isBoolean(method: java.lang.reflect.Method): Boolean =
        method.returnType == Boolean::class.javaPrimitiveType ||
            method.returnType == java.lang.Boolean::class.java

    private fun describe(method: java.lang.reflect.Method): String =
        "${method.name}(${method.parameterTypes.joinToString(",") { it.simpleName }})"

    private fun hookReturning(method: java.lang.reflect.Method, label: String, value: Boolean) {
        runCatching {
            method.isAccessible = true
            ModernHookRegistry.installCompatMigrating(
                "$TAG:$label:${method.declaringClass.name}:${method.name}",
                method, 0,
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (allApps()) param.result = value
                    }
                },
            )
        }.onFailure { HookLog.w(TAG, "Unable to hook $label ${describe(method)}", it) }
    }
}
