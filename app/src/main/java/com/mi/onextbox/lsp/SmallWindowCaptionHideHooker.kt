package com.mi.onextbox.lsp

import android.view.View
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field

/**
 * M3 visual stealth for the flexible-window caption: hide the three-dot control affordance.
 *
 * Reference: FreeShift `cc1.java` (byte 2 installer) plus the handoff note
 * `02_移植对照建议.md` §三 M3 — "三点视觉隐身（不裁剪）": the caption's `mControlView` and
 * `mControlBackgroundView` are faded out with `setTransitionAlpha(0f)`, and **nothing else** is
 * touched. `WindowInsets` and `SurfaceControl.setCrop` are explicitly out of scope, so the window
 * keeps its full size and gestures keep working.
 *
 * Verified on PLJ110 (ColorOS 17.0.2.300) by dumping `oplus-services.jar`:
 * `Lcom/android/server/wm/FlexibleCaptionView;` declares `mControlView` and
 * `mControlBackgroundView` (dexdump, oplus-services classes3.dex).
 *
 * The original alpha is cached per view so turning the switch off restores the stock affordance
 * instead of leaving it invisible.
 */
internal object SmallWindowCaptionHideHooker {
    private const val TAG = "ONextBox-SmallWindowPolicy"

    private const val CLS_CAPTION_VIEW = "com.android.server.wm.FlexibleCaptionView"
    private const val FIELD_CONTROL = "mControlView"
    private const val FIELD_CONTROL_BG = "mControlBackgroundView"

    private val originalAlpha = FluidCloudWeakIdentityCache<Float>()

    private fun enabled() =
        LspConfig.isSmallWindowFeatureEnabledXposed(LspConfig.SmallWindowFeature.CaptionControlsHidden)

    fun hook(loader: ClassLoader) {
        runCatching {
            val cls = ModernReflect.findClassIfExists(CLS_CAPTION_VIEW, loader)
            if (cls == null) {
                HookLog.w(TAG, "FlexibleCaptionView absent; caption controls stay stock")
                return
            }
            val fields = listOf(FIELD_CONTROL, FIELD_CONTROL_BG).mapNotNull { name ->
                runCatching { cls.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
            }
            if (fields.isEmpty()) {
                HookLog.w(TAG, "FlexibleCaptionView control fields missing; nothing hookable")
                return
            }
            val attached = runCatching { cls.getDeclaredMethod("onAttachedToWindow") }.getOrNull()
            if (attached == null) {
                HookLog.w(TAG, "FlexibleCaptionView#onAttachedToWindow missing; caption hooks skipped")
                return
            }
            ModernHookRegistry.installFast("$TAG:captionAttach", attached, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                (chain.thisObject as? View)?.let { view -> runCatching { apply(view, fields) } }
                result
            })
            val setVisibility = runCatching {
                cls.getDeclaredMethod("setVisibility", Integer.TYPE)
            }.getOrNull()
            if (setVisibility != null) {
                ModernHookRegistry.installFast("$TAG:captionVisibility", setVisibility, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    (chain.thisObject as? View)?.let { view -> runCatching { apply(view, fields) } }
                    result
                })
            }
            HookLog.i(TAG, "[FluidTuning] FlexibleCaptionView control hooks installed (${fields.size} fields)")
        }.onFailure { HookLog.w(TAG, "Caption control hook unavailable", it) }
    }

    private fun apply(caption: View, fields: List<Field>) {
        val hide = enabled()
        for (field in fields) {
            val control = runCatching { field.get(caption) as? View }.getOrNull() ?: continue
            val original = originalAlpha[control] ?: control.transitionAlpha.also { originalAlpha.put(control, it) }
            val target = if (hide) 0f else original
            if (control.transitionAlpha != target) control.transitionAlpha = target
        }
    }
}
