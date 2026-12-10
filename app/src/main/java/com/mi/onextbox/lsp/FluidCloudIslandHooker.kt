package com.mi.onextbox.lsp

import android.graphics.drawable.Drawable
import android.view.View
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

/**
 * Island (top expanded fluid cloud card) opacity + blur.
 *
 * Why this seam, and why it survives the ColorOS monthly OTA:
 *  - The island backdrop is drawn through the AOSP-stable
 *    `com.android.internal.graphics.drawable.BackgroundBlurDrawable`, which OPPO does NOT
 *    obfuscate. The reference module's 17.0.2.301 regression was NOT this drawable; it was the
 *    obfuscated plugin *helper* classes it used elsewhere (`plugins.r8.*`).
 *  - The only thing that broke in 1.1.3 here was identifying which blur drawable belongs to an
 *    island card: it matched full plugin names / prefixes, and OPPO moved those classes into
 *    `plugins.r8.` so the match failed. The card *view* classes keep their simple names (the
 *    resolver's tier-1), so this hooker classifies the host view by simple name and survives the
 *    move.
 *
 * Safety contract: every reflective step is best-effort. If the host is not an island card view,
 * or the drawable/method is missing, the original colour/radius is passed through untouched — the
 * feature degrades to native and never tints something it cannot prove is the island.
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

        const val CLS_BLUR_DRAWABLE = "com.android.internal.graphics.drawable.BackgroundBlurDrawable"
        const val METHOD_SET_COLOR = "setColor"
        const val METHOD_SET_RADIUS = "setBlurRadius"

        /** Old package the card views lived in before the 17.0.2.301 move. */
        const val PLUGIN_CARD_PREFIX = "com.oplus.systemui.plugins.seedling.card."
        const val PLUGIN_SEEDLING_PREFIX = "com.oplus.systemui.plugins.seedling."
        const val CAPSULE_MARKER = ".capsule."
    }

    private val installed = ConcurrentHashMap.newKeySet<ClassLoader>()
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()

    /** First observed value per drawable, so repeated set calls never compound. */
    private val originalColor = FluidCloudWeakIdentityCache<Int>()
    private val originalRadius = FluidCloudWeakIdentityCache<Int>()

    /** Cached "is this drawable's host an island card" answer, per drawable identity. */
    private val islandDecision = FluidCloudWeakIdentityCache<Int>()

    fun hook(loader: ClassLoader) {
        if (!installed.add(loader)) return
        SystemUiHookActivation.install(STATE, setOf(LspConfig.KEY_FLUID_CLOUD_APPEARANCE_TUNING), ::enabled) {
            install(loader)
        }
    }

    private fun enabled() =
        !HotReloadLifecycle.isRetiring && isEnabled()

    private fun install(loader: ClassLoader) {
        runCatching {
            val cls = Reflect.findClassIfExists(CLS_BLUR_DRAWABLE, loader)
            if (cls == null) {
                diagnose("Island blur drawable class missing", NoSuchFieldException(CLS_BLUR_DRAWABLE))
                return
            }
            var hooked = 0
            findInHierarchy(cls, METHOD_SET_COLOR)?.let { installColor(it); hooked++ }
            findInHierarchy(cls, METHOD_SET_RADIUS)?.let { installRadius(it); hooked++ }
            if (hooked == 0) {
                diagnose(
                    "BackgroundBlurDrawable exposes neither setColor nor setBlurRadius",
                    NoSuchMethodException(METHOD_SET_COLOR),
                )
                return
            }
            logOnce("island", "Fluid Cloud island appearance active on BackgroundBlurDrawable ($hooked)")
        }.onFailure { diagnose("Island appearance hook unavailable", it) }
    }

    // --------------------------------------------------------------- colour

    private fun installColor(method: java.lang.reflect.Method) {
        ModernHookRegistry.installFast("$TAG:islandColor", method, XposedInterface.Hooker { chain ->
            val drawable = chain.thisObject as? Drawable ?: return@Hooker chain.proceed()
            val incoming = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()
            if (!enabled() || FluidCloudAppearanceRules.isIdentityOpacity(islandOpacity()) ||
                !isIslandDrawable(drawable)
            ) {
                return@Hooker chain.proceed()
            }
            val base = originalColor.get(drawable) ?: incoming.also { originalColor.put(drawable, it) }
            val target = FluidCloudAppearanceRules.islandColor(base, islandOpacity())
            if (target == incoming) chain.proceed() else chain.proceed(arrayOf<Any?>(target))
        })
        ModernHookRuntime.requireModule().deoptimize(method)
    }

    // ----------------------------------------------------------------- blur

    private fun installRadius(method: java.lang.reflect.Method) {
        ModernHookRegistry.installFast("$TAG:islandRadius", method, XposedInterface.Hooker { chain ->
            val drawable = chain.thisObject as? Drawable ?: return@Hooker chain.proceed()
            val incoming = (chain.getArg(0) as? Int) ?: return@Hooker chain.proceed()
            if (!enabled() || FluidCloudAppearanceRules.isIdentityBlur(blurPercent()) ||
                !isIslandDrawable(drawable)
            ) {
                return@Hooker chain.proceed()
            }
            val base = originalRadius.get(drawable) ?: incoming.also { originalRadius.put(drawable, it) }
            val target = FluidCloudAppearanceRules.scaledBlurRadius(base, blurPercent())
            if (target == incoming) chain.proceed() else chain.proceed(arrayOf<Any?>(target))
        })
        ModernHookRuntime.requireModule().deoptimize(method)
    }

    // ---------------------------------------------------------------- host

    private fun isIslandDrawable(drawable: Drawable): Boolean {
        when (islandDecision.get(drawable)) {
            1 -> return true
            0 -> return false
            else -> Unit
        }
        val result = isIslandCardView(resolveHostView(drawable))
        islandDecision.put(drawable, if (result) 1 else 0)
        return result
    }

    /** Mirrors the reference `resolveDrawableHostView`: unwrap callbacks that are themselves drawables. */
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

    /**
     * Walks up the view tree (bounded) looking for a fluid cloud card container. Matches on the
     * stable simple class names first, then the old package prefixes for older ColorOS builds.
     */
    private fun isIslandCardView(view: View?): Boolean {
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

    private fun findInHierarchy(start: Class<*>, methodName: String): java.lang.reflect.Method? {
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
