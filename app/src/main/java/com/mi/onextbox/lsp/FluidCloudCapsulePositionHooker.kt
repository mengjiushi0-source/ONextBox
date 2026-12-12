package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * 1:1 port of C17 `CapsulePositionHook` (170 lines): move the lock screen / AOD capsule down to the
 * under-display fingerprint centre, plus a user offset.
 *
 * Reference anchors:
 *  - `CapsulePositionHook.java:5-9` class names and `RAISE_OFFSET = 96`
 *  - `:30-58` hook `OplusKeyguardStyleBaseUIControllerImpl.updateCapsulePosition` to learn `haveFp()`
 *  - `:78-119` hook `OplusNotificationCapsuleInteractorImpl.updatePosition(int)` and rewrite the arg
 *  - `:122-169` `computeTargetMargin` = fpMargin - pressedSize/2 - itemHeight/2 + 96 + userOffset
 *  - `ConfigStore.java:750-751` defaults: align=false, offset=0
 *
 * When fingerprint unlock is disabled (`haveFp == false`) the margin is left untouched, exactly like
 * the reference, so a device without UDfps keeps stock positioning.
 */
internal object FluidCloudCapsulePositionHooker {
    private const val TAG = "ONextBox-FluidTuning"

    private const val CLS_STYLE_CTRL = "com.oplus.systemui.keyguard.clockstyle.OplusKeyguardStyleBaseUIControllerImpl"
    private const val CLS_INTERACTOR = "com.oplus.systemui.notification.lockscreen.OplusNotificationCapsuleInteractorImpl"
    private const val CLS_CAPSULE_CONFIG = "com.oplus.systemui.notification.lockscreen.config.CapsuleConfig"
    private const val CLS_FP_UTILS = "com.oplus.systemi.biometrics.finger.KeyguardFingerprintUtils"
    private const val CLS_FP_UTILS_REAL = "com.oplus.systemui.biometrics.finger.KeyguardFingerprintUtils"

    /** C17 `CapsulePositionHook.RAISE_OFFSET`. */
    private const val RAISE_OFFSET = 96

    @Volatile private var hasFp: Boolean? = null
    @Volatile private var capsuleCfg: Any? = null
    @Volatile private var fpInstance: Any? = null
    @Volatile private var getIconMarginBottom: Method? = null
    @Volatile private var getPressedIconSize: Method? = null
    @Volatile private var getItemHeight: Method? = null
    @Volatile private var haveFpMethod: Method? = null

    private fun enabled() = LspConfig.isFluidCloudCapsuleAlignEnabledXposed()

    private fun offset() = LspConfig.fluidCloudCapsuleOffsetXposed()

    fun hook(loader: ClassLoader) {
        if (!enabled() && offset() == 0) return
        hookStyleController(loader)
        hookInteractor(loader)
    }

    /** C17 `hookStyleController` (`:30-58`). */
    private fun hookStyleController(loader: ClassLoader) {
        runCatching {
            val cls = ModernReflect.findClassIfExists(CLS_STYLE_CTRL, loader) ?: return
            val method = cls.declaredMethods.firstOrNull { it.name == "updateCapsulePosition" } ?: return
            ModernHookRegistry.installFast("$TAG:capsule:haveFp", method, XposedInterface.Hooker { chain ->
                val self = chain.thisObject
                if (self != null) {
                    runCatching {
                        val m = haveFpMethod?.takeIf { it.declaringClass.isInstance(self) }
                            ?: self.javaClass.getMethod("haveFp").also { haveFpMethod = it }
                        (m.invoke(self) as? Boolean)?.let { hasFp = it }
                    }
                }
                chain.proceed()
            })
            HookLog.i(TAG, "[FluidTuning] capsule position: haveFp hook installed")
        }.onFailure { HookLog.w(TAG, "capsule haveFp hook unavailable", it) }
    }

    /** C17 `hookInteractor` (`:78-119`). */
    private fun hookInteractor(loader: ClassLoader) {
        runCatching {
            val cls = ModernReflect.findClassIfExists(CLS_INTERACTOR, loader) ?: return
            val method = cls.declaredMethods.firstOrNull {
                it.name == "updatePosition" && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Integer.TYPE
            } ?: return
            ModernHookRegistry.installFast("$TAG:capsule:updatePosition", method, XposedInterface.Hooker { chain ->
                val original = chain.getArg(0) as? Int ?: return@Hooker chain.proceed()
                // C17 keeps stock positioning when fingerprint unlock is unavailable.
                if (hasFp == false) return@Hooker chain.proceed()
                val target = runCatching { computeTargetMargin(loader, offset()) }.getOrDefault(-1)
                if (target < 0) return@Hooker chain.proceed()
                if (target != original) {
                    HookLog.i(TAG, "[FluidTuning] capsule updatePosition($original) -> $target (align=${enabled()} offset=${offset()})")
                }
                chain.proceed(arrayOf<Any?>(target))
            })
            HookLog.i(TAG, "[FluidTuning] capsule position: updatePosition hook installed")
        }.onFailure { HookLog.w(TAG, "capsule updatePosition hook unavailable", it) }
    }

    /** C17 `computeTargetMargin` (`:122-169`). */
    private fun computeTargetMargin(loader: ClassLoader, userOffset: Int): Int {
        var fp = fpInstance
        var marginMethod = getIconMarginBottom
        var sizeMethod = getPressedIconSize
        if (fp == null || marginMethod == null || sizeMethod == null) {
            val utils = ModernReflect.findClassIfExists(CLS_FP_UTILS_REAL, loader)
                ?: ModernReflect.findClassIfExists(CLS_FP_UTILS, loader)
                ?: return -1
            val instance = utils.getField("INSTANCE").get(null)
            marginMethod = utils.getMethod("getIconMarginBottom")
            sizeMethod = utils.getMethod("getPressedIconSize")
            fpInstance = instance
            getIconMarginBottom = marginMethod
            getPressedIconSize = sizeMethod
            fp = instance
        }
        val margin = (marginMethod!!.invoke(fp) as Number).toInt()
        val pressed = (sizeMethod!!.invoke(fp) as Number).toInt()

        var cfg = capsuleCfg
        var itemMethod = getItemHeight
        if (cfg == null || itemMethod == null) {
            val configCls = ModernReflect.findClassIfExists(CLS_CAPSULE_CONFIG, loader) ?: return -1
            cfg = configCls.getField("INSTANCE").get(null)
            itemMethod = configCls.getMethod("getItemHeight")
            capsuleCfg = cfg
            getItemHeight = itemMethod
        }
        val item = (itemMethod!!.invoke(cfg) as Number).toInt()

        if (margin <= 0 || pressed <= 0 || item <= 0) return -1
        val fpCenter = margin - pressed / 2
        return (fpCenter - item / 2) + RAISE_OFFSET + userOffset
    }
}
