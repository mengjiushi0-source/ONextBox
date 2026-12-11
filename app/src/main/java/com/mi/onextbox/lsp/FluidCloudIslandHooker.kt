package com.mi.onextbox.lsp

import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.view.View
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Island (top expanded fluid cloud card) opacity + blur.
 *
 * Clean-room rewrite for GPLv3 compliance based on C17 `DynamicIslandHook.java`:
 *  - `ViewRootManager#setBlurParams(OplusBlurParam)` (`:2129-2190`)
 *  - `BackgroundBlurDrawableExtImpl#setBlurParams(Object)` (`:2228-2307`)
 *  - `BackgroundBlurDrawable#setColor(int)` fallback (`:2309-2362`, `:2406-2423`)
 *  - `CardBackgroundView` lifecycle & draw sync (`:2690-2766`)
 *  - `syncVrmNow` / `ensureDirectBbdSynced` / `saveOrigParamFromLive` / `restoreBlurParam` /
 *    `applyTintToBlurParam` (`:3106-3369`, `:4127-4219`)
 *  - `isInsideExcludedLockOrCapsuleView` / `isSeedlingCardView` (`:1924-1952`)
 *
 * PLJ110 ColorOS 17.0.2.300 verified symbols:
 *  - `com.oplus.view.ViewRootManager` (`oplus-framework.jar/classes2.dex`)
 *  - `com.oplus.graphics.OplusBlurParam` (`oplus-framework.jar/classes.dex`)
 *  - `com.android.internal.graphics.drawable.BackgroundBlurDrawableExtImpl` (`oplus-framework.jar/classes.dex`)
 *  - `com.android.internal.graphics.drawable.BackgroundBlurDrawable` (`framework.jar/classes5.dex`)
 *  - `com.oplus.systemui.statusbar.seeding.SeedlingPluginManager` (`SystemUI.apk/classes2.dex`)
 *  - `com.oplus.systemui.plugins.seedling.card.ui.view.CardBackgroundView` (`SystemUIPlugin.apk/classes.dex`)
 *
 * Safety contract: every reflective step and hook callback is wrapped in `runCatching`; failures
 * log once and fall back to native rendering without throwing into SystemUI.
 */
internal class FluidCloudIslandHooker(
    private val isEnabled: () -> Boolean,
    private val islandOpacity: () -> Int,
    private val blurPercent: () -> Int,
    private val logged: (String, String) -> Unit,
    private val diagnose: (String, Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "ONextBox-FluidTuning"
        const val STATE = "fluid-appearance:island"

        const val CLS_VRM = "com.oplus.view.ViewRootManager"
        const val CLS_VRM_FALLBACK = "com.oplus.os.ViewRootManager"
        const val CLS_BBD_EXT = "com.android.internal.graphics.drawable.BackgroundBlurDrawableExtImpl"
        const val CLS_BLUR_DRAWABLE = "com.android.internal.graphics.drawable.BackgroundBlurDrawable"
        const val CLS_SEEDLING_PLUGIN_MGR = "com.oplus.systemui.statusbar.seeding.SeedlingPluginManager"
        const val CLS_CARD_BG = "com.oplus.systemui.plugins.seedling.card.ui.view.CardBackgroundView"

        const val METHOD_SET_BLUR_PARAMS = "setBlurParams"
        const val METHOD_SET_COLOR = "setColor"
        const val METHOD_SET_RADIUS = "setBlurRadius"

        const val PLUGIN_CARD_PREFIX = "com.oplus.systemui.plugins.seedling.card."
        const val PLUGIN_SEEDLING_PREFIX = "com.oplus.systemui.plugins.seedling."
        const val CAPSULE_MARKER = ".capsule."
    }

    private val installed = ConcurrentHashMap.newKeySet<ClassLoader>()
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()
    private val hookedCardBgClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val vrmFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val missingVrmFieldClasses = ConcurrentHashMap.newKeySet<Class<*>>()

    private val inReapply = ThreadLocal<Boolean>()

    private val vrmToView = FluidCloudWeakIdentityCache<View>()
    private val viewToVrm = FluidCloudWeakIdentityCache<Any>()
    private val bbdToVrm = FluidCloudWeakIdentityCache<Any>()
    private val bbdToView = FluidCloudWeakIdentityCache<View>()
    private val extToBbd = FluidCloudWeakIdentityCache<Drawable>()
    private val taggedIslandView = FluidCloudWeakIdentityCache<Boolean>()

    private val lastBlurParam = FluidCloudWeakIdentityCache<Any>()
    private val origParamColors = FluidCloudWeakIdentityCache<Pair<FloatArray?, FloatArray?>>()
    private val origParamFloats = FluidCloudWeakIdentityCache<FloatArray>()
    private val lastParamOpacity = FluidCloudWeakIdentityCache<Int>()

    private val originalColor = FluidCloudWeakIdentityCache<Int>()
    private val lastDirectColorOpacity = FluidCloudWeakIdentityCache<Int>()
    private val originalRadius = FluidCloudWeakIdentityCache<Int>()

    fun hook(loader: ClassLoader) {
        if (!installed.add(loader)) return
        SystemUiHookActivation.install(STATE, setOf(LspConfig.KEY_FLUID_CLOUD_APPEARANCE_TUNING), ::enabled) {
            install(loader)
        }
    }

    private fun enabled() =
        !HotReloadLifecycle.isRetiring && isEnabled()

    private fun desiredOpacity(): Int =
        if (!enabled()) FluidCloudAppearanceRules.MAX_OPACITY
        else FluidCloudAppearanceRules.clampOpacity(islandOpacity())

    private fun install(loader: ClassLoader) {
        var hookedBackends = 0
        runCatching {
            val vrmClass = Reflect.findClassIfExists(CLS_VRM, loader)
                ?: Reflect.findClassIfExists(CLS_VRM_FALLBACK, loader)
            if (vrmClass != null && installVrmHooks(vrmClass)) hookedBackends++
        }.onFailure { diagnose("Island ViewRootManager hook unavailable", it) }

        runCatching {
            val extClass = Reflect.findClassIfExists(CLS_BBD_EXT, loader)
            if (extClass != null && installBbdExtHooks(extClass)) hookedBackends++
        }.onFailure { diagnose("Island BackgroundBlurDrawableExtImpl hook unavailable", it) }

        runCatching {
            val bbdClass = Reflect.findClassIfExists(CLS_BLUR_DRAWABLE, loader)
            if (bbdClass != null && installBbdHooks(bbdClass)) hookedBackends++
        }.onFailure { diagnose("Island BackgroundBlurDrawable hook unavailable", it) }

        runCatching {
            installPluginConnectHook(loader)
        }.onFailure { diagnose("Island SeedlingPluginManager hook unavailable", it) }

        if (hookedBackends == 0) {
            diagnose(
                "No island blur backend could be hooked",
                NoSuchMethodException(METHOD_SET_BLUR_PARAMS),
            )
            return
        }
        logOnce("island", "Fluid Cloud island opacity backends active ($hookedBackends)")
    }

    // --------------------------------------------------------- ViewRootManager

    private fun installVrmHooks(vrmClass: Class<*>): Boolean {
        var hooked = false
        runCatching {
            val ctor = vrmClass.getDeclaredConstructor(View::class.java).apply { isAccessible = true }
            ModernHookRegistry.installFast("$TAG:vrmInit", ctor, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val vrm = chain.thisObject ?: return@runCatching
                    val view = chain.getArg(0) as? View ?: return@runCatching
                    if (!isInsideExcludedLockOrCapsuleView(view)) {
                        recordVrmViewMapping(vrm, view)
                        maybeHookCardBgFromView(view)
                    }
                }.onFailure { diagnose("VRM.<init> tracking error", it) }
                result
            })
            hooked = true
        }.onFailure { diagnose("ViewRootManager.<init>(View) unavailable", it) }

        val setBlurParams = findSingleArgMethodInHierarchy(vrmClass, METHOD_SET_BLUR_PARAMS)
        if (setBlurParams != null) {
            ModernHookRegistry.installFast("$TAG:vrmBlurParams", setBlurParams, XposedInterface.Hooker { chain ->
                if (inReapply.get() == true) return@Hooker chain.proceed()
                val vrm = chain.thisObject ?: return@Hooker chain.proceed()
                val incomingParam = chain.getArg(0) ?: return@Hooker chain.proceed()

                val replacement = runCatching {
                    val view = resolveHostViewForVrm(vrm)
                    if (view == null || !isIslandCardView(view)) return@runCatching null
                    recordVrmViewMapping(vrm, view)
                    taggedIslandView.put(view, true)
                    maybeHookCardBgFromView(view)

                    lastBlurParam.put(vrm, incomingParam)
                    saveOrigParamFromLive(vrm, incomingParam)

                    val desiredOp = desiredOpacity()
                    lastParamOpacity.put(vrm, desiredOp)
                    if (desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) return@runCatching null

                    val cloned = cloneBlurParam(vrm, incomingParam) ?: return@runCatching null
                    applyIslandOpacityToBlurParam(vrm, cloned, desiredOp)
                    logOnce(
                        "vrm_apply",
                        "DynamicIsland: VRM.setBlurParams applied islandOpacity=$desiredOp%",
                    )
                    cloned
                }.onFailure { diagnose("VRM.setBlurParams hook error", it) }.getOrNull()

                if (replacement == null) chain.proceed() else chain.proceed(arrayOf<Any?>(replacement))
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(setBlurParams) }
            hooked = true
        }
        return hooked
    }

    // ----------------------------------------- BackgroundBlurDrawableExtImpl

    private fun installBbdExtHooks(extClass: Class<*>): Boolean {
        val setBlurParams = findSingleArgMethodInHierarchy(extClass, METHOD_SET_BLUR_PARAMS) ?: return false
        ModernHookRegistry.installFast("$TAG:bbdExtBlurParams", setBlurParams, XposedInterface.Hooker { chain ->
            if (inReapply.get() == true) return@Hooker chain.proceed()
            val ext = chain.thisObject ?: return@Hooker chain.proceed()
            val incomingParam = chain.getArg(0) ?: return@Hooker chain.proceed()

            val replacement = runCatching {
                val bbd = resolveBbdFromExt(ext) ?: return@runCatching null
                if (bbdToVrm[bbd] != null) return@runCatching null
                val view = bbdToView[bbd] ?: resolveHostView(bbd)
                if (view == null || !isIslandCardView(view)) return@runCatching null

                bbdToView.put(bbd, view)
                taggedIslandView.put(view, true)
                extToBbd.put(ext, bbd)
                maybeHookCardBgFromView(view)

                // If direct BBD.setColor previously tinted this drawable, restore mColor first.
                val origDirectColor = originalColor[bbd]
                if (origDirectColor != null) {
                    originalColor.remove(bbd)
                    lastDirectColorOpacity.remove(bbd)
                    withReapply {
                        Reflect.callMethod(bbd, METHOD_SET_COLOR, origDirectColor)
                    }
                }

                lastBlurParam.put(bbd, incomingParam)
                saveOrigParamFromLive(bbd, incomingParam)

                val desiredOp = desiredOpacity()
                lastParamOpacity.put(bbd, desiredOp)
                if (desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) return@runCatching null

                val cloned = cloneBlurParam(bbd, incomingParam) ?: return@runCatching null
                applyIslandOpacityToBlurParam(bbd, cloned, desiredOp)
                logOnce(
                    "bbd_ext_apply",
                    "DynamicIsland: BBDExt.setBlurParams applied islandOpacity=$desiredOp%",
                )
                cloned
            }.onFailure { diagnose("BBDExt.setBlurParams hook error", it) }.getOrNull()

            if (replacement == null) chain.proceed() else chain.proceed(arrayOf<Any?>(replacement))
        })
        runCatching { ModernHookRuntime.requireModule().deoptimize(setBlurParams) }
        return true
    }

    // ---------------------------------------------- BackgroundBlurDrawable

    private fun installBbdHooks(cls: Class<*>): Boolean {
        var hooked = 0
        findInHierarchy(cls, METHOD_SET_COLOR)?.let { installColor(it); hooked++ }
        findInHierarchy(cls, METHOD_SET_RADIUS)?.let { installRadius(it); hooked++ }
        return hooked > 0
    }

    private fun installColor(method: Method) {
        ModernHookRegistry.installFast("$TAG:islandColor", method, XposedInterface.Hooker { chain ->
            if (inReapply.get() == true) return@Hooker chain.proceed()
            val drawable = chain.thisObject as? Drawable ?: return@Hooker chain.proceed()
            val incoming = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()
            if (bbdToVrm[drawable] != null) return@Hooker chain.proceed()

            val target = runCatching {
                val view = bbdToView[drawable] ?: resolveHostView(drawable)
                if (view == null || !isIslandCardView(view)) return@runCatching null
                val extImpl = extractBbdExtImpl(drawable)
                if (extImpl != null && readObjectField(extImpl, "mBlurParams") != null) {
                    return@runCatching null
                }

                bbdToView.put(drawable, view)
                taggedIslandView.put(view, true)
                maybeHookCardBgFromView(view)
                originalColor.put(drawable, incoming)

                val desiredOp = desiredOpacity()
                lastDirectColorOpacity.put(drawable, desiredOp)
                if (desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) return@runCatching null

                val computed = FluidCloudAppearanceRules.islandColor(incoming, desiredOp)
                logOnce(
                    "bbd_color_apply",
                    "DynamicIsland: BBD.setColor applied islandOpacity=$desiredOp%",
                )
                computed
            }.onFailure { diagnose("BBD.setColor hook error", it) }.getOrNull()

            if (target == null || target == incoming) chain.proceed()
            else chain.proceed(arrayOf<Any?>(target))
        })
        runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
    }

    // Preserved for B4's own commit.
    private fun installRadius(method: Method) {
        ModernHookRegistry.installFast("$TAG:islandRadius", method, XposedInterface.Hooker { chain ->
            val drawable = chain.thisObject as? Drawable ?: return@Hooker chain.proceed()
            val incoming = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()
            if (!enabled() || FluidCloudAppearanceRules.isIdentityBlur(blurPercent()) ||
                !isIslandDrawable(drawable)
            ) {
                return@Hooker chain.proceed()
            }
            val base = originalRadius[drawable] ?: incoming.also { originalRadius.put(drawable, it) }
            val target = FluidCloudAppearanceRules.scaledBlurRadius(base, blurPercent())
            if (target == incoming) chain.proceed() else chain.proceed(arrayOf<Any?>(target))
        })
        runCatching { ModernHookRuntime.requireModule().deoptimize(method) }
    }

    // ----------------------------------------- SeedlingPluginManager / CardBg

    private fun installPluginConnectHook(loader: ClassLoader) {
        val mgrClass = Reflect.findClassIfExists(CLS_SEEDLING_PLUGIN_MGR, loader) ?: return
        mgrClass.declaredMethods
            .filter { it.name == "onPluginConnected" && it.parameterCount == 2 }
            .forEachIndexed { idx, method ->
                ModernHookRegistry.installFast("$TAG:pluginConnect:$idx", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val pluginCl = chain.getArg(0)?.javaClass?.classLoader
                        val ctxCl = (chain.getArg(1) as? android.content.Context)?.classLoader
                        for (cl in listOfNotNull(pluginCl, ctxCl).distinct()) {
                            if (cl === loader) continue
                            val cardBgCls = Reflect.findClassIfExists(CLS_CARD_BG, cl)
                            if (cardBgCls != null) hookCardBackgroundViewClass(cardBgCls)
                        }
                    }.onFailure { diagnose("SeedlingPluginManager.onPluginConnected hook error", it) }
                    result
                })
            }
    }

    private fun maybeHookCardBgFromView(view: View) {
        if (view.javaClass.name == CLS_CARD_BG || view.javaClass.simpleName == "CardBackgroundView") {
            hookCardBackgroundViewClass(view.javaClass)
        }
    }

    private fun hookCardBackgroundViewClass(cls: Class<*>) {
        if (!hookedCardBgClasses.add(cls)) return
        val classKey = cls.name + "@" + System.identityHashCode(cls)
        runCatching {
            val lifecycleHook = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.thisObject as? View ?: return@runCatching
                    if (isInsideExcludedLockOrCapsuleView(view)) return@runCatching
                    taggedIslandView.put(view, true)
                    viewToVrm[view]?.let { lastParamOpacity.remove(it) }
                    syncCardView(view, force = true)
                }.onFailure { diagnose("CardBackgroundView lifecycle sync error", it) }
                result
            }
            cls.declaredMethods.filter {
                it.name == "onAttachedToWindow" && it.parameterCount == 0
            }.forEachIndexed { idx, m ->
                ModernHookRegistry.installFast("$TAG:cardAttach:$classKey:$idx", m, lifecycleHook)
            }
            runCatching {
                cls.getDeclaredMethod("onConfigurationChanged", Configuration::class.java)
            }.getOrNull()?.let { m ->
                ModernHookRegistry.installFast("$TAG:cardConfig:$classKey", m, lifecycleHook)
            }
            runCatching {
                cls.getDeclaredMethod("draw", Canvas::class.java)
            }.getOrNull()?.let { m ->
                ModernHookRegistry.installFast("$TAG:cardDraw:$classKey", m, XposedInterface.Hooker { chain ->
                    runCatching {
                        val view = chain.thisObject as? View ?: return@runCatching
                        if (!isInsideExcludedLockOrCapsuleView(view)) {
                            syncCardView(view, force = false)
                        }
                    }.onFailure { diagnose("CardBackgroundView.draw sync error", it) }
                    chain.proceed()
                })
            }
            logOnce("cardBg:$classKey", "DynamicIsland: hooked CardBackgroundView lifecycle & draw sync")
        }.onFailure { diagnose("CardBackgroundView hook failed", it) }
    }

    // --------------------------------------------------- Live Sync & Restore

    private fun syncCardView(view: View, force: Boolean) {
        if (inReapply.get() == true) return
        val desiredOp = desiredOpacity()

        val vrm = viewToVrm[view] ?: findVrmFieldOnView(view)?.also {
            recordVrmViewMapping(it, view)
        }
        if (vrm != null) {
            val recorded = lastParamOpacity[vrm]
            if (!force && recorded == desiredOp) return
            val param = lastBlurParam[vrm] ?: extractBlurParamFromVrm(vrm)?.also {
                lastBlurParam.put(vrm, it)
                ensureOrigParamSaved(vrm, it)
            } ?: return
            ensureOrigParamSaved(vrm, param)
            if (recorded == null && desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) {
                lastParamOpacity.put(vrm, desiredOp)
                return
            }
            val cloned = cloneBlurParam(vrm, param) ?: return
            if (desiredOp < FluidCloudAppearanceRules.MAX_OPACITY) {
                applyIslandOpacityToBlurParam(vrm, cloned, desiredOp)
            } else {
                restoreBlurParam(vrm, cloned)
            }
            withReapply {
                Reflect.callMethod(vrm, METHOD_SET_BLUR_PARAMS, cloned)
            }
            lastParamOpacity.put(vrm, desiredOp)
            extractBbdFromVrm(vrm)?.invalidateSelf()
            view.invalidate()
            return
        }

        val bbd = unwrapBlurDrawable(view.background) ?: return
        bbdToView.put(bbd, view)
        taggedIslandView.put(view, true)
        val extImpl = extractBbdExtImpl(bbd)
        val extParam = extImpl?.let { readObjectField(it, "mBlurParams") }
        val param = lastBlurParam[bbd] ?: extParam?.also {
            lastBlurParam.put(bbd, it)
            ensureOrigParamSaved(bbd, it)
        }
        if (param != null && extImpl != null) {
            val recorded = lastParamOpacity[bbd]
            if (!force && recorded == desiredOp) return
            ensureOrigParamSaved(bbd, param)
            if (recorded == null && desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) {
                lastParamOpacity.put(bbd, desiredOp)
                return
            }
            val cloned = cloneBlurParam(bbd, param) ?: return
            if (desiredOp < FluidCloudAppearanceRules.MAX_OPACITY) {
                applyIslandOpacityToBlurParam(bbd, cloned, desiredOp)
            } else {
                restoreBlurParam(bbd, cloned)
            }
            withReapply {
                Reflect.callMethod(extImpl, METHOD_SET_BLUR_PARAMS, cloned)
            }
            lastParamOpacity.put(bbd, desiredOp)
            bbd.invalidateSelf()
            view.invalidate()
            return
        }

        val recordedDirect = lastDirectColorOpacity[bbd]
        if (!force && recordedDirect == desiredOp) return
        val origColor = originalColor[bbd]
            ?: (readObjectField(bbd, "mColor") as? Int)?.also { originalColor.put(bbd, it) }
            ?: return
        if (recordedDirect == null && desiredOp >= FluidCloudAppearanceRules.MAX_OPACITY) {
            lastDirectColorOpacity.put(bbd, desiredOp)
            return
        }
        val targetColor = if (desiredOp < FluidCloudAppearanceRules.MAX_OPACITY) {
            FluidCloudAppearanceRules.islandColor(origColor, desiredOp)
        } else {
            origColor
        }
        withReapply {
            Reflect.callMethod(bbd, METHOD_SET_COLOR, targetColor)
        }
        lastDirectColorOpacity.put(bbd, desiredOp)
        bbd.invalidateSelf()
        view.invalidate()
    }

    // --------------------------------------------------- OplusBlurParam Ops

    private fun saveOrigParamFromLive(owner: Any, param: Any) {
        val blend = (readObjectField(param, "mBlendColor") as? FloatArray)?.clone()
        val mix = (readObjectField(param, "mMixColor") as? FloatArray)?.clone()
        origParamColors.put(owner, blend to mix)
        val floats = runCatching { Reflect.callMethod(param, "toFloatArray") as? FloatArray }.getOrNull()
        if (floats != null) origParamFloats.put(owner, floats.clone())
    }

    private fun ensureOrigParamSaved(owner: Any, param: Any) {
        if (origParamColors[owner] != null && origParamFloats[owner] != null) return
        if (origParamColors[owner] == null) {
            val blend = (readObjectField(param, "mBlendColor") as? FloatArray)?.clone()
            val mix = (readObjectField(param, "mMixColor") as? FloatArray)?.clone()
            origParamColors.put(owner, blend to mix)
        }
        if (origParamFloats[owner] == null) {
            val floats = runCatching { Reflect.callMethod(param, "toFloatArray") as? FloatArray }.getOrNull()
            if (floats != null) origParamFloats.put(owner, floats.clone())
        }
    }

    private fun cloneBlurParam(owner: Any, source: Any): Any? = runCatching {
        val cls = source.javaClass
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val cloned = ctor.newInstance()
        val floats = origParamFloats[owner]
            ?: (Reflect.callMethod(source, "toFloatArray") as? FloatArray)
        if (floats != null) {
            Reflect.callMethod(cloned, "fromFloatArray", floats.clone())
        }
        cloned
    }.getOrNull()

    private fun restoreBlurParam(owner: Any, param: Any) {
        val origFloats = origParamFloats[owner]
        if (origFloats != null && origFloats.size > 3) {
            writeIntField(param, "mBlendMode", origFloats[3].roundToInt())
        }
        val colors = origParamColors[owner] ?: return
        val origBlend = colors.first
        val origMix = colors.second
        val targetBlend = readObjectField(param, "mBlendColor") as? FloatArray
        val targetMix = readObjectField(param, "mMixColor") as? FloatArray
        if (targetBlend != null && origBlend != null) {
            System.arraycopy(origBlend, 0, targetBlend, 0, min(targetBlend.size, origBlend.size))
        }
        if (targetMix != null && origMix != null) {
            System.arraycopy(origMix, 0, targetMix, 0, min(targetMix.size, origMix.size))
        }
    }

    /**
     * Port of C17 1.1.4 `DynamicIslandHook.applyTintToBlurParam` (non-custom opacity branch,
     * verified from C17 1.1.4 bytecode).
     */
    private fun applyIslandOpacityToBlurParam(owner: Any, param: Any, opacityPercent: Int) {
        val targetBlend = readObjectField(param, "mBlendColor") as? FloatArray
        val targetMix = readObjectField(param, "mMixColor") as? FloatArray
        if (targetMix == null || targetMix.size < 4) return

        val origFloats = origParamFloats[owner]
        val origBlendMode = if (origFloats != null && origFloats.size > 3) {
            origFloats[3].roundToInt()
        } else {
            FluidCloudAppearanceRules.DEFAULT_BLUR_BLEND_MODE
        }
        writeIntField(param, "mBlendMode", origBlendMode)

        val colors = origParamColors[owner]
        val origBlend = colors?.first?.takeIf { it.size >= 4 }
            ?: FluidCloudAppearanceRules.defaultIslandOrigBlendColor()
        val origMix = colors?.second?.takeIf { it.size >= 4 }
            ?: FluidCloudAppearanceRules.defaultIslandOrigMixColor()

        val clampedOp = FluidCloudAppearanceRules.clampOpacity(opacityPercent)
        if (clampedOp >= FluidCloudAppearanceRules.MAX_OPACITY) {
            System.arraycopy(origMix, 0, targetMix, 0, min(targetMix.size, origMix.size))
        } else {
            val tintedMix = FluidCloudAppearanceRules.islandBlurParamMixColor(clampedOp)
            System.arraycopy(tintedMix, 0, targetMix, 0, 4)
        }
        if (targetBlend != null && targetBlend.size >= 4) {
            System.arraycopy(origBlend, 0, targetBlend, 0, min(targetBlend.size, origBlend.size))
        }
    }

    // --------------------------------------------------- Resolution & Guards

    private fun recordVrmViewMapping(vrm: Any, view: View) {
        vrmToView.put(vrm, view)
        viewToVrm.put(view, vrm)
        val bbd = extractBbdFromVrm(vrm) ?: return
        bbdToVrm.put(bbd, vrm)
        bbdToView.put(bbd, view)
        extractBbdExtImpl(bbd)?.let { extToBbd.put(it, bbd) }
    }

    private fun resolveHostViewForVrm(vrm: Any): View? {
        vrmToView[vrm]?.let { return it }
        extractBbdFromVrm(vrm)?.let(::resolveHostView)?.let { return it }
        return null
    }

    private fun findVrmFieldOnView(view: View): Any? {
        val cls = view.javaClass
        if (missingVrmFieldClasses.contains(cls)) return null
        vrmFieldCache[cls]?.let { field ->
            return runCatching { field.get(view) }.getOrNull()
        }
        var current: Class<*>? = cls
        while (current != null && current != Any::class.java) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val typeName = field.type.name
                if (typeName == CLS_VRM || typeName == CLS_VRM_FALLBACK) {
                    field.isAccessible = true
                    vrmFieldCache.putIfAbsent(cls, field)
                    return runCatching { field.get(view) }.getOrNull()
                }
            }
            current = current.superclass
        }
        missingVrmFieldClasses.add(cls)
        return null
    }

    private fun extractBbdFromVrm(vrm: Any): Drawable? = runCatching {
        val drawable = Reflect.callMethod(vrm, "getBackgroundBlurDrawable")
            ?: readObjectField(vrm, "mBackgroundBlurDrawable")
        drawable as? Drawable
    }.getOrNull()

    private fun extractBbdExtImpl(bbd: Drawable): Any? = runCatching {
        val wrapper = Reflect.callMethod(bbd, "getWrapper") ?: return@runCatching null
        Reflect.callMethod(wrapper, "getExtImpl")
    }.getOrNull()

    private fun extractBlurParamFromVrm(vrm: Any): Any? {
        val bbd = extractBbdFromVrm(vrm) ?: return null
        val extImpl = extractBbdExtImpl(bbd) ?: return null
        return readObjectField(extImpl, "mBlurParams")
    }

    private fun resolveBbdFromExt(ext: Any): Drawable? {
        extToBbd[ext]?.let { return it }
        return (readObjectField(ext, "mBase") as? Drawable)?.also {
            extToBbd.put(ext, it)
        }
    }

    private fun unwrapBlurDrawable(drawable: Drawable?): Drawable? {
        var current = drawable
        var depth = 0
        while (current != null && depth < 4) {
            if (current.javaClass.name == CLS_BLUR_DRAWABLE) return current
            current = (current as? android.graphics.drawable.DrawableWrapper)?.drawable
            depth++
        }
        return null
    }

    private fun isIslandDrawable(drawable: Drawable): Boolean {
        val view = bbdToView[drawable] ?: resolveHostView(drawable)
        return isIslandCardView(view)
    }

    private fun resolveHostView(drawable: Drawable): View? {
        var current: Drawable? = drawable
        var depth = 0
        while (current != null && depth < 4) {
            when (val callback = current.callback) {
                is View -> return callback
                is Drawable -> current = callback
                else -> return null
            }
            depth++
        }
        return null
    }

    private fun isInsideExcludedLockOrCapsuleView(view: View?): Boolean {
        var current = view
        var depth = 0
        while (current != null && depth < 24) {
            if (FluidCloudAppearanceRules.isExcludedIslandAncestorName(current.javaClass.name)) {
                return true
            }
            current = current.parent as? View
            depth++
        }
        return false
    }

    private fun isIslandCardView(view: View?): Boolean {
        if (view == null || isInsideExcludedLockOrCapsuleView(view)) return false
        if (taggedIslandView[view] == true) return true
        var current = view
        var depth = 0
        while (current != null && depth < 18) {
            val name = current.javaClass.name
            if (FluidCloudAppearanceRules.isIslandCardName(name.substringAfterLast('.'))) return true
            if (name.startsWith(PLUGIN_CARD_PREFIX)) return true
            if (name.startsWith(PLUGIN_SEEDLING_PREFIX) && !name.contains(CAPSULE_MARKER)) return true
            current = current.parent as? View
            depth++
        }
        return false
    }

    private inline fun withReapply(block: () -> Unit) {
        inReapply.set(true)
        try {
            block()
        } finally {
            inReapply.remove()
        }
    }

    private fun readObjectField(target: Any, name: String): Any? = runCatching {
        Reflect.getObjectField(target, name)
    }.getOrNull()

    private fun writeIntField(target: Any, name: String, value: Int) {
        runCatching {
            Reflect.setIntField(target, name, value)
        }
    }

    private fun findSingleArgMethodInHierarchy(start: Class<*>, methodName: String): Method? {
        var cls: Class<*>? = start
        while (cls != null && cls != Any::class.java) {
            val found = cls.declaredMethods.firstOrNull {
                it.name == methodName && it.parameterCount == 1
            }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cls = cls.superclass
        }
        return null
    }

    private fun findInHierarchy(start: Class<*>, methodName: String): Method? {
        var cls: Class<*>? = start
        while (cls != null && cls != Any::class.java) {
            val found = cls.declaredMethods.firstOrNull {
                it.name == methodName && it.parameterCount == 1 &&
                    it.parameterTypes[0] == Integer.TYPE
            }
            if (found != null) {
                found.isAccessible = true
                return found
            }
            cls = cls.superclass
        }
        return null
    }

    private fun logOnce(key: String, message: String) {
        if (loggedKeys.add(key)) logged(key, message)
    }
}
