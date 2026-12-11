package com.mi.onextbox.lsp

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap

/**
 * B2 — lock screen Fluid Cloud opacity.
 *
 * Clean-room rewrite (GPLv3) of the C17 lock screen mix pipeline. Reference provenance:
 *  - `FluidCloudHook.java`
 *    - `hookMix` (`:1180-1264`) — `getMixConfig(CardType, BlurMode)` + `customCardPlatformMixConfig()`
 *    - `isCustomOnLockscreen` (`:4250-4308`), `isShadeBlurMode` (`:4340-4358`)
 *    - `resolveLiveAodProgress` (`:840-876`), `easeAodProgress` (`:801-810`)
 *    - `buildMixForOpacity` (`:4411-4464`), `ensureMixCtors` (`:4579-4599`)
 *    - `syncCustomRowLockMix` (`:3882-3900` + 1.1.4 smali `:22327-22821`)
 *    - `hasCustomMixDrifted` (`:2568-2616`), `isMixMatchingExpected` (`:2541-2565`), `argbNearEqual` (`:2529-2539`)
 *    - `applyBlurMixAndLight` (1.1.4 smali `:3411-3589`), `applyBlurColorFast` (smali `:3110-3300`)
 *    - `syncCustomRowMultiPlatformHelper` (`:3847-3880`)
 *    - `restoreShadeCustomRowIfNeeded` (`:3903-3943`)
 *    - `resolvePlatformBlurDrawable` (smali `:20807-20918`), `resolveBlurDrawable` (`:3979-3993`)
 *    - `handleUpdatePlatformBlurParamsAfter` (smali `:12743-13010`)
 *    - `onCustomRowDispatchDrawBefore` (smali `:18397-18720`), `onCustomRowBgDrawBefore` (smali `:18108-18395`)
 *    - `readRowImmersiveProgress` (smali `:19339-19406`)
 *
 * Deliberate narrowings versus the reference (documented, not invented behaviour):
 *  - Stroke / shadow ("highlight") handling is B5 and blur radius scaling is B4; both are omitted.
 *  - `setImmersiveProgress` end-colour writes are B3; here the method is only observed so the
 *    immersive gate can read the live progress.
 *  - `modified` is `lockscreen opacity < 100` only. The reference also rebuilds whenever the AOD
 *    progress is non-zero; keeping 100% fully native is required by the acceptance criteria
 *    ("100% 可完整还原"). The AOD progress still feeds the colour formula while the knob is active.
 *  - Rows parked in the immersive state (`progress >= 0.99`) are left native: that surface is B3.
 *
 * Safety contract: every reflective step and hook body is wrapped in `runCatching`; any failure
 * logs once and falls back to the native rendering path.
 */
internal class FluidCloudLockMixEngine(
    private val enabled: () -> Boolean,
    private val lockscreenOpacity: () -> Int,
    private val materialEnabled: () -> Boolean,
    private val mixBuilder: FluidCloudMixBuilder,
    private val logged: (String, String) -> Unit,
    private val diagnose: (String, Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "ONextBox-FluidTuning"
        const val CARD_CUSTOM = "CUSTOM"

        const val CLS_CUSTOM_ROW = "com.oplus.systemui.statusbar.notification.customcard.OplusCustomRow"
        const val CLS_BG_EXT = "com.oplus.systemui.statusbar.notification.row.NotificationBackgroundViewExtImp"
        const val CLS_PLATFORM_BLUR_DRAWABLE =
            "com.oplusos.systemui.common.blurability.platformblur.PlatformBlurDrawable"

        const val IMMERSIVE_LOW = 0.01f
        const val IMMERSIVE_HIGH = 0.99f
        const val DRIFT_CHECK_INTERVAL_MS = 500L
    }

    private val installedNames = ConcurrentHashMap.newKeySet<String>()
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** Last `ViewBlurManager` seen; the gate needs it when a hook has no receiver. */
    @Volatile private var managerRef: WeakReference<Any>? = null

    /** Native custom-card mix captured once, used to restore when the knob returns to 100%. */
    @Volatile private var stockCustomMix: Any? = null

    /** AOD repository discovered from a background-view extension. */
    @Volatile private var aodRepoRef: WeakReference<Any>? = null

    private val origMixByConfig = FluidCloudWeakIdentityCache<Any>()
    private val lockMixApplied = FluidCloudWeakIdentityCache<Boolean>()
    private val lastLockState = FluidCloudWeakIdentityCache<Int>()
    private val lastDriftCheckMs = FluidCloudWeakIdentityCache<Long>()
    private val lastBlurScaleBits = FluidCloudWeakIdentityCache<Int>()
    private val lastRowImmersiveProgress = FluidCloudWeakIdentityCache<Float>()

    /** Guards the reflective write paths against re-entering our own hooks. */
    private val inSync = ThreadLocal<Boolean>()

    private var customRowClass: Class<*>? = null
    private var platformBlurDrawableClass: Class<*>? = null
    private var cardTypeCustom: Any? = null

    // ------------------------------------------------------------- install

    fun hook(loader: ClassLoader, blurManager: Class<*>?) {
        if (blurManager == null) {
            diagnose("B2 lock mix: ViewBlurManager unresolved", NoSuchMethodException("getMixConfig"))
            return
        }
        runCatching { installMixHooks(loader, blurManager) }
            .onFailure { diagnose("B2 lock mix hooks unavailable", it) }
        runCatching { installUpdatePlatformHook(loader, blurManager) }
            .onFailure { diagnose("B2 updatePlatformBlurParams hook unavailable", it) }
        runCatching { installCustomRowHooks(loader) }
            .onFailure { diagnose("B2 OplusCustomRow hooks unavailable", it) }
        runCatching { installBackgroundExtHooks(loader) }
            .onFailure { diagnose("B2 NotificationBackgroundViewExtImp hooks unavailable", it) }
        logOnce("b2:summary", "B2 lock screen mix hooks installed (${installedNames.joinToString(",")})")
    }

    private fun installMixHooks(loader: ClassLoader, manager: Class<*>) {
        cardTypeCustom = runCatching {
            Reflect.findClassIfExists("com.oplus.systemui.notification.blur.ViewBlurManager\$CardType", loader)
                ?.getField(CARD_CUSTOM)?.get(null)
        }.getOrNull()

        manager.declaredMethods.filter { it.name == "getMixConfig" && it.parameterCount == 2 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:mix:$index", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    runCatching { onGetMixConfig(loader, chain, result) }
                        .onFailure { diagnose("B2 getMixConfig hook error", it) }
                    result
                })
                runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
                installedNames += "mix"
            }

        manager.declaredMethods.filter { it.name == "customCardPlatformMixConfig" && it.parameterCount == 0 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:mixCustom:$index", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    runCatching { onCustomCardPlatformMixConfig(loader, chain, result) }
                        .onFailure { diagnose("B2 customCardPlatformMixConfig hook error", it) }
                    result
                })
                runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
                installedNames += "mixCustom"
            }
    }

    private fun installUpdatePlatformHook(loader: ClassLoader, manager: Class<*>) {
        val proxyClass = Reflect.findClassIfExists(
            "com.oplusos.systemui.common.blurability.ViewBlurProxy", loader,
        ) ?: return
        manager.declaredMethods.filter {
            it.name == "updatePlatformBlurParams" && it.parameterCount == 2 &&
                it.parameterTypes[0] == proxyClass
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:updateParams:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val manager = chain.thisObject
                val proxy = chain.getArg(0)
                if (manager != null && proxy != null) {
                    val view = noArg(proxy, "getView") as? View
                    if (view != null) {
                        if (Looper.myLooper() == Looper.getMainLooper()) {
                            runCatching { onUpdatePlatformBlurParams(loader, manager, proxy, view) }
                                .onFailure { diagnose("B2 updatePlatformBlurParams hook error", it) }
                        } else {
                            mainHandler.post {
                                runCatching { onUpdatePlatformBlurParams(loader, manager, proxy, view) }
                                    .onFailure { diagnose("B2 updatePlatformBlurParams deferred error", it) }
                            }
                        }
                    }
                }
                result
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
            installedNames += "updateParams"
        }
    }

    private fun installCustomRowHooks(loader: ClassLoader) {
        val rowClass = Reflect.findClassIfExists(CLS_CUSTOM_ROW, loader) ?: return
        customRowClass = rowClass
        platformBlurDrawableClass = Reflect.findClassIfExists(CLS_PLATFORM_BLUR_DRAWABLE, loader)

        rowClass.declaredMethods.filter { it.name == "onAttachedToWindow" && it.parameterCount == 0 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:rowAttach:$index", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val row = chain.thisObject as? View
                    if (row != null) runCatching { onRowAttached(row) }
                        .onFailure { diagnose("B2 OplusCustomRow attach hook error", it) }
                    result
                })
                installedNames += "rowAttach"
            }

        rowClass.declaredMethods.filter {
            it.name == "dispatchDraw" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Canvas::class.java
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:rowDraw:$index", method, XposedInterface.Hooker { chain ->
                val row = chain.thisObject as? View
                if (row != null) runCatching { onRowDrawBefore(row, null) }
                    .onFailure { diagnose("B2 OplusCustomRow dispatchDraw hook error", it) }
                chain.proceed()
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
            installedNames += "rowDraw"
        }

        // Observed only: B3 owns the immersive end-colour writes on this seam.
        rowClass.declaredMethods.filter {
            it.name == "setImmersiveProgress" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Float::class.javaPrimitiveType
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:rowImmersive:$index", method, XposedInterface.Hooker { chain ->
                val row = chain.thisObject as? View
                val progress = (chain.getArg(0) as? Number)?.toFloat()
                if (row != null && progress != null) lastRowImmersiveProgress.put(row, progress)
                chain.proceed()
            })
            installedNames += "rowImmersive"
        }
    }

    private fun installBackgroundExtHooks(loader: ClassLoader) {
        val extClass = Reflect.findClassIfExists(CLS_BG_EXT, loader) ?: return
        val rowClass = customRowClass

        extClass.declaredMethods.filter {
            it.name == "draw" && it.parameterCount == 2 &&
                it.parameterTypes[0] == Canvas::class.java && it.parameterTypes[1] == Drawable::class.java
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:bgDraw:$index", method, XposedInterface.Hooker { chain ->
                val ext = chain.thisObject
                if (ext != null) runCatching {
                    val bgView = noArg(ext, "getBgView") as? View
                        ?: field(ext, "bgView") as? View
                    val parent = bgView?.parent as? View
                    if (parent != null && (rowClass?.isInstance(parent) == true || parent.javaClass.name == CLS_CUSTOM_ROW)) {
                        onRowDrawBefore(parent, ext)
                    }
                }.onFailure { diagnose("B2 background draw hook error", it) }
                chain.proceed()
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
            installedNames += "bgDraw"
        }

        extClass.declaredMethods.filter { it.name == "notifyBlurParamChanged" && it.parameterCount == 1 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:bgBlurMode:$index", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val ext = chain.thisObject
                    if (ext != null) runCatching {
                        val bgView = noArg(ext, "getBgView") as? View ?: field(ext, "bgView") as? View
                        val parent = bgView?.parent as? View
                        if (parent != null && parent.javaClass.name == CLS_CUSTOM_ROW) {
                            lastLockState.remove(parent)
                            lastDriftCheckMs.remove(parent)
                        }
                    }.onFailure { diagnose("B2 notifyBlurParamChanged hook error", it) }
                    result
                })
                installedNames += "bgBlurMode"
            }
    }

    // ---------------------------------------------------------- mix seams

    private fun onGetMixConfig(loader: ClassLoader, chain: XposedInterface.Chain, result: Any?): Any? {
        if (result == null) return result
        val cardType = chain.getArg(0)
        if (!isCustomCardType(cardType)) return result
        val manager = chain.thisObject ?: return result
        rememberManager(manager)
        if (!isCustomOnLockscreen(manager, chain.getArg(1))) return result
        if (stockCustomMix == null) stockCustomMix = result
        if (!active()) return result
        if (!modified()) return result
        val aod = resolveLiveAodProgress(null)
        val mix = buildMix(loader, result, aod) ?: return result
        logOnce("b2:mix", "B2 lock screen mix rebuilt (opacity=${FluidCloudAppearanceRules.clampOpacity(lockscreenOpacity())}%)")
        return mix
    }

    private fun onCustomCardPlatformMixConfig(loader: ClassLoader, chain: XposedInterface.Chain, result: Any?): Any? {
        val manager = chain.thisObject ?: return result
        rememberManager(manager)
        if (!isCustomOnLockscreen(manager, null)) return result
        if (result != null && stockCustomMix == null) stockCustomMix = result
        if (result == null || !active() || !modified()) return result
        val aod = resolveLiveAodProgress(null)
        return buildMix(loader, result, aod) ?: result
    }

    private fun onUpdatePlatformBlurParams(loader: ClassLoader, manager: Any, proxy: Any, view: View) {
        rememberManager(manager)
        val parent = view.parent as? View ?: return
        if (!isCustomRow(parent)) return
        if (!isCustomOnLockscreen(manager, null)) {
            restoreRow(parent)
            return
        }
        if (!active()) return
        val aod = resolveLiveAodProgress(null)
        if (hasDrifted(parent, aod)) {
            lastLockState.remove(parent)
            syncRow(loader, parent, aod, force = true)
        }
    }

    private fun onRowAttached(row: View) {
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        lastLockState.remove(row)
        lastDriftCheckMs.remove(row)
        onRowDrawBefore(row, null)
    }

    /** C17 `onCustomRowDispatchDrawBefore` / `onCustomRowBgDrawBefore` reduction. */
    private fun onRowDrawBefore(row: View, ext: Any?) {
        if (inSync.get() == true) return
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        val onLock = isCustomOnLockscreen(manager, null)
        val aod = if (onLock) resolveLiveAodProgress(ext) else 0f
        val key = FluidCloudAppearanceRules.lockStateKey(lockscreenOpacity(), aod) or
            (if (onLock) 1 shl 30 else 0)
        val immersive = if (onLock) readRowImmersiveProgress(row) else 0f
        val inFade = immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH

        val last = lastLockState[row]
        if (last != null && last == key && onLock && active() && !inFade) {
            val now = SystemClock.uptimeMillis()
            val previous = lastDriftCheckMs[row]
            if (previous != null && now - previous < DRIFT_CHECK_INTERVAL_MS) return
            lastDriftCheckMs.put(row, now)
            if (!hasDrifted(row, aod)) return
        }
        lastLockState.put(row, key)

        if (!onLock) {
            restoreRow(row)
            return
        }
        // A feature disable must hand the native recipe back: the hooks stay installed, so the
        // gate has to restore here instead of relying on the hook being removed.
        if (!active()) {
            restoreRow(row)
            return
        }
        if (inFade || immersive >= IMMERSIVE_HIGH) return
        syncRow(row.javaClass.classLoader ?: return, row, aod, force = false)
    }

    // ------------------------------------------------------------- engine

    /** C17 `syncCustomRowLockMix` (`:3882-3900` + smali `:22327-22821`). */
    private fun syncRow(loader: ClassLoader, row: View, aodProgress: Float, force: Boolean) {
        val bg = field(row, "mBackgroundNormal") ?: return
        val ext = noArg(bg, "getExt") ?: return
        val proxy = noArg(ext, "getViewBlurProxy") ?: return
        val config = noArg(proxy, "getBlurConfig") ?: return
        val immersive = readRowImmersiveProgress(row)
        if (immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH) return
        val easedAod = mixBuilder.easedAodProgress(aodProgress)

        val currentMix = noArg(config, "getPlatformMixConfig")
        if (origMixByConfig[config] == null) {
            val currentIsBuilt = currentMix != null && mixBuilder.isBuilt(currentMix)
            val aodActive = aodProgress > 0.001f
            val alreadyApplied = lockMixApplied[config] == true
            val captured = when {
                currentMix != null && !currentIsBuilt && !aodActive && !alreadyApplied -> currentMix
                stockCustomMix != null -> stockCustomMix
                currentMix != null && !currentIsBuilt -> currentMix
                else -> null
            }
            if (captured != null) origMixByConfig.put(config, captured)
        }
        val original = origMixByConfig[config]

        if (inSync.get() == true) return
        inSync.set(true)
        try {
            if (active() && modified() && immersive < IMMERSIVE_HIGH) {
                val mix = buildMix(loader, original ?: currentMix, aodProgress) ?: return
                lockMixApplied.put(config, true)
                applyMix(proxy, config, mix, easedAod, force)
                syncMultiPlatform(proxy, mix)
                logOnce("b2:sync", "B2 lock screen row mix synchronised")
                return
            }
            val wasApplied = lockMixApplied.remove(config) != null
            val currentIsBuilt = currentMix != null && mixBuilder.isBuilt(currentMix)
            if (!wasApplied && !currentIsBuilt) {
                syncMultiPlatform(proxy, null)
                return
            }
            if (original != null) applyMix(proxy, config, original, 0f, force)
            else noArg(proxy, "applyBlurConfig")
            syncMultiPlatform(proxy, original)
            logOnce("b2:restore", "B2 lock screen row mix restored to the native recipe")
        } finally {
            inSync.remove()
        }
    }

    /** C17 `restoreShadeCustomRowIfNeeded` (`:3903-3943`) without the blur / AOD-light parts. */
    private fun restoreRow(row: View) {
        val bg = field(row, "mBackgroundNormal") ?: return
        val ext = noArg(bg, "getExt") ?: return
        val proxy = noArg(ext, "getViewBlurProxy") ?: return
        val config = noArg(proxy, "getBlurConfig") ?: return
        val currentMix = noArg(config, "getPlatformMixConfig")
        val wasApplied = lockMixApplied.remove(config) != null
        val currentIsBuilt = currentMix != null && mixBuilder.isBuilt(currentMix)
        if (!wasApplied && !currentIsBuilt) return
        val original = origMixByConfig[config]
        if (inSync.get() == true) return
        inSync.set(true)
        try {
            if (original != null) applyMix(proxy, config, original, 0f, force = false)
            else noArg(proxy, "applyBlurConfig")
            syncMultiPlatform(proxy, original)
            lastLockState.remove(row)
        } finally {
            inSync.remove()
        }
    }

    /** C17 `hasCustomMixDrifted` (`:2568-2616`) without the blur-radius half. */
    private fun hasDrifted(row: View, aodProgress: Float): Boolean {
        if (!active() || !modified()) return false
        val immersive = readRowImmersiveProgress(row)
        if (immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH) return false
        if (immersive >= IMMERSIVE_HIGH) return false
        val bg = field(row, "mBackgroundNormal") ?: return false
        val ext = noArg(bg, "getExt") ?: return false
        val proxy = noArg(ext, "getViewBlurProxy") ?: return false
        val config = noArg(proxy, "getBlurConfig") ?: return false
        val currentMix = noArg(config, "getPlatformMixConfig") ?: return false

        val opacity = FluidCloudAppearanceRules.opacityScale(lockscreenOpacity())
        val expected = mixBuilder.computeFgColors(opacity, aodProgress, true, true, false, 0)
        if (!matchesExpected(currentMix, expected[0], expected[1])) return true

        val platformDrawable = resolvePlatformBlurDrawable(proxy)
        val blurDrawable = platformDrawable?.let { noArg(it, "getBlurDrawable") }
        if (blurDrawable != null && noArg(blurDrawable, "getEnableShader") != true) return true
        val live = platformDrawable?.let { noArg(it, "getCurrentBlurMixConfig") }
        if (platformDrawable != null && live == null) return true
        if (live != null && !matchesExpected(live, expected[0], expected[1])) return true
        return false
    }

    /** C17 `applyBlurMixAndLight` (smali `:3411-3589`) without stroke / shadow handling. */
    private fun applyMix(proxy: Any, config: Any, mix: Any?, aodProgress: Float, force: Boolean) {
        if (mix != null && noArg(config, "getPlatformMixConfig") !== mix) {
            runCatching { Reflect.callMethod(config, "setPlatformMixConfig", mix) }
        }
        val blurAmount = floatField(proxy, "blurAmount", 1.0f)
        val bits = java.lang.Float.floatToRawIntBits(blurAmount)
        val scaleChanged = lastBlurScaleBits[proxy] != bits
        val platformDrawable = resolvePlatformBlurDrawable(proxy)
        if (platformDrawable != null) {
            runCatching { Reflect.callMethod(platformDrawable, "setAodState", false) }
            runCatching { Reflect.callMethod(platformDrawable, "setAodDirty", false) }
            val current = noArg(platformDrawable, "getCurrentBlurMixConfig")
            if (force && aodProgress > 0.001f && aodProgress < 0.999f && !scaleChanged && current != null) {
                val blurDrawable = noArg(platformDrawable, "getBlurDrawable")
                if (blurDrawable != null && applyBlurColorFast(platformDrawable, blurDrawable, mix)) return
            }
        }
        lastBlurScaleBits.put(proxy, bits)
        noArg(proxy, "applyBlurConfig")
    }

    /** C17 `applyBlurColorFast` (smali `:3110-3203`) fast path only. */
    private fun applyBlurColorFast(platformDrawable: Any, blurDrawable: Any, mix: Any?): Boolean {
        if (mix == null) return true
        if (noArg(blurDrawable, "getEnableShader") != true) return false
        val current = noArg(platformDrawable, "getCurrentBlurMixConfig") ?: return false
        if (current.javaClass != mix.javaClass) return false
        val changed = runCatching {
            Reflect.callMethod(platformDrawable, "changeBlurColor", mix, true)
        }.getOrNull()
        if (changed != true) return false
        runCatching { Reflect.callMethod(platformDrawable, "setCurrentBlurMixConfig", mix) }
        (blurDrawable as? Drawable)?.invalidateSelf()
        (platformDrawable as? Drawable)?.invalidateSelf()
        return true
    }

    /** C17 `syncCustomRowMultiPlatformHelper` (`:3847-3880`) without blur / highlight parts. */
    private fun syncMultiPlatform(proxy: Any, mix: Any?) {
        val helper = noArg(proxy, "getMultiPlatformBlurHelper") ?: return
        val configMap = field(helper, "configMap") as? Map<*, *> ?: return
        if (configMap.isEmpty()) return
        var changed = false
        for (entry in configMap.values) {
            if (entry == null) continue
            if (mix != null && noArg(entry, "getPlatformMixConfig") !== mix) {
                runCatching { Reflect.callMethod(entry, "setPlatformMixConfig", mix) }
                    .onSuccess { changed = true }
            }
        }
        if (changed) noArg(helper, "applyBlurConfig")
    }

    /** C17 `resolvePlatformBlurDrawable` (smali `:20807-20918`). */
    private fun resolvePlatformBlurDrawable(proxy: Any?): Any? {
        if (proxy == null) return null
        val cls = platformBlurDrawableClass ?: return null
        runCatching {
            val cached = noArg(proxy, "getCachePlatformStaticBlurDrawable")
            if (cached != null && cls.isInstance(cached)) return cached
        }
        runCatching {
            val viaArg = Reflect.callMethod(proxy, "getBlurDrawable", null)
            if (viaArg != null && cls.isInstance(viaArg)) return viaArg
        }
        val view = noArg(proxy, "getView") as? View ?: return null
        val background = view.background ?: return null
        if (cls.isInstance(background)) return background
        return runCatching { Reflect.callMethod(proxy, "getBlurDrawable", background) }
            .getOrNull()
            ?.takeIf { cls.isInstance(it) }
    }

    /** C17 `isMixMatchingExpected` (`:2541-2565`). */
    private fun matchesExpected(mix: Any, expectedTop: Int, expectedBottom: Int): Boolean {
        val foreground = noArg(mix, "getForegroundShaderParam")
            ?: return mixBuilder.isBuilt(mix)
        val top = noArg(foreground, "getTopLayerColor") as? Int ?: return false
        val bottom = noArg(foreground, "getBottomLayerColor") as? Int ?: return false
        val topMode = intField(foreground, "topMode") ?: return false
        val bottomMode = intField(foreground, "bottomMode") ?: return false
        if (!FluidCloudAppearanceRules.matchesExpectedForeground(
                topMode, bottomMode, top, bottom, expectedTop, expectedBottom,
            )
        ) {
            return false
        }
        val background = noArg(mix, "getBackgroundShaderParam") ?: return true
        val backgroundTop = noArg(background, "getTopLayerColor") as? Int
        val backgroundBottom = noArg(background, "getBottomLayerColor") as? Int
        if (backgroundTop != null && !FluidCloudAppearanceRules.isTransparentBackgroundLayer(backgroundTop)) return false
        if (backgroundBottom != null && !FluidCloudAppearanceRules.isTransparentBackgroundLayer(backgroundBottom)) return false
        return true
    }

    // -------------------------------------------------------------- gates

    /** C17 `isCustomOnLockscreen` (`:4250-4308`). */
    private fun isCustomOnLockscreen(manager: Any?, blurMode: Any?): Boolean {
        if (blurMode != null && isShadeBlurMode(blurMode)) return false
        var target = manager
        if (target == null) target = managerRef?.get() ?: return false
        val controller = field(target, "statusBarStateController")
        if (controller != null) {
            val state = intField(controller, "mState")
                ?: (noArg(controller, "getState") as? Int)
                ?: FluidCloudAppearanceRules.STATE_UNKNOWN
            if (!FluidCloudAppearanceRules.isLockscreenState(state)) return false
        }
        val global = noArg(target, "globalBlurMode")
        if (global != null && isShadeBlurMode(global)) return false
        return true
    }

    /** C17 `isShadeBlurMode` (`:4340-4358`). */
    private fun isShadeBlurMode(mode: Any?): Boolean {
        if (mode == null) return false
        if (FluidCloudAppearanceRules.isShadeBlurModeName(mode.toString())) return true
        return noArg(mode, "getShade") == true
    }

    /** C17 `resolveLiveAodProgress` (`:840-876`) reduced to the repository read. */
    private fun resolveLiveAodProgress(ext: Any?): Float {
        if (ext != null) {
            val repo = field(ext, "oplusPanoramicAodRepository")
            if (repo != null) aodRepoRef = WeakReference(repo)
        }
        val repo = aodRepoRef?.get() ?: return 0f
        val progress = noArg(repo, "getPanoramicAodProgress") as? Float ?: return 0f
        return FluidCloudAppearanceRules.clamp01(progress)
    }

    /** C17 `readRowImmersiveProgress` (smali `:19339-19406`) without the `mExpandableViewEx` half. */
    private fun readRowImmersiveProgress(row: View): Float = lastRowImmersiveProgress[row] ?: 0f

    private fun isCustomCardType(cardType: Any?): Boolean {
        if (cardType == null) return false
        val custom = cardTypeCustom
        if (custom != null) return cardType === custom
        return cardType.toString() == CARD_CUSTOM
    }

    private fun isCustomRow(view: View): Boolean {
        val cls = customRowClass
        if (cls != null && cls.isInstance(view)) return true
        return view.javaClass.name == CLS_CUSTOM_ROW
    }

    private fun active(): Boolean = enabled() && !materialEnabled()

    private fun modified(): Boolean =
        !FluidCloudAppearanceRules.isIdentityOpacity(lockscreenOpacity())

    private fun buildMix(loader: ClassLoader, originalMix: Any?, aodProgress: Float): Any? {
        val opacity = FluidCloudAppearanceRules.opacityScale(lockscreenOpacity())
        return runCatching { mixBuilder.buildMix(loader, originalMix, opacity, aodProgress, modified = true) }
            .onFailure { diagnose("B2 mix rebuild failed", it) }
            .getOrNull()
    }

    private fun rememberManager(manager: Any) {
        val current = managerRef?.get()
        if (current !== manager) managerRef = WeakReference(manager)
    }

    // ---------------------------------------------------------- reflection

    private fun field(target: Any?, name: String): Any? =
        target?.let { runCatching { Reflect.getObjectField(it, name) }.getOrNull() }

    private fun intField(target: Any?, name: String): Int? =
        target?.let { runCatching { Reflect.getIntField(it, name) }.getOrNull() }

    private fun floatField(target: Any?, name: String, fallback: Float): Float =
        target?.let { runCatching { Reflect.getObjectField(it, name) as? Float }.getOrNull() } ?: fallback

    private fun noArg(target: Any?, name: String): Any? =
        target?.let { runCatching { Reflect.callMethod(it, name) }.getOrNull() }

    private fun logOnce(key: String, message: String) {
        if (loggedKeys.add(key)) logged(key, message)
    }
}
