package com.mi.onextbox.lsp

import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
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
import java.util.concurrent.atomic.AtomicInteger

/**
 * B2/B3 — lock screen & immersive music Fluid Cloud opacity plus dark gradient mask removal
 * (`fc_opacity`, `fc_immersive_opacity`, `fc_match_card`, `fc_remove_shade_mask`).
 *
 * Clean-room rewrite (GPLv3) of the C17 lock screen & immersive mix pipeline. Reference provenance:
 *  - `ConfigStore.java` (`:49,60,69,834-841,1330-1343,1435-1445,1560-1572`)
 *  - `FluidCloudHook.java`
 *    - `resolveImmBucket` (`:212-217`), `hookMix` (`:1180-1264`)
 *    - `hookCustomRow` (`:1919-2027`) — `getContentBgColor` / `updateDrawableMetaColor` / `applyGradientColorsWithFade`
 *    - `hookCustomRowView` (`:2045-2255`) — `setEntry` / `onAttachedToWindow` / `setImmersiveProgress` / `dispatchDraw`
 *    - `hookCustomRowBgDraw` (`:2942-3084`) — `draw` / `setStackedNotificationMaskColor` / `notifyBlurParamChanged`
 *    - `hookMetaBall` (`:3149-3174`, `handleMetaBallSetGradientColors` 1.1.4 bytecode `0499f0-049ae0`)
 *    - `isCustomOnLockscreen` (`:4250-4308`), `isShadeBlurMode` (`:4340-4358`)
 *    - `resolveLiveAodProgress` (`:840-876`), `easeAodProgress` (`:801-810`)
 *    - `buildMixForOpacity` (`:4411-4464`), `ensureMixCtors` (`:4579-4599`)
 *    - `syncCustomRowLockMix` (`:3882-3900` + 1.1.4 smali `:22327-22821` / bytecode `04e520-04e7ce`)
 *    - `syncRowImmersiveEndColors` (`:2468-2518` + 1.1.4 bytecode `04f3d4-04f4b8`)
 *    - `syncCustomRowMask` (`:3971` + 1.1.4 bytecode `04e810-04ed00`), `zeroMetaColorSafely` (`:3494-3510`)
 *    - `resolveCustomRowMetaDrawable` (`:2408-2443`), `shouldStripCustomRowMask` (`:4311-4319`), `fromCardHandler` (`:4361-4367`)
 *    - `hasCustomMixDrifted` (`:2568-2616`), `isMixMatchingExpected` (`:2541-2565`), `argbNearEqual` (`:2529-2539`)
 *    - `applyBlurMixAndLight` (1.1.4 smali `:3411-3589`), `applyBlurColorFast` (smali `:3110-3300`)
 *    - `syncCustomRowMultiPlatformHelper` (`:3847-3880`), `restoreShadeCustomRowIfNeeded` (`:3903-3943`)
 *    - `resolvePlatformBlurDrawable` (smali `:20807-20918`), `resolveBlurDrawable` (`:3979-3993`)
 *    - `handleUpdatePlatformBlurParamsAfter` (`:1730-1775`)
 *    - `onCustomRowDispatchDrawBefore` (`:2263-2392`), `onCustomRowBgDrawBefore` (smali `:18108-18395`)
 *    - `readRowImmersiveProgress` (`:2446-2460`)
 *
 * PLJ110 ColorOS 17.0.2.300 (`SystemUI.apk`) verified symbols:
 *  - `NotificationBackgroundCustomRowHandler`: `INSTANCE`, `getContentBgColor`, `updateDrawableMetaColor`, `applyGradientColorsWithFade`
 *  - `MetaBallBlurDrawable`: `setGradientColors(Orientation, int[])`, `setMetaColor(int)`
 *  - `NotificationMenuRowProviderKt`: `tryGetMetaBallBlurDrawable(Drawable)`
 *  - `OplusCustomRow`: `setEntry`, `entry`, `gradientColors`, `contentColors`, `mBackgroundNormal`, `viewBlurManager`,
 *    `setImmersiveProgress(float)`, `immersiveEndTopLayerColor`, `immersiveEndBottomLayerColor`,
 *    `immersiveEndTopLayerSpecialColor`, `immersiveEndBottomLayerSpecialColor`
 *  - `ExpandableView.mExpandableViewEx` / `OplusExpandableViewEx.getImmersiveProgress()`
 *
 * Deliberate narrowings versus the reference (documented, not invented behaviour):
 *  - Stroke / shadow ("highlight") handling is B5 and blur radius scaling is B4; both are omitted.
 *  - `hookLockExtState` forced-exit reconcile is omitted until a stuck-immersive case is observed.
 *
 * Safety contract: every reflective step and hook body is wrapped in `runCatching`; any failure
 * logs once and falls back to the native rendering path.
 */
internal class FluidCloudLockMixEngine(
    private val enabled: () -> Boolean,
    private val lockscreenOpacity: () -> Int,
    private val immersiveOpacity: () -> Int = { FluidCloudAppearanceRules.DEF_OPACITY_IMMERSIVE },
    private val materialEnabled: () -> Boolean,
    private val removeLockscreenMask: () -> Boolean = { FluidCloudAppearanceRules.DEF_REMOVE_LOCKSCREEN_MASK },
    private val removeShadeMask: () -> Boolean = { FluidCloudAppearanceRules.DEF_REMOVE_SHADE_MASK },
    private val mixBuilder: FluidCloudMixBuilder,
    private val logged: (String, String) -> Unit,
    private val diagnose: (String, Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "ONextBox-FluidTuning"
        const val CARD_CUSTOM = "CUSTOM"

        const val CLS_CUSTOM_ROW = "com.oplus.systemui.statusbar.notification.customcard.OplusCustomRow"
        const val CLS_CUSTOM_ROW_HANDLER =
            "com.oplus.systemui.notification.row.NotificationBackgroundCustomRowHandler"
        const val CLS_META_BALL = "com.oplus.posteffect.drawable.MetaBallBlurDrawable"
        const val CLS_ROW_PROVIDER = "com.oplus.systemui.notification.row.NotificationMenuRowProviderKt"
        const val CLS_BG_EXT = "com.oplus.systemui.statusbar.notification.row.NotificationBackgroundViewExtImp"
        const val CLS_PLATFORM_BLUR_DRAWABLE =
            "com.oplusos.systemui.common.blurability.platformblur.PlatformBlurDrawable"

        const val IMMERSIVE_LOW = FluidCloudAppearanceRules.IMMERSIVE_LOW
        const val IMMERSIVE_HIGH = FluidCloudAppearanceRules.IMMERSIVE_HIGH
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
    private val lastLockState = FluidCloudWeakIdentityCache<Long>()
    private val lastDriftCheckMs = FluidCloudWeakIdentityCache<Long>()
    private val lastBlurScaleBits = FluidCloudWeakIdentityCache<Int>()
    private val lastRowImmersiveProgress = FluidCloudWeakIdentityCache<Float>()
    private val origRowImmersiveColors = FluidCloudWeakIdentityCache<IntArray>()

    private val metaDrawableToRow = FluidCloudWeakIdentityCache<View>()
    private val origMetaGradColors = FluidCloudWeakIdentityCache<IntArray>()
    private val lastCustomMaskVer = FluidCloudWeakIdentityCache<Int>()
    private val lastCustomMetaRef = FluidCloudWeakIdentityCache<Any>()
    private val maskStrippedRows = FluidCloudWeakIdentityCache<Boolean>()
    @Volatile private var anyMetaRowMapped = false

    /** Guards the reflective write paths against re-entering our own hooks. */
    private val inSync = ThreadLocal<Boolean>()
    private val inCustomMaskSync = ThreadLocal<Boolean>()
    private val inMaskRestore = ThreadLocal<Boolean>()
    private val inInternalMetaCall = ThreadLocal<Boolean>()
    private val customRowHandlerActiveCount = AtomicInteger(0)
    private val customRowHandlerDepth = ThreadLocal<Int>()

    private var customRowClass: Class<*>? = null
    private var platformBlurDrawableClass: Class<*>? = null
    private var customRowHandlerClass: Class<*>? = null
    private var rowProviderClass: Class<*>? = null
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
        runCatching { installCustomRowHandlerHooks(loader) }
            .onFailure { diagnose("B2 NotificationBackgroundCustomRowHandler hooks unavailable", it) }
        runCatching { installMetaBallHooks(loader) }
            .onFailure { diagnose("B2 MetaBallBlurDrawable hooks unavailable", it) }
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
        if (customRowHandlerClass == null) {
            customRowHandlerClass = Reflect.findClassIfExists(CLS_CUSTOM_ROW_HANDLER, loader)
        }
        if (rowProviderClass == null) {
            rowProviderClass = Reflect.findClassIfExists(CLS_ROW_PROVIDER, loader)
        }

        rowClass.declaredMethods.filter { it.name == "setEntry" && it.parameterCount == 1 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:rowEntry:$index", method, XposedInterface.Hooker { chain ->
                    val row = chain.thisObject as? View
                    if (row != null) runCatching {
                        lastLockState.remove(row)
                        lastDriftCheckMs.remove(row)
                        lastCustomMaskVer.remove(row)
                    }
                    val result = chain.proceed()
                    if (row != null) runCatching {
                        onRowSetEntryAfter(loader, row)
                    }.onFailure { diagnose("B2 OplusCustomRow setEntry hook error", it) }
                    result
                })
                installedNames += "rowEntry"
            }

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

        // B3 end-colour writes + B2/B3 fade gate + synchronizes lock mask across immersive enter/exit.
        rowClass.declaredMethods.filter {
            it.name == "setImmersiveProgress" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Float::class.javaPrimitiveType
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:rowImmersive:$index", method, XposedInterface.Hooker { chain ->
                val row = chain.thisObject as? View
                val progress = (chain.getArg(0) as? Number)?.toFloat()
                if (row != null && progress != null) {
                    lastRowImmersiveProgress.put(row, progress)
                    runCatching {
                        val manager = field(row, "viewBlurManager")
                        if (manager != null) rememberManager(manager)
                        val onLock = isCustomOnLockscreen(manager, null)
                        val aod = if (onLock && active()) resolveLiveAodProgress(null) else 0f
                        syncRowImmersiveEndColors(row, apply = onLock && active(), aodProgress = aod)
                    }.onFailure { diagnose("B3 OplusCustomRow setImmersiveProgress before error", it) }
                }
                val result = chain.proceed()
                if (row != null && progress != null) {
                    lastRowImmersiveProgress.put(row, progress)
                    lastDriftCheckMs.remove(row)
                    runCatching {
                        onRowImmersiveAfter(loader, row, progress)
                    }.onFailure { diagnose("B2/B3 OplusCustomRow setImmersiveProgress hook error", it) }
                }
                result
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
            installedNames += "rowImmersive"
        }
    }

    /** C17 `FluidCloudHook.hookCustomRow` (`:1942-2027`). */
    private fun installCustomRowHandlerHooks(loader: ClassLoader) {
        val handlerClass = Reflect.findClassIfExists(CLS_CUSTOM_ROW_HANDLER, loader) ?: return
        customRowHandlerClass = handlerClass

        handlerClass.declaredMethods.filter { it.name == "getContentBgColor" && it.parameterCount == 1 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:handlerBgColor:$index", method, XposedInterface.Hooker { chain ->
                    if (runCatching { shouldStripCustomRowMask(null) }.getOrDefault(false)) {
                        logOnce("b2:mask:bgColor", "Custom row content bg color stripped")
                        "#00000000"
                    } else {
                        chain.proceed()
                    }
                })
                installedNames += "handlerBgColor"
            }

        handlerClass.declaredMethods.filter { it.name == "updateDrawableMetaColor" && it.parameterCount == 3 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:handlerMeta:$index", method, XposedInterface.Hooker { chain ->
                    enterCustomRowHandler()
                    try {
                        val result = chain.proceed()
                        runCatching {
                            if (shouldStripCustomRowMask(null)) {
                                val meta = chain.getArg(2)
                                if (meta != null) {
                                    zeroMetaColorSafely(meta)
                                    logOnce("b2:mask:meta", "Custom row MetaBall tint stripped")
                                }
                            }
                        }.onFailure { diagnose("B2 updateDrawableMetaColor hook error", it) }
                        result
                    } finally {
                        exitCustomRowHandler()
                    }
                })
                installedNames += "handlerMeta"
            }

        handlerClass.declaredMethods.filter { it.name == "applyGradientColorsWithFade" && it.parameterCount == 3 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:handlerFade:$index", method, XposedInterface.Hooker { chain ->
                    enterCustomRowHandler()
                    try {
                        val result = chain.proceed()
                        runCatching {
                            if (shouldStripCustomRowMask(null)) {
                                val meta = chain.getArg(0)
                                if (meta != null) {
                                    zeroMetaColorSafely(meta)
                                }
                            }
                        }.onFailure { diagnose("B2 applyGradientColorsWithFade hook error", it) }
                        result
                    } finally {
                        exitCustomRowHandler()
                    }
                })
                installedNames += "handlerFade"
            }
    }

    /** C17 `FluidCloudHook.hookMetaBall` (`:3149-3174` + 1.1.4 bytecode `0499f0-049ae0`). */
    private fun installMetaBallHooks(loader: ClassLoader) {
        val metaClass = Reflect.findClassIfExists(CLS_META_BALL, loader) ?: return
        metaClass.declaredMethods.filter { it.name == "setGradientColors" && it.parameterCount == 2 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:metaGrad:$index", method, XposedInterface.Hooker { chain ->
                    val meta = chain.thisObject
                    if (meta == null || inInternalMetaCall.get() == true || !fromCardHandler(meta)) {
                        return@Hooker chain.proceed()
                    }
                    val colors = chain.getArg(1) as? IntArray
                    if (colors != null && origMetaGradColors[meta] == null) {
                        origMetaGradColors.put(meta, colors.clone())
                    }
                    val manager = metaDrawableToRow[meta]?.let { field(it, "viewBlurManager") }
                    val strip = runCatching { shouldStripCustomRowMask(manager) }.getOrDefault(false)
                    if (!strip) return@Hooker chain.proceed()
                    logOnce("b2:mask:grad", "Custom row MetaBall gradient mask stripped")
                    chain.proceed(arrayOf(chain.getArg(0), intArrayOf(0)))
                })
                runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
                installedNames += "metaGrad"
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

        extClass.declaredMethods.filter {
            it.name == "setStackedNotificationMaskColor" && it.parameterCount == 1 &&
                it.parameterTypes[0] == Integer.TYPE
        }.forEachIndexed { index, method ->
            ModernHookRegistry.installFast("$TAG:b2:bgStackedMask:$index", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                val arg = chain.getArg(0) as? Int
                val ext = chain.thisObject
                if (ext != null && arg == 0) runCatching {
                    val bgView = noArg(ext, "getBgView") as? View ?: field(ext, "bgView") as? View
                    val parent = bgView?.parent as? View
                    if (parent != null && isCustomRow(parent)) {
                        val manager = field(parent, "viewBlurManager")
                        if (active() && (isCustomOnLockscreen(manager, null) || removeShadeMask())) {
                            lastLockState.remove(parent)
                            lastCustomMaskVer.remove(parent)
                        }
                    }
                }.onFailure { diagnose("B2 setStackedNotificationMaskColor hook error", it) }
                result
            })
            installedNames += "bgStackedMask"
        }

        extClass.declaredMethods.filter { it.name == "notifyBlurParamChanged" && it.parameterCount == 1 }
            .forEachIndexed { index, method ->
                ModernHookRegistry.installFast("$TAG:b2:bgBlurMode:$index", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val ext = chain.thisObject
                    if (ext != null) runCatching {
                        val bgView = noArg(ext, "getBgView") as? View ?: field(ext, "bgView") as? View
                        val parent = bgView?.parent as? View
                        if (parent != null && isCustomRow(parent)) {
                            lastLockState.remove(parent)
                            lastDriftCheckMs.remove(parent)
                            lastCustomMaskVer.remove(parent)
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
        if (!isCustomOnLockscreen(manager, null) || !active()) {
            restoreRow(parent)
            syncRowMask(loader, parent, manager, fromDraw = false, force = false)
            return
        }
        val aod = resolveLiveAodProgress(null)
        syncRowImmersiveEndColors(parent, apply = true, aodProgress = aod)
        if (hasDrifted(parent, aod)) {
            lastLockState.remove(parent)
            syncRow(loader, parent, aod, force = true)
        }
        val immersive = readRowImmersiveProgress(parent)
        if (immersive <= IMMERSIVE_LOW) {
            syncRowMask(loader, parent, manager, fromDraw = false, force = false)
        }
    }

    private fun onRowSetEntryAfter(loader: ClassLoader, row: View) {
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        val onLock = isCustomOnLockscreen(manager, null)
        if (!onLock || !active()) {
            restoreRow(row)
        } else {
            val aod = resolveLiveAodProgress(null)
            syncRowImmersiveEndColors(row, apply = true, aodProgress = aod)
            if (hasDrifted(row, aod)) {
                syncRow(loader, row, aod, force = true)
            }
        }
        val immersive = if (onLock) readRowImmersiveProgress(row) else 0f
        if (!onLock || immersive <= IMMERSIVE_LOW) {
            syncRowMask(loader, row, manager, fromDraw = false, force = false)
        } else if (immersive >= IMMERSIVE_HIGH) {
            lastCustomMaskVer.remove(row)
            if (shouldStripCustomRowMask(manager)) {
                zeroMetaColorSafely(resolveCustomRowMetaDrawable(loader, row, null, null))
            }
        }
    }

    private fun onRowImmersiveAfter(loader: ClassLoader, row: View, progress: Float) {
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        val onLock = isCustomOnLockscreen(manager, null)
        if (!onLock || !active()) {
            restoreRow(row)
            syncRowMask(loader, row, manager, fromDraw = false, force = false)
            return
        }
        val bg = field(row, "mBackgroundNormal")
        val ext = bg?.let { noArg(it, "getExt") }
        val aod = resolveLiveAodProgress(ext)
        syncRowImmersiveEndColors(row, apply = true, aodProgress = aod)
        lastLockState.put(
            row,
            FluidCloudAppearanceRules.lockStateKey(
                lockscreenOpacity(),
                aod,
                removeLockscreenMask(),
                removeShadeMask(),
                immersiveOpacity(),
                progress,
                onLockscreen = true,
            ),
        )
        if (progress <= IMMERSIVE_LOW || progress >= IMMERSIVE_HIGH) {
            if (hasDrifted(row, aod) || (!isRowModifiedFor(progress) && aod <= 0.001f)) {
                syncRow(loader, row, aod, force = true)
                (bg as? View)?.invalidate()
            }
        }
        if (progress <= IMMERSIVE_LOW) {
            syncRowMask(loader, row, manager, fromDraw = false, force = false)
        } else {
            lastCustomMaskVer.remove(row)
            if (progress >= IMMERSIVE_HIGH && shouldStripCustomRowMask(manager)) {
                zeroMetaColorSafely(resolveCustomRowMetaDrawable(loader, row, bg, ext?.let { noArg(it, "getViewBlurProxy") }))
            }
        }
    }

    private fun onRowAttached(row: View) {
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        lastLockState.remove(row)
        lastDriftCheckMs.remove(row)
        lastCustomMaskVer.remove(row)
        onRowDrawBefore(row, null)
    }

    /** C17 `onCustomRowDispatchDrawBefore` / `onCustomRowBgDrawBefore` reduction. */
    private fun onRowDrawBefore(row: View, ext: Any?) {
        if (inSync.get() == true) return
        val loader = row.javaClass.classLoader ?: return
        val manager = field(row, "viewBlurManager")
        if (manager != null) rememberManager(manager)
        val onLock = isCustomOnLockscreen(manager, null)
        val aod = if (onLock) resolveLiveAodProgress(ext) else 0f
        val removeLockMask = removeLockscreenMask()
        val removeShade = removeShadeMask()
        val immersive = if (onLock) readRowImmersiveProgress(row) else 0f
        val key = FluidCloudAppearanceRules.lockStateKey(
            lockscreenOpacity(),
            aod,
            removeLockMask,
            removeShade,
            immersiveOpacity(),
            immersive,
            onLock,
        )
        val inFade = immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH

        val last = lastLockState[row]
        if (last != null && last == key && active() && (!onLock || !inFade)) {
            val now = SystemClock.uptimeMillis()
            val previous = lastDriftCheckMs[row]
            if (previous != null && now - previous < DRIFT_CHECK_INTERVAL_MS) return
            lastDriftCheckMs.put(row, now)
            val mixDrifted = onLock && hasDrifted(row, aod)
            val maskKey = FluidCloudAppearanceRules.lockMaskKey(active(), onLock, removeLockMask, removeShade)
            val maskStale = (!onLock || immersive < IMMERSIVE_HIGH) &&
                (lastCustomMaskVer[row] != maskKey ||
                    resolveCustomRowMetaDrawable(loader, row, null, null) !== lastCustomMetaRef[row])
            if (!mixDrifted && !maskStale) return
        }
        lastLockState.put(row, key)

        if (!onLock || !active()) {
            restoreRow(row)
            syncRowMask(loader, row, manager, fromDraw = true, force = false)
            return
        }
        syncRowImmersiveEndColors(row, apply = true, aodProgress = aod)
        if (inFade) {
            lastCustomMaskVer.remove(row)
            return
        }
        syncRow(loader, row, aod, force = false)
        if (immersive >= IMMERSIVE_HIGH) {
            lastCustomMaskVer.remove(row)
            if (shouldStripCustomRowMask(manager)) {
                zeroMetaColorSafely(resolveCustomRowMetaDrawable(loader, row, null, null))
            }
            return
        }
        syncRowMask(loader, row, manager, fromDraw = true, force = false)
    }

    // ------------------------------------------------------------- engine

    /** C17 `syncCustomRowLockMix` (`:3882-3900` + smali `:22327-22821` + 1.1.4 `04e520-04e7ce`). */
    private fun syncRow(loader: ClassLoader, row: View, aodProgress: Float, force: Boolean) {
        val bg = field(row, "mBackgroundNormal") ?: return
        val ext = noArg(bg, "getExt") ?: return
        val proxy = noArg(ext, "getViewBlurProxy") ?: return
        val config = noArg(proxy, "getBlurConfig") ?: return
        val immersive = readRowImmersiveProgress(row)
        if (immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH) return
        val easedAod = mixBuilder.easedAodProgress(aodProgress)
        val isImmersive = immersive >= IMMERSIVE_HIGH
        val effectiveOpacity = FluidCloudAppearanceRules.effectiveLockOpacity(
            lockscreenOpacity(),
            immersiveOpacity(),
            immersive,
        )
        val effectiveModified = isRowModifiedFor(immersive)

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
            if (active() && (effectiveModified || aodProgress > 0.001f)) {
                val mix = buildMix(
                    loader,
                    original ?: currentMix,
                    aodProgress,
                    opacityPercent = effectiveOpacity,
                    isModified = effectiveModified,
                ) ?: return
                lockMixApplied.put(config, true)
                applyMix(proxy, config, mix, easedAod, force)
                syncMultiPlatform(proxy, mix)
                if (isImmersive) {
                    logOnce("b3:sync", "B3 immersive row mix synchronised (opacity=$effectiveOpacity%)")
                } else {
                    logOnce("b2:sync", "B2 lock screen row mix synchronised")
                }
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
        syncRowImmersiveEndColors(row, apply = false, aodProgress = 0f)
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

    /** C17 `hasCustomMixDrifted` (`:2568-2616` + 1.1.4) without the blur-radius half. */
    private fun hasDrifted(row: View, aodProgress: Float): Boolean {
        if (!active()) return false
        val immersive = readRowImmersiveProgress(row)
        if (immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH) return false
        val effectiveModified = isRowModifiedFor(immersive)
        if (!effectiveModified && aodProgress <= 0.001f) return false
        val bg = field(row, "mBackgroundNormal") ?: return false
        val ext = noArg(bg, "getExt") ?: return false
        val proxy = noArg(ext, "getViewBlurProxy") ?: return false
        val config = noArg(proxy, "getBlurConfig") ?: return false
        val currentMix = noArg(config, "getPlatformMixConfig") ?: return false

        val effectiveOpacity = FluidCloudAppearanceRules.effectiveLockOpacity(
            lockscreenOpacity(),
            immersiveOpacity(),
            immersive,
        )
        val opacity = FluidCloudAppearanceRules.opacityScale(effectiveOpacity)
        val expected = mixBuilder.computeFgColors(opacity, aodProgress, effectiveModified, true, false, 0)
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

    /** C17 `isCustomOnLockscreen` (`:4250-4308`) exposed for the B5 rim gate. */
    internal fun isLockscreenSurface(blurMode: Any?): Boolean = isCustomOnLockscreen(null, blurMode)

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

    /** C17 `readRowImmersiveProgress` (`:2446-2460`). */
    private fun readRowImmersiveProgress(row: View): Float {
        val ex = field(row, "mExpandableViewEx")
        val live = ex?.let { noArg(it, "getImmersiveProgress") as? Float }
        if (live != null) return live
        return lastRowImmersiveProgress[row] ?: 0f
    }

    /** C17 `syncRowImmersiveEndColors` (`:2468-2518` + 1.1.4 bytecode `04f3d4-04f4b8`). */
    private fun syncRowImmersiveEndColors(row: View, apply: Boolean, aodProgress: Float) {
        val top = intField(row, "immersiveEndTopLayerColor") ?: 0
        val bottom = intField(row, "immersiveEndBottomLayerColor") ?: 0
        val topSpecial = intField(row, "immersiveEndTopLayerSpecialColor") ?: 0
        val bottomSpecial = intField(row, "immersiveEndBottomLayerSpecialColor") ?: 0
        var orig = origRowImmersiveColors[row]
        if (orig == null) {
            if (top == 0 && bottom == 0 && topSpecial == 0 && bottomSpecial == 0) return
            orig = intArrayOf(top, bottom, topSpecial, bottomSpecial)
            origRowImmersiveColors.put(row, orig)
        }
        val anyMod = modified() || immersiveModified()
        val targetTop: Int
        val targetBottom: Int
        val targetTopSpecial: Int
        val targetBottomSpecial: Int
        if (apply && active() && (anyMod || aodProgress > 0.001f)) {
            val colors = mixBuilder.computeFgColors(
                FluidCloudAppearanceRules.opacityScale(immersiveOpacity()),
                FluidCloudAppearanceRules.clamp01(aodProgress),
                anyMod,
                custom = true,
                fcColorEnabled = false,
                fcColor = 0,
            )
            targetTop = colors[0]
            targetBottom = colors[1]
            targetTopSpecial = colors[0]
            targetBottomSpecial = colors[1]
            logOnce("b3:endColors", "B3 immersive end colours synchronised (opacity=${FluidCloudAppearanceRules.clampOpacity(immersiveOpacity())}%)")
        } else {
            targetTop = orig[0]
            targetBottom = orig[1]
            targetTopSpecial = orig[2]
            targetBottomSpecial = orig[3]
        }
        if (top != targetTop) setIntField(row, "immersiveEndTopLayerColor", targetTop)
        if (bottom != targetBottom) setIntField(row, "immersiveEndBottomLayerColor", targetBottom)
        if (topSpecial != targetTopSpecial) setIntField(row, "immersiveEndTopLayerSpecialColor", targetTopSpecial)
        if (bottomSpecial != targetBottomSpecial) setIntField(row, "immersiveEndBottomLayerSpecialColor", targetBottomSpecial)
    }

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
        !FluidCloudAppearanceRules.isLockscreenStockAppearance(lockscreenOpacity(), removeLockscreenMask())

    private fun immersiveModified(): Boolean =
        FluidCloudAppearanceRules.isImmersiveOpacityModified(immersiveOpacity())

    private fun isRowModifiedFor(immersiveProgress: Float): Boolean =
        FluidCloudAppearanceRules.isLockRowModified(
            lockscreenOpacity(),
            immersiveOpacity(),
            removeLockscreenMask(),
            immersiveProgress,
        )

    private fun shouldStripCustomRowMask(manager: Any?): Boolean {
        if (inMaskRestore.get() == true) return false
        return FluidCloudAppearanceRules.shouldStripCustomRowMask(
            active = active(),
            onLockscreen = isCustomOnLockscreen(manager, null),
            removeLockscreenMask = removeLockscreenMask(),
            removeShadeMask = removeShadeMask(),
        )
    }

    private fun buildMix(
        loader: ClassLoader,
        originalMix: Any?,
        aodProgress: Float,
        opacityPercent: Int = lockscreenOpacity(),
        isModified: Boolean = modified(),
    ): Any? {
        val opacity = FluidCloudAppearanceRules.opacityScale(opacityPercent)
        return runCatching {
            mixBuilder.buildMix(
                loader,
                originalMix,
                opacity,
                aodProgress,
                modified = isModified,
                stripLockscreenMask = removeLockscreenMask(),
            )
        }.onFailure { diagnose("B2/B3 mix rebuild failed", it) }.getOrNull()
    }

    // ------------------------------------------------------------- mask sync

    /** C17 `FluidCloudHook.syncCustomRowMask` (`:3971` + 1.1.4 bytecode `04e810-04ed00`). */
    private fun syncRowMask(
        loader: ClassLoader,
        row: View,
        manager: Any?,
        fromDraw: Boolean,
        force: Boolean,
    ) {
        val bg = field(row, "mBackgroundNormal") ?: return
        val ext = noArg(bg, "getExt") ?: return
        val proxy = noArg(ext, "getViewBlurProxy") ?: return
        val meta = resolveCustomRowMetaDrawable(loader, row, bg, proxy) ?: return

        val onLock = isCustomOnLockscreen(manager, null)
        val immersive = if (onLock) readRowImmersiveProgress(row) else 0f
        if (onLock && immersive > IMMERSIVE_LOW && immersive < IMMERSIVE_HIGH) return
        if (onLock && immersive >= IMMERSIVE_HIGH) {
            lastCustomMaskVer.remove(row)
            if (shouldStripCustomRowMask(manager)) zeroMetaColorSafely(meta)
            return
        }

        val maskKey = FluidCloudAppearanceRules.lockMaskKey(active(), onLock, removeLockscreenMask(), removeShadeMask())
        if (!force && lastCustomMaskVer[row] == maskKey && lastCustomMetaRef[row] === meta) return
        lastCustomMaskVer.put(row, maskKey)
        lastCustomMetaRef.put(row, meta)

        inCustomMaskSync.set(true)
        try {
            val surface = if (onLock) "lock" else "shade"
            if (shouldStripCustomRowMask(manager)) {
                zeroMetaColorSafely(meta)
                setMetaGradientColors(meta, intArrayOf(0))
                maskStrippedRows.put(row, true)
                logOnce("b2:mask:strip:$surface", "Custom row dark mask stripped ($surface)")
            } else {
                val hadStripped = maskStrippedRows.remove(row) != null
                val origGrad = origMetaGradColors[meta]
                if (hadStripped || origGrad != null) {
                    restoreNativeRowMask(loader, row, meta, origGrad)
                    logOnce("b2:mask:restore:$surface", "Custom row mask restored to native ($surface)")
                }
            }
        } finally {
            inCustomMaskSync.remove()
        }

        if (!fromDraw) {
            (bg as? View)?.invalidate()
            row.invalidate()
        }
    }

    private fun restoreNativeRowMask(loader: ClassLoader, row: View, meta: Any, origGrad: IntArray?) {
        var appliedColors: Any? = null
        inMaskRestore.set(true)
        try {
            val handlerCls = customRowHandlerClass ?: Reflect.findClassIfExists(CLS_CUSTOM_ROW_HANDLER, loader)
                ?.also { customRowHandlerClass = it }
            val instance = handlerCls?.let { runCatching { it.getField("INSTANCE").get(null) }.getOrNull() }
            val entry = field(row, "entry")
            if (instance != null && entry != null) {
                runCatching { Reflect.callMethod(instance, "updateDrawableMetaColor", row.context, entry, meta) }
                val colorsObj = field(row, "gradientColors") ?: field(row, "contentColors")
                appliedColors = colorsObj
                if (colorsObj != null) {
                    runCatching { Reflect.callMethod(instance, "applyGradientColorsWithFade", meta, colorsObj, 0f) }
                }
            }
        } finally {
            inMaskRestore.remove()
        }
        if (appliedColors == null && origGrad != null) {
            setMetaGradientColors(meta, origGrad)
        }
    }

    /** C17 `FluidCloudHook.resolveCustomRowMetaDrawable` (`:2408-2443`). */
    private fun resolveCustomRowMetaDrawable(
        loader: ClassLoader,
        row: View,
        bgArg: Any?,
        proxyArg: Any?,
    ): Any? {
        val bg = bgArg ?: field(row, "mBackgroundNormal") ?: return null
        val proxy = proxyArg ?: noArg(bg, "getExt")?.let { noArg(it, "getViewBlurProxy") } ?: return null
        val background = (bg as? View)?.background
        var drawable = runCatching { Reflect.callMethod(proxy, "getBlurDrawable", null) as? Drawable }.getOrNull()
        if (drawable == null && background != null) {
            drawable = runCatching { Reflect.callMethod(proxy, "getBlurDrawable", background) as? Drawable }.getOrNull()
        }
        if (drawable == null) {
            drawable = resolvePlatformBlurDrawable(proxy) as? Drawable
        }
        if (drawable == null) return null
        val providerCls = rowProviderClass ?: Reflect.findClassIfExists(CLS_ROW_PROVIDER, loader)
            ?.also { rowProviderClass = it } ?: return null
        val meta = runCatching {
            Reflect.callStaticMethod(providerCls, "tryGetMetaBallBlurDrawable", drawable)
        }.getOrNull() ?: return null
        metaDrawableToRow.put(meta, row)
        anyMetaRowMapped = true
        return meta
    }

    /** C17 `FluidCloudHook.zeroMetaColorSafely` (`:3494-3510`). */
    private fun zeroMetaColorSafely(meta: Any?) {
        if (meta == null) return
        inInternalMetaCall.set(true)
        try {
            runCatching { Reflect.callMethod(meta, "setMetaColor", 0) }
        } finally {
            inInternalMetaCall.remove()
        }
    }

    private fun setMetaGradientColors(meta: Any, colors: IntArray) {
        inInternalMetaCall.set(true)
        try {
            runCatching {
                Reflect.callMethod(meta, "setGradientColors", GradientDrawable.Orientation.TOP_BOTTOM, colors)
            }
        } finally {
            inInternalMetaCall.remove()
        }
    }

    private fun enterCustomRowHandler() {
        customRowHandlerActiveCount.incrementAndGet()
        customRowHandlerDepth.set((customRowHandlerDepth.get() ?: 0) + 1)
    }

    private fun exitCustomRowHandler() {
        val next = customRowHandlerActiveCount.decrementAndGet()
        if (next < 0) customRowHandlerActiveCount.compareAndSet(next, 0)
        val depth = customRowHandlerDepth.get() ?: 0
        if (depth <= 1) customRowHandlerDepth.remove()
        else customRowHandlerDepth.set(depth - 1)
    }

    /** C17 `FluidCloudHook.fromCardHandler` (`:4361-4367`). */
    private fun fromCardHandler(meta: Any?): Boolean {
        val depth = customRowHandlerDepth.get() ?: 0
        if ((customRowHandlerActiveCount.get() > 0 && depth > 0) ||
            inCustomMaskSync.get() == true ||
            inMaskRestore.get() == true
        ) {
            return true
        }
        return anyMetaRowMapped && meta != null && metaDrawableToRow[meta] != null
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

    private fun setIntField(target: Any?, name: String, value: Int) {
        if (target != null) runCatching { Reflect.setIntField(target, name, value) }
    }

    private fun floatField(target: Any?, name: String, fallback: Float): Float =
        target?.let { runCatching { Reflect.getObjectField(it, name) as? Float }.getOrNull() } ?: fallback

    private fun noArg(target: Any?, name: String): Any? =
        target?.let { runCatching { Reflect.callMethod(it, name) }.getOrNull() }

    private fun logOnce(key: String, message: String) {
        if (loggedKeys.add(key)) logged(key, message)
    }
}
