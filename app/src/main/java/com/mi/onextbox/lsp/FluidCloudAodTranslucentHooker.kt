package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Method
import kotlin.math.pow

/**
 * 1:1 port of the C17 "AOD notification translucent glass" path:
 * `FluidCloudHook.java:1541-1616` (`hookBottomHighlight`, the
 * `applyAodProgressToNotificationBlurParams` hook) plus the easing at `:801-809`.
 *
 * While the notification row fades into AOD, the native recipe multiplies the stroke line and
 * inner shadow alphas down and keeps the black plate, which reads as an opaque block. C17 instead
 * scales those alphas by (1 - eased*0.65) and (1 - eased) and leaves the plate translucent, so the
 * card fades like the media card. C17 default is off (`ConfigStore.java:754`).
 *
 * Only notification-owned params are touched: the sets below are filled by the rim tint hook, which
 * already rejects media carousel owners, so a media card recipe is never rescaled here.
 */
internal object FluidCloudAodTranslucentHooker {
    private const val TAG = "ONextBox-FluidTuning"

    private const val CLS_PLATFORM_BLUR_MGR = "com.oplus.systemui.notification.blur.NotificationPlatFormBlurParamsManager"
    private const val CLS_BLUR_MODE = "com.oplus.systemui.notification.row.material.NotificationBlurMode"

    /** Normal (non-media) notification params, filled by [FluidCloudAppearanceHooker]. */
    internal val normalStroke = FluidCloudWeakIdentityCache<Boolean>()
    internal val normalShadow = FluidCloudWeakIdentityCache<Boolean>()

    private var platformBlurManager: Class<*>? = null
    private var warned = false

    fun hook(loader: ClassLoader, isEnabled: () -> Boolean) {
        if (!isEnabled()) return
        runCatching {
            val manager = ModernReflect.findClassIfExists(CLS_PLATFORM_BLUR_MGR, loader)
            val blurMode = ModernReflect.findClassIfExists(CLS_BLUR_MODE, loader)
            if (manager == null || blurMode == null) {
                if (!warned) {
                    warned = true
                    HookLog.w(TAG, "[FluidTuning] AOD translucent: platform blur symbols missing (mgr=$manager mode=$blurMode)")
                }
                return
            }
            platformBlurManager = manager
            val stroke = ModernReflect.findClassIfExists("com.oplus.posteffect.params.GradientStrokeLineParams", loader)
            val shadow = ModernReflect.findClassIfExists("com.oplus.posteffect.params.InnerShadowParams", loader)
            if (stroke == null || shadow == null) {
                if (!warned) {
                    warned = true
                    HookLog.w(TAG, "[FluidTuning] AOD translucent: params classes missing (stroke=$stroke shadow=$shadow)")
                }
                return
            }
            val target = manager.declaredMethods.firstOrNull {
                it.name == "applyAodProgressToNotificationBlurParams" && it.parameterCount == 4
            }
            if (target == null) {
                if (!warned) {
                    warned = true
                    HookLog.w(TAG, "[FluidTuning] AOD translucent: applyAodProgressToNotificationBlurParams missing")
                }
                return
            }
            ModernHookRegistry.installFast("$TAG:aod:apply", target, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching { applyAodProgress(chain, isEnabled) }
                    .onFailure { HookLog.w(TAG, "AOD translucent hook error", it) }
                result
            })
            HookLog.i(TAG, "[FluidTuning] AOD notification translucent hook installed")
        }.onFailure { HookLog.w(TAG, "AOD translucent hook unavailable", it) }
    }

    /** Body of C17 `hookBottomHighlight`'s afterHookedMethod (`:1546-1609`). */
    private fun applyAodProgress(chain: XposedInterface.Chain, isEnabled: () -> Boolean) {
        if (!isEnabled()) return
        if (chain.args.size < 4) return
        val args = chain.args
        val blurMode = args[3] ?: return
        if (FluidCloudAppearanceRules.isShadeBlurModeName(blurMode.toString())) return

        val raw = (args[2] as? Float) ?: 0f
        val eased = easeAodProgress(FluidCloudAppearanceRules.clamp01(raw))
        val keep = 1f - eased
        val strokeKeep = 1f - eased * 0.65f

        val strokeParams = args[0]
        val shadowParams = args[1]

        val isMediaStroke = strokeParams == null
        val isMediaShadow = shadowParams == null
        val isNormalStroke = !isMediaStroke && normalStroke[strokeParams] == true
        val isNormalShadow = !isMediaShadow && normalShadow[shadowParams] == true

        if (isNormalStroke || isNormalShadow) {
            val strokeGroup = staticCall(blurMode, "getCurrentNotificationStrokeLineGroup")
            val shadowGroup = staticCall(blurMode, "getCurrentNotificationInnerShadowGroup")

            if (isNormalStroke && strokeGroup != null) {
                val near = noArg(strokeGroup, "resolveStrokeLineAlphaNear") as? Float
                val far = noArg(strokeGroup, "resolveStrokeLineAlphaFar") as? Float
                if (near != null) callFloat(strokeParams, "setStrokeLineAlphaNear", near * strokeKeep)
                if (far != null) callFloat(strokeParams, "setStrokeLineAlphaFar", far * strokeKeep)
            }
            if (isNormalShadow && shadowGroup != null) {
                val maxAlpha = noArg(shadowGroup, "resolveOffsetShadowMaxAlpha") as? Float
                val minAlpha = noArg(shadowGroup, "resolveOffsetShadowMinAlpha") as? Float
                val noOffset = noArg(shadowGroup, "resolveNoOffsetShadowAlpha") as? Float
                if (maxAlpha != null) callFloat(shadowParams, "setOffsetShadowMaxAlpha", maxAlpha * keep)
                if (minAlpha != null) callFloat(shadowParams, "setOffsetShadowMinAlpha", minAlpha * keep)
                if (noOffset != null) callFloat(shadowParams, "setNoOffsetShadowAlpha", noOffset * keep)
            }
        }
    }

    /** C17 `easeAodProgress` (`:801-809`). */
    private fun easeAodProgress(progress: Float): Float {
        val clamped = FluidCloudAppearanceRules.clamp01(progress)
        if (clamped <= 0.001f) return 0f
        if (clamped >= 0.999f) return 1f
        return clamped.toDouble().pow(1.45).toFloat()
    }

    private fun staticCall(target: Any, name: String): Any? {
        val owner = target.javaClass
        val method = findMethod(owner, name) ?: return null
        return runCatching { method.invoke(null) }.getOrNull()
    }

    private fun noArg(target: Any, name: String): Any? {
        val method = findMethod(target.javaClass, name) ?: return null
        return runCatching { method.invoke(target) }.getOrNull()
    }

    private fun callFloat(target: Any, name: String, value: Float) {
        val method = findMethod(target.javaClass, name, Float::class.javaPrimitiveType!!) ?: return
        runCatching { method.invoke(target, value) }
    }

    private fun findMethod(cls: Class<*>, name: String, vararg types: Class<*>): Method? {
        var target: Class<*>? = cls
        while (target != null) {
            try {
                return target.getDeclaredMethod(name, *types).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                target = target.superclass
            } catch (_: Throwable) {
                return null
            }
        }
        return null
    }
}