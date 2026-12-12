package com.mi.onextbox.lsp

import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.WeakHashMap

/** Changes native material inputs; ViewRootManager still owns blur, corners and animation. */
internal class FluidCloudExpandedMaterialHooks(
    private val enabled: () -> Boolean,
    private val logged: (String, String) -> Unit,
    private val report: (String, Throwable) -> Unit,
) {
    private companion object {
        /**
         * `(View host, ViewRootManager root, CardGradientOverlayView overlay)` background builder.
         * ColorOS 17 moved it to an obfuscated plugin helper; ColorOS 16 kept it in the
         * `com.heytap` helper. Each entry is resolved by signature, never by assumption.
         */
        val BUILDER_CANDIDATES = listOf(
            "com.oplus.systemui.plugins.r8.t41" to "l",
            "com.heytap.log.nx.obus.a" to "b",
        )
    }

    private val scope = FluidCloudExpandedBuildScope()
    private val backgrounds = WeakHashMap<View, WeakReference<Drawable>>()

    fun captureReloadState(): Array<Array<Any>> = backgrounds.mapNotNull { (view, drawable) ->
        drawable.get()?.let { arrayOf<Any>(view, it) }
    }.toTypedArray()

    fun restoreReloadState(saved: Any?) {
        (saved as? Array<*>)?.forEach { item ->
            val values = item as? Array<*> ?: return@forEach
            val view = values.getOrNull(0) as? View ?: return@forEach
            val background = values.getOrNull(1) as? Drawable ?: return@forEach
            backgrounds[view] = WeakReference(background)
        }
    }

    fun install(loader: ClassLoader, prefix: String) = runCatching {
        installParamColors(loader)

        val plugin = FluidCloudMaterialRules.PLUGIN_PACKAGE
        val root = Reflect.findClass("com.oplus.view.ViewRootManager", loader)
        val overlay = Reflect.findClassIfExists("$plugin.seedling.card.ui.view.CardGradientOverlayView", loader)
        val builder = resolveBuilder(loader, root, overlay)
        if (builder == null) {
            // A re-obfuscated plugin keeps its native expanded card. Report once and still
            // install the remaining callers so a future OTA degrades instead of half-hooking.
            logged("expanded:unsupported", "Expanded background builder absent on this host; native card retained")
            installCallers(loader, plugin)
            return@runCatching
        }
        val separateOverlay = builder.parameterCount == 3
        installGradient(loader, plugin, overlay, separateOverlay)
        installBackground(prefix, builder, loader, separateOverlay)
        installCallers(loader, plugin)
        logged("expanded:installed:$prefix", "Native expanded Pui material hooks installed; no resource overlay")
    }.onFailure { report("Expanded native material hook unavailable", it) }

    /** `OplusBlurParam#setMaterialParams(int, float[], float[])` shared by every expanded card. */
    private fun installParamColors(loader: ClassLoader) {
        val params = Reflect.findClass("com.oplus.graphics.OplusBlurParam", loader)
            .getDeclaredMethod("setMaterialParams", Int::class.javaPrimitiveType,
                FloatArray::class.java, FloatArray::class.java)
        ModernHookRegistry.installFast("ONextBox-FluidMaterial:expanded:params", params, XposedInterface.Hooker { chain ->
            val style = scope.current
            val blend = chain.getArg(1) as? FloatArray
            val mix = chain.getArg(2) as? FloatArray
            if (!FluidCloudExpandedMaterialRules.shouldReplaceParams(style != null, chain.getArg(0) as Int,
                    blend?.size, mix?.size)) return@Hooker chain.proceed()
            val args = chain.args.toTypedArray()
            // The overlay does not change card_background_blend_color_old. Retain it on
            // legacy blur devices while replacing the shared mix color in both branches.
            if (style?.modernBlur == true) args[1] = FluidCloudExpandedMaterialRules.rgba(
                FluidCloudExpandedMaterialRules.BLEND_COLOR)
            args[2] = FluidCloudExpandedMaterialRules.rgba(FluidCloudExpandedMaterialRules.MIX_COLOR)
            val result = chain.proceed(args)
            logged("expanded:params:${style?.modernBlur}",
                "Expanded native material uses Pui color inputs; modernBlur=${style?.modernBlur}")
            result
        })
        ModernHookRuntime.requireModule().deoptimize(params)
    }

    private fun resolveBuilder(loader: ClassLoader, root: Class<*>, overlay: Class<*>?): Method? {
        for ((className, methodName) in BUILDER_CANDIDATES) {
            val target = Reflect.findClassIfExists(className, loader) ?: continue
            if (overlay != null) runCatching {
                target.getDeclaredMethod(methodName, View::class.java, root, overlay)
            }.getOrNull()?.let { return it }
            runCatching {
                target.getDeclaredMethod(methodName, View::class.java, root)
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun installGradient(loader: ClassLoader, plugin: String, overlay: Class<*>?, separateOverlay: Boolean) {
        if (separateOverlay) {
            // ColorOS 17 keeps the overlay colours on the view itself as a colour triple.
            // The plugin owns its own kotlin runtime, so the parameter type must be matched by
            // name; a class-identity comparison never succeeds across class loaders.
            val setColors = overlay?.declaredMethods?.firstOrNull {
                it.name == "a" && it.parameterCount == 2 &&
                    it.parameterTypes[0].name == "kotlin.Triple" &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType
            }
            if (setColors != null) {
                // Build the triple from the plugin's own class loader; the module's copy of
                // kotlin.Triple is a different class and would be rejected by reflection.
                val tripleType = setColors.parameterTypes[0]
                ModernHookRegistry.installFast("ONextBox-FluidMaterial:expanded:overlayColors", setColors,
                    XposedInterface.Hooker { chain ->
                        if (scope.current == null) return@Hooker chain.proceed()
                        val args = chain.args.toTypedArray()
                        args[0] = Reflect.newInstance(tripleType,
                            FluidCloudExpandedMaterialRules.GRADIENT_COLOR,
                            FluidCloudExpandedMaterialRules.GRADIENT_COLOR,
                            FluidCloudExpandedMaterialRules.GRADIENT_COLOR)
                        chain.proceed(args)
                    })
                ModernHookRuntime.requireModule().deoptimize(setColors)
                return
            }
            installOverlayDraw(loader, plugin, overlay)
        } else {
            installGradientColors(loader, plugin)
        }
    }

    /** ColorOS 16 kept the overlay gradient in a drawable that draws over the card material. */
    private fun installOverlayDraw(loader: ClassLoader, plugin: String, overlay: Class<*>?) = runCatching {
        val gradientType = "$plugin.seedling.card.ui.view.f"
        val gradient = Reflect.findClass(gradientType, loader).declaredConstructors.single {
            it.parameterCount == 5 &&
                it.parameterTypes.take(3).all { type -> type == Int::class.javaPrimitiveType } &&
                it.parameterTypes[3] == Float::class.javaPrimitiveType
        }
        val draw = gradient.declaringClass.getDeclaredMethod("draw", android.graphics.Canvas::class.java)
        ModernHookRegistry.installFast("ONextBox-FluidMaterial:expanded:overlayDraw", draw, XposedInterface.Hooker { chain ->
            var owner = (chain.thisObject as Drawable).callback
            while (owner is Drawable) owner = owner.callback
            if (owner is View && (overlay?.isInstance(owner) == true || isBackgroundHost(owner)) && enabled()) {
                logged("expanded:overlay", "Expanded card gradient omitted over notification material")
                null
            } else chain.proceed()
        })
        ModernHookRuntime.requireModule().deoptimize(draw)
    }.onFailure { report("Expanded overlay gradient hook unavailable", it) }

    /** ColorOS 16 inline gradient colors on the card background drawable. */
    private fun installGradientColors(loader: ClassLoader, plugin: String) = runCatching {
        val gradient = Reflect.findClass("$plugin.seedling.util.d", loader).declaredConstructors.single {
            it.parameterCount == 4 &&
                it.parameterTypes.take(3).all { type -> type == Int::class.javaPrimitiveType }
        }
        ModernHookRegistry.installFast("ONextBox-FluidMaterial:expanded:gradient", gradient, XposedInterface.Hooker { chain ->
            if (scope.current == null) return@Hooker chain.proceed()
            val args = chain.args.toTypedArray()
            repeat(3) { args[it] = FluidCloudExpandedMaterialRules.GRADIENT_COLOR }
            chain.proceed(args)
        })
        ModernHookRuntime.requireModule().deoptimize(gradient)
    }.onFailure { report("Expanded gradient colour hook unavailable", it) }

    private fun installBackground(prefix: String, builder: Method, loader: ClassLoader, separateOverlay: Boolean) {
        val blurModeOwner = if (separateOverlay) {
            "${FluidCloudMaterialRules.PLUGIN_PACKAGE}.seedling.util.d"
        } else {
            "${FluidCloudMaterialRules.PLUGIN_PACKAGE}.seedling.util.e"
        }
        ModernHookRegistry.installFast("$prefix:background", builder, XposedInterface.Hooker { chain ->
            val view = chain.getArg(0) as? View
            val use = enabled() && view != null && isBackgroundHost(view)
            val style = if (use) FluidCloudExpandedBuildScope.Style(modernBlur(loader, blurModeOwner)) else null
            // A nested, non-target initialization shadows the outer scope. Always restore
            // the scope in finally, including when the native builder throws.
            val result = scope.duringBuild(style) { chain.proceed() }
            if (view != null) {
                if (style == null) backgrounds.remove(view) else runCatching {
                    val background = view.background ?: return@runCatching
                    // Native no-blur drawables retain their shape, outline and smooth weight.
                    if (background is GradientDrawable) {
                        val owned = background.mutate() as GradientDrawable
                        owned.setColor(FluidCloudExpandedMaterialRules.NO_BLUR_COLOR)
                        view.background = owned
                    }
                    backgrounds[view] = WeakReference(view.background!!)
                    logged("expanded:background:${view.javaClass.name}",
                        "Expanded background remains native: ${view.background?.javaClass?.simpleName}; capsule excluded")
                }.onFailure { report("Cannot retain expanded native background", it) }
            }
            result
        })
        ModernHookRuntime.requireModule().deoptimize(builder)
    }

    /**
     * ColorOS 16 exposed the modern/legacy blur branch as a static flag; newer hosts dropped
     * that helper, so fall back to the same BP animation level the notification material uses.
     */
    private fun modernBlur(loader: ClassLoader, owner: String): Boolean {
        runCatching {
            val mode = Reflect.findClass(owner, loader).getDeclaredField("a")
                .apply { isAccessible = true }.get(null) ?: return@runCatching
            return Reflect.callMethod(mode, "getValue") == true
        }
        return runCatching {
            val policy = fluidCloudAnimationPolicy(loader)
            if (policy.parameterCount == 0) policy.invoke(null) == true else policy.invoke(null, false) == true
        }.getOrDefault(false)
    }

    private fun installCallers(loader: ClassLoader, plugin: String) {
        val targets = listOf(
            "$plugin.seedling.card.ui.view.CardBackgroundView" to
                listOf("onAttachedToWindow", "onConfigurationChanged"),
            "$plugin.seedling.card.ui.view.InstantContainer" to listOf("u"),
            "$plugin.seedling.capsule.g" to listOf("onLayoutChange"),
        )
        var skipped = 0
        for ((className, methods) in targets) {
            val target = Reflect.findClassIfExists(className, loader)
            if (target == null) {
                skipped++
                continue
            }
            target.declaredMethods.filter { it.name in methods }.forEach {
                runCatching { ModernHookRuntime.requireModule().deoptimize(it) }
            }
        }
        if (skipped > 0) {
            logged("expanded:callers", "Expanded native callers absent on this host ($skipped); native paths retained")
        }
    }

    /** InstantContainer's template root can itself carry the native outer blur background. */
    fun retainBackground(view: View): Boolean {
        if (!enabled()) return false
        val native = backgrounds[view]?.get() ?: return false
        if (view.background !== native) view.background = native
        return true
    }

    private fun isBackgroundHost(view: View): Boolean {
        if (FluidCloudExpandedMaterialRules.isBackgroundHost(view.javaClass.name, false)) return true
        var parent = view.parent as? View
        while (parent != null) {
            if (parent.javaClass.name == "${FluidCloudMaterialRules.PLUGIN_PACKAGE}.seedling.card.ui.view.InstantContainer") {
                return runCatching { Reflect.getObjectField(parent, "g") === view }.getOrDefault(false)
            }
            parent = parent.parent as? View
        }
        return false
    }
}
