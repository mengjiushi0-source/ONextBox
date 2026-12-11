package com.mi.onextbox.lsp

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.DrawableWrapper
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.ShapeDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.ArrayDeque
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Island (top expanded fluid cloud card) opacity, dark mask removal, content bg strip, and blur.
 *
 * Clean-room rewrite for GPLv3 compliance based on C17 1.1.4:
 *  - `ConfigStore.java:16,50,68,136-144,835-836,1248,1345-1353,1574-1577`
 *  - `DynamicIslandHook.java` (base):
 *    - Excluded ancestor guard: `:1924-1952`
 *    - Three blur backends (`ViewRootManager`, `BackgroundBlurDrawableExtImpl`, `BackgroundBlurDrawable`):
 *      `:2129-2362`, `:2406-2423`, `:3106-3369`, `:4127-4219`
 *    - Gradient overlay mask removal (`CardGradientOverlayView` & gradient drawable):
 *      `:155`, `:2630-2688`, `:2768-2796`, `:3785-4124`
 *  - `DynamicIslandHook.java` (1.1.4):
 *    - Top-card third-party dark content background stripping (`CardView` + `setDynamicConfiguration`):
 *      `:6157-6419`
 *
 * PLJ110 ColorOS 17.0.2.300 verified symbols:
 *  - `com.oplus.view.ViewRootManager` (`oplus-framework.jar/classes2.dex`)
 *  - `com.oplus.graphics.OplusBlurParam` (`oplus-framework.jar/classes.dex`)
 *  - `com.android.internal.graphics.drawable.BackgroundBlurDrawableExtImpl` (`oplus-framework.jar/classes.dex`)
 *  - `com.android.internal.graphics.drawable.BackgroundBlurDrawable` (`framework.jar/classes5.dex`)
 *  - `com.oplus.systemui.statusbar.seeding.SeedlingPluginManager` (`SystemUI.apk/classes2.dex`)
 *  - `com.oplus.systemui.plugins.seedling.card.ui.view.{CardBackgroundView,CardGradientOverlayView,CardView}`
 *  - `com.oplus.seedling.sdk.seedling.ISeedling` & `pantanal.app.SeedlingCard` (`setDynamicConfiguration`)
 *
 * Safety contract: every reflective step and hook callback is wrapped in `runCatching`; failures
 * log once and fall back to native rendering without throwing into SystemUI.
 */
internal class FluidCloudIslandHooker(
    private val isEnabled: () -> Boolean,
    private val islandOpacity: () -> Int,
    private val blurPercent: () -> Int,
    private val removeIslandMask: () -> Boolean = { FluidCloudAppearanceRules.DEF_REMOVE_ISLAND_MASK },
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

        const val CLS_CARD_VIEW = "com.oplus.systemui.plugins.seedling.card.ui.view.CardView"
        const val CLS_CARD_BG = "com.oplus.systemui.plugins.seedling.card.ui.view.CardBackgroundView"
        const val CLS_CARD_GRAD = "com.oplus.systemui.plugins.seedling.card.ui.view.CardGradientOverlayView"
        const val CLS_PAGE_BG_VIEW = "com.oplus.systemui.plugins.shared.template.component.view.PageBackgroundView"
        const val CLS_MEDIA_BG_VIEW = "com.oplus.systemui.plugins.shared.template.component.view.MediaBackGroundView"
        const val CLS_PANTANAL_SEEDLING_CARD = "pantanal.app.SeedlingCard"
        const val CLS_OPLUS_ISEEDLING = "com.oplus.seedling.sdk.seedling.ISeedling"

        const val METHOD_SET_BLUR_PARAMS = "setBlurParams"
        const val METHOD_SET_COLOR = "setColor"
        const val METHOD_SET_RADIUS = "setBlurRadius"

        const val PLUGIN_CARD_PREFIX = "com.oplus.systemui.plugins.seedling.card."
        const val PLUGIN_SEEDLING_PREFIX = "com.oplus.systemui.plugins.seedling."
        const val CAPSULE_MARKER = ".capsule."

        val TRANSPARENT_SHADER = LinearGradient(
            0f, 0f, 0f, 1f, 0, 0, Shader.TileMode.CLAMP,
        )
    }

    private class GradReflection(
        val shaderField: Field,
        val paintField: Field?,
        val colorFields: Array<Field>,
        val widthField: Field?,
        val heightField: Field?,
    )

    private val installed = ConcurrentHashMap.newKeySet<ClassLoader>()
    private val hookedPluginLoaders = ConcurrentHashMap.newKeySet<ClassLoader>()
    private val hookedCardBgClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val hookedCardGradClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val hookedCardViewClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val hookedGradDrawableClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()

    private val vrmFieldCache = ConcurrentHashMap<Class<*>, Field>()
    private val missingVrmFieldClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    private val gradRefCache = ConcurrentHashMap<Class<*>, GradReflection>()
    private val missingGradRefClasses = ConcurrentHashMap.newKeySet<Class<*>>()
    @Volatile private var cardViewGetContentViewMethod: Method? = null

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
    private val lastParamState = FluidCloudWeakIdentityCache<Int>()

    private val originalColor = FluidCloudWeakIdentityCache<Int>()
    private val lastDirectColorState = FluidCloudWeakIdentityCache<Int>()
    private val originalRadius = FluidCloudWeakIdentityCache<Int>()
    private val originalVrmRadius = FluidCloudWeakIdentityCache<Int>()
    private val lastVrmBlurPercent = FluidCloudWeakIdentityCache<Int>()

    // Layer A: gradient overlay mask caches (C17 DynamicIslandHook:3837-4068)
    private val origGradStops = FluidCloudWeakIdentityCache<IntArray>()
    private val lastGradHash = FluidCloudWeakIdentityCache<Int>()
    private val lastGradFastKey = FluidCloudWeakIdentityCache<Int>()

    // Layer B: top card content bg strip caches (C17 1.1.4 DynamicIslandHook:6288-6419)
    private val topCardSeedlingTarget = FluidCloudWeakIdentityCache<Any>()
    private val topCardDisableBgState = FluidCloudWeakIdentityCache<Int>()
    private val topCardOrigBg = FluidCloudWeakIdentityCache<Drawable>()
    private val topCardStripState = FluidCloudWeakIdentityCache<Int>()

    fun hook(loader: ClassLoader) {
        if (!installed.add(loader)) return
        SystemUiHookActivation.install(
            STATE,
            setOf(LspConfig.KEY_FLUID_CLOUD_APPEARANCE_TUNING),
            ::enabled,
        ) {
            install(loader)
        }
    }

    private fun enabled() =
        !HotReloadLifecycle.isRetiring && isEnabled()

    private fun isStockAppearance(): Boolean =
        !enabled() || FluidCloudAppearanceRules.isIslandStockAppearance(islandOpacity(), removeIslandMask())

    private fun desiredIslandState(): Int =
        if (!enabled()) -1
        else (FluidCloudAppearanceRules.clampOpacity(islandOpacity()) shl 1) or (if (removeIslandMask()) 1 else 0)

    private fun desiredStripFlag(): Int =
        if (FluidCloudAppearanceRules.shouldStripTopCardContentBg(enabled(), islandOpacity(), removeIslandMask())) 1 else 0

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
                        maybeHookPluginFromView(view)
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
                    maybeHookPluginFromView(view)

                    lastBlurParam.put(vrm, incomingParam)
                    saveOrigParamFromLive(vrm, incomingParam)

                    val state = desiredIslandState()
                    lastParamState.put(vrm, state)
                    if (isStockAppearance()) return@runCatching null

                    val cloned = cloneBlurParam(vrm, incomingParam) ?: return@runCatching null
                    val op = FluidCloudAppearanceRules.clampOpacity(islandOpacity())
                    applyIslandOpacityToBlurParam(vrm, cloned, op)
                    logOnce(
                        "vrm_apply",
                        "DynamicIsland: VRM.setBlurParams applied islandOpacity=$op% removeMask=${removeIslandMask()}",
                    )
                    cloned
                }.onFailure { diagnose("VRM.setBlurParams hook error", it) }.getOrNull()

                if (replacement == null) chain.proceed() else chain.proceed(arrayOf<Any?>(replacement))
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(setBlurParams) }
            hooked = true
        }

        // B4: VRM.setBlurRadius(int) (C17 DynamicIslandHook:2209-2212, 3153-3158)
        val setBlurRadius = findInHierarchy(vrmClass, METHOD_SET_RADIUS)
        if (setBlurRadius != null) {
            ModernHookRegistry.installFast("$TAG:vrmBlurRadius", setBlurRadius, XposedInterface.Hooker { chain ->
                if (inReapply.get() == true) return@Hooker chain.proceed()
                val vrm = chain.thisObject ?: return@Hooker chain.proceed()
                val incoming = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()
                val replacement = runCatching {
                    val view = vrmToView[vrm] ?: resolveHostViewForVrm(vrm)
                    if (view == null || !isIslandCardView(view)) return@runCatching null
                    recordVrmViewMapping(vrm, view)
                    taggedIslandView.put(view, true)
                    maybeHookPluginFromView(view)
                    originalVrmRadius.put(vrm, incoming)
                    val percent = blurPercent()
                    lastVrmBlurPercent.put(vrm, percent)
                    if (!enabled() || FluidCloudAppearanceRules.isIdentityBlur(percent)) return@runCatching null
                    val target = FluidCloudAppearanceRules.scaledBlurRadius(incoming, percent)
                    logOnce(
                        "vrm_blur_apply",
                        "DynamicIsland: VRM.setBlurRadius applied blur=$percent% ($incoming -> $target)",
                    )
                    target
                }.onFailure { diagnose("VRM.setBlurRadius hook error", it) }.getOrNull()
                if (replacement == null || replacement == incoming) chain.proceed()
                else chain.proceed(arrayOf<Any?>(replacement))
            })
            runCatching { ModernHookRuntime.requireModule().deoptimize(setBlurRadius) }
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
                maybeHookPluginFromView(view)

                val origDirectColor = originalColor[bbd]
                if (origDirectColor != null) {
                    originalColor.remove(bbd)
                    lastDirectColorState.remove(bbd)
                    withReapply {
                        Reflect.callMethod(bbd, METHOD_SET_COLOR, origDirectColor)
                    }
                }

                lastBlurParam.put(bbd, incomingParam)
                saveOrigParamFromLive(bbd, incomingParam)

                val state = desiredIslandState()
                lastParamState.put(bbd, state)
                if (isStockAppearance()) return@runCatching null

                val cloned = cloneBlurParam(bbd, incomingParam) ?: return@runCatching null
                val op = FluidCloudAppearanceRules.clampOpacity(islandOpacity())
                applyIslandOpacityToBlurParam(bbd, cloned, op)
                logOnce(
                    "bbd_ext_apply",
                    "DynamicIsland: BBDExt.setBlurParams applied islandOpacity=$op% removeMask=${removeIslandMask()}",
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
                maybeHookPluginFromView(view)
                originalColor.put(drawable, incoming)

                val state = desiredIslandState()
                lastDirectColorState.put(drawable, state)
                if (isStockAppearance()) return@runCatching null

                val op = FluidCloudAppearanceRules.clampOpacity(islandOpacity())
                val computed = FluidCloudAppearanceRules.islandColor(incoming, op)
                logOnce(
                    "bbd_color_apply",
                    "DynamicIsland: BBD.setColor applied islandOpacity=$op%",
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

    // --------------------------------- SeedlingPluginManager / Plugin Views

    private fun installPluginConnectHook(loader: ClassLoader) {
        val mgrClass = Reflect.findClassIfExists(CLS_SEEDLING_PLUGIN_MGR, loader) ?: return
        mgrClass.declaredMethods
            .filter { it.name == "onPluginConnected" && it.parameterCount == 2 }
            .forEachIndexed { idx, method ->
                ModernHookRegistry.installFast("$TAG:pluginConnect:$idx", method, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    runCatching {
                        val pluginCl = chain.getArg(0)?.javaClass?.classLoader
                        val ctxCl = (chain.getArg(1) as? Context)?.classLoader
                        for (cl in listOfNotNull(pluginCl, ctxCl).distinct()) {
                            if (cl !== loader) hookPluginClasses(cl)
                        }
                    }.onFailure { diagnose("SeedlingPluginManager.onPluginConnected hook error", it) }
                    result
                })
            }
    }

    private fun maybeHookPluginFromView(view: View) {
        val cl = view.javaClass.classLoader ?: return
        if (hookedPluginLoaders.contains(cl)) return
        val name = view.javaClass.name
        if (name == CLS_CARD_BG || name == CLS_CARD_GRAD || name == CLS_CARD_VIEW ||
            name.startsWith(PLUGIN_CARD_PREFIX)
        ) {
            hookPluginClasses(cl)
        }
    }

    private fun hookPluginClasses(pluginLoader: ClassLoader) {
        if (!hookedPluginLoaders.add(pluginLoader)) return
        Reflect.findClassIfExists(CLS_CARD_BG, pluginLoader)?.let(::hookCardBackgroundViewClass)
        Reflect.findClassIfExists(CLS_CARD_GRAD, pluginLoader)?.let(::hookCardGradientOverlayViewClass)
        Reflect.findClassIfExists(CLS_CARD_VIEW, pluginLoader)?.let(::hookCardViewClass)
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
                    viewToVrm[view]?.let { lastParamState.remove(it) }
                    syncCardView(view, force = true)
                    findEnclosingCardView(view)?.let { syncTopCardContentBg(it, null) }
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

    private fun hookCardGradientOverlayViewClass(cls: Class<*>) {
        if (!hookedCardGradClasses.add(cls)) return
        val classKey = cls.name + "@" + System.identityHashCode(cls)
        runCatching {
            val hook = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.thisObject as? View ?: return@runCatching
                    if (!isInsideExcludedLockOrCapsuleView(view)) {
                        patchGradientOverlay(view)
                    }
                }.onFailure { diagnose("CardGradientOverlayView hook error", it) }
                result
            }
            var count = 0
            for (methodName in listOf(
                "onAttachedToWindow", "onLayout", "onSizeChanged", "setBackground", "setVisibility",
            )) {
                var current: Class<*>? = cls
                var matched = false
                while (current != null && current != Any::class.java && !matched) {
                    val methods = current.declaredMethods.filter { it.name == methodName }
                    if (methods.isNotEmpty()) {
                        methods.forEachIndexed { idx, m ->
                            ModernHookRegistry.installFast("$TAG:gradView:$classKey:$methodName:$idx", m, hook)
                            count++
                        }
                        matched = true
                    }
                    current = current.superclass
                }
            }
            logOnce("cardGrad:$classKey", "DynamicIsland: hooked CardGradientOverlayView ($count)")
        }.onFailure { diagnose("CardGradientOverlayView hook failed", it) }
    }

    private fun hookCardViewClass(cls: Class<*>) {
        if (!hookedCardViewClasses.add(cls)) return
        val classKey = cls.name + "@" + System.identityHashCode(cls)
        runCatching {
            val syncHook = XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                runCatching {
                    val view = chain.thisObject as? View ?: return@runCatching
                    if (!isInsideExcludedLockOrCapsuleView(view)) {
                        syncTopCardContentBg(view, null)
                    }
                }.onFailure { diagnose("CardView content bg sync error", it) }
                result
            }
            cls.declaredMethods.filter {
                it.name == "onAttachedToWindow" || it.name == "onLayout"
            }.forEachIndexed { idx, m ->
                ModernHookRegistry.installFast("$TAG:cardViewSync:$classKey:$idx", m, syncHook)
            }
            cls.declaredMethods.filter { it.name == "onDetachedFromWindow" }
                .forEachIndexed { idx, m ->
                    ModernHookRegistry.installFast("$TAG:cardViewDetach:$classKey:$idx", m, XposedInterface.Hooker { chain ->
                        runCatching {
                            (chain.thisObject as? View)?.let(::resetTopCardContentBg)
                        }.onFailure { diagnose("CardView detach reset error", it) }
                        chain.proceed()
                    })
                }
            logOnce("cardView:$classKey", "DynamicIsland: hooked CardView content bg lifecycle")
        }.onFailure { diagnose("CardView hook failed", it) }
    }

    // --------------------------------------------------- Live Sync & Restore

    private fun syncCardView(view: View, force: Boolean) {
        if (inReapply.get() == true) return
        val desiredState = desiredIslandState()
        val stock = isStockAppearance()
        val op = FluidCloudAppearanceRules.clampOpacity(islandOpacity())

        var syncedBlurBackend = false
        val vrm = viewToVrm[view] ?: findVrmFieldOnView(view)?.also {
            recordVrmViewMapping(it, view)
        }
        if (vrm != null) {
            val recorded = lastParamState[vrm]
            if (force || recorded != desiredState) {
                val param = lastBlurParam[vrm] ?: extractBlurParamFromVrm(vrm)?.also {
                    lastBlurParam.put(vrm, it)
                    ensureOrigParamSaved(vrm, it)
                }
                if (param != null) {
                    ensureOrigParamSaved(vrm, param)
                    if (recorded == null && stock) {
                        lastParamState.put(vrm, desiredState)
                    } else {
                        val cloned = cloneBlurParam(vrm, param)
                        if (cloned != null) {
                            if (stock) restoreBlurParam(vrm, cloned)
                            else applyIslandOpacityToBlurParam(vrm, cloned, op)
                            withReapply {
                                Reflect.callMethod(vrm, METHOD_SET_BLUR_PARAMS, cloned)
                            }
                            lastParamState.put(vrm, desiredState)
                            extractBbdFromVrm(vrm)?.invalidateSelf()
                            view.invalidate()
                        }
                    }
                }
            }
            val percent = if (enabled()) blurPercent() else 100
            val origRadius = originalVrmRadius[vrm]
            if (origRadius != null && (force || lastVrmBlurPercent[vrm] != percent)) {
                val targetRadius = if (FluidCloudAppearanceRules.isIdentityBlur(percent)) {
                    origRadius
                } else {
                    FluidCloudAppearanceRules.scaledBlurRadius(origRadius, percent)
                }
                withReapply {
                    Reflect.callMethod(vrm, METHOD_SET_RADIUS, targetRadius)
                }
                lastVrmBlurPercent.put(vrm, percent)
            }
            syncedBlurBackend = true
        }

        if (!syncedBlurBackend) {
            val bbd = unwrapBlurDrawable(view.background)
            if (bbd != null) {
                bbdToView.put(bbd, view)
                taggedIslandView.put(view, true)
                val extImpl = extractBbdExtImpl(bbd)
                val extParam = extImpl?.let { readObjectField(it, "mBlurParams") }
                val param = lastBlurParam[bbd] ?: extParam?.also {
                    lastBlurParam.put(bbd, it)
                    ensureOrigParamSaved(bbd, it)
                }
                if (param != null && extImpl != null) {
                    val recorded = lastParamState[bbd]
                    if (force || recorded != desiredState) {
                        ensureOrigParamSaved(bbd, param)
                        if (recorded == null && stock) {
                            lastParamState.put(bbd, desiredState)
                        } else {
                            val cloned = cloneBlurParam(bbd, param)
                            if (cloned != null) {
                                if (stock) restoreBlurParam(bbd, cloned)
                                else applyIslandOpacityToBlurParam(bbd, cloned, op)
                                withReapply {
                                    Reflect.callMethod(extImpl, METHOD_SET_BLUR_PARAMS, cloned)
                                }
                                lastParamState.put(bbd, desiredState)
                                bbd.invalidateSelf()
                                view.invalidate()
                            }
                        }
                    }
                } else {
                    val recordedDirect = lastDirectColorState[bbd]
                    if (force || recordedDirect != desiredState) {
                        val origColor = originalColor[bbd]
                            ?: (readObjectField(bbd, "mColor") as? Int)?.also { originalColor.put(bbd, it) }
                        if (origColor != null) {
                            if (recordedDirect == null && stock) {
                                lastDirectColorState.put(bbd, desiredState)
                            } else {
                                val targetColor = if (stock) origColor
                                else FluidCloudAppearanceRules.islandColor(origColor, op)
                                withReapply {
                                    Reflect.callMethod(bbd, METHOD_SET_COLOR, targetColor)
                                }
                                lastDirectColorState.put(bbd, desiredState)
                                bbd.invalidateSelf()
                                view.invalidate()
                            }
                        }
                    }
                }
            }
        }

        // Layer A: remove/restore gradient mask on background layers & sibling CardGradientOverlayView.
        patchViewBackgroundLayers(view)
        reapplySiblingGradient(view)

        // Layer B: sync content bg stripping if state changed since last CardView layout.
        val cardView = findEnclosingCardView(view)
        if (cardView != null && (force || topCardStripState[cardView] != desiredStripFlag())) {
            syncTopCardContentBg(cardView, null)
        }
    }

    // ----------------------------------------- Layer A: Gradient Mask Removal

    private fun patchViewBackgroundLayers(view: View) {
        val bg = view.background ?: return
        if (bg is LayerDrawable) {
            var changed = false
            for (i in 0 until bg.numberOfLayers) {
                if (patchGradientDrawable(bg.getDrawable(i))) changed = true
            }
            if (changed) view.invalidate()
        } else if (patchGradientDrawable(bg)) {
            view.invalidate()
        }
    }

    private fun reapplySiblingGradient(view: View) {
        val parent = view.parent as? ViewGroup ?: return
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i) ?: continue
            if (child.javaClass.name == CLS_CARD_GRAD ||
                child.javaClass.name.endsWith(".CardGradientOverlayView")
            ) {
                patchGradientOverlay(child)
            }
        }
    }

    private fun patchGradientOverlay(view: View) {
        if (isInsideExcludedLockOrCapsuleView(view)) return
        val bg = view.background ?: return
        if (patchGradientDrawable(bg)) {
            view.invalidate()
        }
    }

    private fun desiredGradFastKey(drawable: Drawable): Int {
        val stripBit = if (enabled() && removeIslandMask()) 1 else 0
        val bounds = drawable.bounds
        return (stripBit shl 20) xor (bounds.width() * 31) xor (bounds.height() * 961)
    }

    private fun patchGradientDrawable(drawable: Drawable?): Boolean {
        if (drawable == null) return false
        val hostView = resolveHostView(drawable)
        if (hostView != null && isInsideExcludedLockOrCapsuleView(hostView)) return false

        val ref = inspectGradientDrawable(drawable.javaClass) ?: return false
        hookGradientDrawableClass(drawable.javaClass)

        val stripMask = enabled() && removeIslandMask()
        val bounds = drawable.bounds
        var width = bounds.width()
        var height = bounds.height()
        if (width <= 0 && ref.widthField != null) {
            runCatching { ref.widthField.getInt(drawable) }.getOrNull()?.takeIf { it > 0 }?.let { width = it }
        }
        if (height <= 0 && ref.heightField != null) {
            runCatching { ref.heightField.getInt(drawable) }.getOrNull()?.takeIf { it > 0 }?.let { height = it }
        }

        val fastKey = desiredGradFastKey(drawable)
        val configHash = ((if (stripMask) 1 else 0) * 31 + width) * 31 + height
        if (lastGradHash[drawable] == configHash) {
            lastGradFastKey.put(drawable, fastKey)
            return false
        }

        val origStops = origGradStops[drawable] ?: runCatching {
            IntArray(3) { idx -> ref.colorFields[idx].getInt(drawable) }.also {
                origGradStops.put(drawable, it)
            }
        }.getOrNull() ?: return false

        return runCatching {
            if (!stripMask) {
                val currentShader = ref.shaderField.get(drawable)
                if (ref.colorFields[0].getInt(drawable) == origStops[0] &&
                    ref.colorFields[1].getInt(drawable) == origStops[1] &&
                    ref.colorFields[2].getInt(drawable) == origStops[2] &&
                    currentShader !== TRANSPARENT_SHADER &&
                    currentShader != null
                ) {
                    lastGradHash.put(drawable, configHash)
                    lastGradFastKey.put(drawable, fastKey)
                    return@runCatching false
                }
                for (i in 0 until 3) {
                    ref.colorFields[i].setInt(drawable, origStops[i])
                }
                ref.shaderField.set(drawable, null)
                (ref.paintField?.get(drawable) as? Paint)?.shader = null
                ref.widthField?.setInt(drawable, -1)
                ref.heightField?.setInt(drawable, -1)
                drawable.alpha = 255
            } else {
                for (i in 0 until 3) {
                    ref.colorFields[i].setInt(drawable, 0)
                }
                val hasSize = width > 0 && height > 0
                val shader = if (hasSize) TRANSPARENT_SHADER else null
                ref.shaderField.set(drawable, shader)
                (ref.paintField?.get(drawable) as? Paint)?.shader = shader
                ref.widthField?.setInt(drawable, if (hasSize) width else -1)
                ref.heightField?.setInt(drawable, if (hasSize) height else -1)
                drawable.alpha = 255
                logOnce("grad_mask_removed", "DynamicIsland: stripped island gradient dark overlay mask")
            }
            lastGradHash.put(drawable, configHash)
            lastGradFastKey.put(drawable, fastKey)
            true
        }.getOrDefault(false)
    }

    private fun hookGradientDrawableClass(cls: Class<*>) {
        if (!hookedGradDrawableClasses.add(cls)) return
        val classKey = cls.name + "@" + System.identityHashCode(cls)
        runCatching {
            runCatching {
                cls.getDeclaredMethod("draw", Canvas::class.java)
            }.getOrNull()?.let { drawMethod ->
                ModernHookRegistry.installFast("$TAG:gradDraw:$classKey", drawMethod, XposedInterface.Hooker { chain ->
                    val drawable = chain.thisObject as? Drawable
                    if (drawable != null) {
                        runCatching {
                            val fastKey = desiredGradFastKey(drawable)
                            if (lastGradFastKey[drawable] != fastKey) {
                                patchGradientDrawable(drawable)
                            }
                        }.onFailure { diagnose("GradientDrawable.draw mask check error", it) }
                    }
                    chain.proceed()
                })
            }
            runCatching {
                cls.getDeclaredMethod("a", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            }.getOrNull()?.let { sizeMethod ->
                ModernHookRegistry.installFast("$TAG:gradSize:$classKey", sizeMethod, XposedInterface.Hooker { chain ->
                    val result = chain.proceed()
                    val drawable = chain.thisObject as? Drawable
                    if (drawable != null && (enabled() || origGradStops[drawable] != null)) {
                        runCatching {
                            lastGradHash.remove(drawable)
                            lastGradFastKey.remove(drawable)
                            patchGradientDrawable(drawable)
                        }.onFailure { diagnose("GradientDrawable.a resize mask check error", it) }
                    }
                    result
                })
            }
            logOnce("gradDrawable:$classKey", "DynamicIsland: hooked gradient mask drawable ${cls.simpleName}")
        }.onFailure { diagnose("GradientDrawable hook failed", it) }
    }

    /**
     * Structural inspector matching C17 `DynamicIslandHook.inspectGradientDrawable` (`:4070-4124`)
     * and adapting to ColorOS 17.0.2.300 where the 3 color fields (`a,b,c`) are non-final ints.
     */
    private fun inspectGradientDrawable(cls: Class<*>): GradReflection? {
        if (missingGradRefClasses.contains(cls)) return null
        gradRefCache[cls]?.let { return it }

        var shaderField: Field? = null
        var paintField: Field? = null
        val finalInts = mutableListOf<Field>()
        val otherInts = mutableListOf<Field>()
        var widthField: Field? = null
        var heightField: Field? = null

        for (field in cls.declaredFields) {
            if (Modifier.isStatic(field.modifiers)) continue
            val type = field.type
            when {
                type == LinearGradient::class.java || type == Shader::class.java -> {
                    field.isAccessible = true
                    shaderField = field
                }
                type == Paint::class.java -> {
                    field.isAccessible = true
                    paintField = field
                }
                type == Int::class.javaPrimitiveType -> {
                    field.isAccessible = true
                    when {
                        Modifier.isFinal(field.modifiers) -> finalInts += field
                        field.name == "j" -> widthField = field
                        field.name == "k" -> heightField = field
                        else -> otherInts += field
                    }
                }
            }
        }

        val colorFields: List<Field> = when {
            finalInts.size == 3 -> {
                if (widthField == null && otherInts.isNotEmpty()) widthField = otherInts[0]
                if (heightField == null && otherInts.size >= 2) heightField = otherInts[1]
                finalInts
            }
            otherInts.size >= 3 -> {
                val chosen = otherInts.take(3)
                if (widthField == null && otherInts.size >= 4) widthField = otherInts[3]
                if (heightField == null && otherInts.size >= 5) heightField = otherInts[4]
                chosen
            }
            else -> emptyList()
        }

        if (shaderField == null || colorFields.size != 3) {
            missingGradRefClasses.add(cls)
            return null
        }

        val ref = GradReflection(
            shaderField = shaderField,
            paintField = paintField,
            colorFields = colorFields.toTypedArray(),
            widthField = widthField,
            heightField = heightField,
        )
        return gradRefCache.putIfAbsent(cls, ref) ?: ref
    }

    // ----------------------------- Layer B: Top Card Dark Content Bg Stripping

    private fun findEnclosingCardView(view: View): View? {
        var current: View? = view
        var depth = 0
        while (current != null && depth < 8) {
            if (current.javaClass.name == CLS_CARD_VIEW) return current
            current = current.parent as? View
            depth++
        }
        return null
    }

    private fun getCardViewContentView(cardView: View): View? {
        runCatching {
            val cached = cardViewGetContentViewMethod?.takeIf { it.declaringClass.isInstance(cardView) }
                ?: cardView.javaClass.getMethod("getContentView").also {
                    it.isAccessible = true
                    cardViewGetContentViewMethod = it
                }
            (cached.invoke(cardView) as? View)?.let { return it }
        }
        if (cardView is ViewGroup) {
            for (i in 0 until cardView.childCount) {
                val child = cardView.getChildAt(i) ?: continue
                val name = child.javaClass.name
                if (name != CLS_CARD_BG && name != CLS_CARD_GRAD) return child
            }
        }
        return null
    }

    private fun isSkippedBfsObject(obj: Any?): Boolean {
        if (obj == null || obj is String || obj is Number || obj is Boolean || obj is Char ||
            obj is Class<*> || obj is View || obj is Context || obj is android.content.res.Resources ||
            obj is Drawable || obj is android.graphics.Rect || obj is android.graphics.RectF ||
            obj is android.os.Handler || obj is android.os.Looper || obj is Collection<*> ||
            obj is Map<*, *>
        ) {
            return true
        }
        val cls = obj.javaClass
        if (cls.isArray || cls.isPrimitive || cls.isEnum) return true
        val name = cls.name
        return name.startsWith("java.") || name.startsWith("javax.") ||
            name.startsWith("android.") || name.startsWith("androidx.") || name.startsWith("kotlin.")
    }

    private fun findSeedlingCardTarget(root: Any, loader: ClassLoader?): Any? {
        val cl = loader ?: root.javaClass.classLoader
        val pantanalCls = Reflect.findClassIfExists(CLS_PANTANAL_SEEDLING_CARD, cl)
        val oplusCls = Reflect.findClassIfExists(CLS_OPLUS_ISEEDLING, cl)
        if (pantanalCls == null && oplusCls == null) return null

        val visited = IdentityHashMap<Any, Boolean>()
        val queue = ArrayDeque<Any>()
        val depths = ArrayDeque<Int>()
        visited[root] = true
        queue.add(root)
        depths.add(0)
        var fallback: Any? = null
        var count = 0

        while (queue.isNotEmpty() && count < 48) {
            val current = queue.poll() ?: continue
            val depth = depths.poll() ?: 0
            count++
            if (pantanalCls != null && pantanalCls.isInstance(current)) return current
            if (fallback == null && oplusCls != null && oplusCls.isInstance(current)) fallback = current
            if (depth >= 4) continue

            var cls: Class<*>? = current.javaClass
            while (cls != null && cls != Any::class.java) {
                val clsName = cls.name
                if (clsName.startsWith("java.") || clsName.startsWith("android.") ||
                    clsName.startsWith("androidx.") || clsName.startsWith("kotlin.")
                ) {
                    break
                }
                for (field in cls.declaredFields) {
                    if (Modifier.isStatic(field.modifiers)) continue
                    val fType = field.type
                    if (fType.isPrimitive || fType == String::class.java || fType.isArray) continue
                    val value = runCatching {
                        field.isAccessible = true
                        field.get(current)
                    }.getOrNull() ?: continue
                    if (visited.containsKey(value)) continue
                    if (pantanalCls != null && pantanalCls.isInstance(value)) return value
                    if (fallback == null && oplusCls != null && oplusCls.isInstance(value)) fallback = value
                    if (!isSkippedBfsObject(value)) {
                        visited[value] = true
                        queue.add(value)
                        depths.add(depth + 1)
                    }
                }
                cls = cls.superclass
            }
        }
        return fallback
    }

    private fun applySeedlingDisableContentBg(contentView: View, seedlingTarget: Any, strip: Boolean) {
        val desired = if (strip) 1 else 0
        if (topCardDisableBgState[contentView] == desired) return
        runCatching {
            val bundle = Bundle().apply { putInt("disableContentBgColor", desired) }
            Reflect.callMethod(seedlingTarget, "setDynamicConfiguration", contentView, bundle)
            topCardDisableBgState.put(contentView, desired)
            if (strip) {
                logOnce(
                    "content_bg_stripped",
                    "DynamicIsland: applied disableContentBgColor=1 to seedling card",
                )
            }
        }
    }

    private fun isStrippableCardRootBg(drawable: Drawable?): Boolean {
        if (drawable == null) return false
        val name = drawable.javaClass.name
        if (name.contains("LightDrawable") || name.startsWith("com.oplus.systemui.plugins.")) return false
        if (drawable is ColorDrawable) return drawable.alpha > 0
        if (drawable is GradientDrawable || drawable is ShapeDrawable) return true
        if (drawable is DrawableWrapper) return isStrippableCardRootBg(drawable.drawable)
        return false
    }

    private fun stripOrRestoreSingleViewBg(view: View?, strip: Boolean, onlyColorDrawable: Boolean) {
        if (view == null) return
        val name = view.javaClass.name
        if (name == CLS_CARD_BG || name == CLS_CARD_GRAD || name == CLS_PAGE_BG_VIEW || name == CLS_MEDIA_BG_VIEW) {
            return
        }
        if (strip) {
            val bg = view.background ?: return
            val canStrip = if (onlyColorDrawable) {
                bg is ColorDrawable && bg.alpha > 0
            } else {
                isStrippableCardRootBg(bg)
            }
            if (canStrip) {
                if (topCardOrigBg[view] == null) topCardOrigBg.put(view, bg)
                view.background = null
            }
        } else {
            val saved = topCardOrigBg[view] ?: return
            topCardOrigBg.remove(view)
            if (view.background == null) view.background = saved
        }
    }

    private fun syncTopCardContentBg(cardView: View, candidateTarget: Any?) {
        if (cardView.javaClass.name != CLS_CARD_VIEW) return
        val contentView = getCardViewContentView(cardView) ?: return
        val stripFlag = desiredStripFlag()
        val shouldStrip = stripFlag == 1
        topCardStripState.put(cardView, stripFlag)

        var target = topCardSeedlingTarget[contentView]
        if (target == null && (shouldStrip || candidateTarget != null)) {
            val resolved = findSeedlingCardTarget(candidateTarget ?: cardView, cardView.javaClass.classLoader)
            target = resolved ?: java.lang.Boolean.FALSE
            topCardSeedlingTarget.put(contentView, target)
        }
        if (target != null && target != java.lang.Boolean.FALSE &&
            (shouldStrip || topCardDisableBgState[contentView] != null)
        ) {
            applySeedlingDisableContentBg(contentView, target, shouldStrip)
        }

        stripOrRestoreSingleViewBg(contentView, shouldStrip, onlyColorDrawable = false)
        if (contentView is ViewGroup && contentView.childCount == 1) {
            val child = contentView.getChildAt(0)
            if (child is ViewGroup) {
                if (!shouldStrip) {
                    stripOrRestoreSingleViewBg(child, strip = false, onlyColorDrawable = true)
                } else if (contentView.width > 0 && contentView.height > 0 &&
                    child.width >= contentView.width - 4 && child.height >= contentView.height - 4
                ) {
                    stripOrRestoreSingleViewBg(child, strip = true, onlyColorDrawable = true)
                }
            }
        }
    }

    private fun resetTopCardContentBg(cardView: View) {
        topCardStripState.remove(cardView)
        val contentView = getCardViewContentView(cardView) ?: return
        topCardSeedlingTarget.remove(contentView)
        topCardDisableBgState.remove(contentView)
        stripOrRestoreSingleViewBg(contentView, strip = false, onlyColorDrawable = false)
        if (contentView is ViewGroup && contentView.childCount == 1) {
            val child = contentView.getChildAt(0)
            if (child is ViewGroup) {
                stripOrRestoreSingleViewBg(child, strip = false, onlyColorDrawable = true)
            }
        }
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
     * verified from C17 1.1.4 bytecode). Applies dark mix when opacity < 100 OR removeIslandMask.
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
        if (clampedOp >= FluidCloudAppearanceRules.MAX_OPACITY && !removeIslandMask()) {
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
            current = (current as? DrawableWrapper)?.drawable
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
