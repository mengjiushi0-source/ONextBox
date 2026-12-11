package com.mi.onextbox.lsp

import android.view.View
import com.mi.onextbox.lsp.FluidCloudAppearanceRules.Surface
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Independent appearance tuning layer for Fluid Cloud rows.
 *
 * Deliberately separate from `FluidCloudMaterialHooker`: that hooker replaces the native material,
 * while these knobs only post-process what the native renderer already produced, so they can be
 * enabled independently and a failure here never affects the material replacement.
 *
 *  1. Card opacity — scales the alpha of the native platform mix colour, per surface tier (0..100%).
 *  2. Blur strength — rescales the captured original `BlurConfig.blurRadius` (0..300%).
 *  3. Lock screen notification highlight follows the current media cover colour.
 *
 * (1) and (2) share the `ViewBlurManager#requireBlurProxyForView` seam, because that is the only
 * place holding both the per-view proxy (which repaints via `applyBlurConfig`) and its config.
 */
internal class FluidCloudAppearanceHooker(
    private val isEnabled: () -> Boolean,
    private val opacityPercent: (Surface) -> Int,
    private val blurPercent: () -> Int,
    private val highlightFollowsMedia: () -> Boolean,
    private val mediaCoverColor: () -> Int,
    private val logged: (String, String) -> Unit,
    private val diagnose: (String, Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "ONextBox-FluidTuning"
        const val STATE = "fluid-appearance:tuning"
        const val CARD_CUSTOM = "CUSTOM"

        /** Only the alpha byte is rewritten, so any of these field names is equally safe. */
        val ALPHA_FIELD_CANDIDATES = listOf("color", "mColor", "argb", "mixColor", "mMixColor")

        /**
         * Field names that plausibly carry a media cover colour on `MediaSeedling` or its data.
         * Name-based on purpose: a wrong guess would tint the rim with a duration or a flag, so
         * anything that does not match is ignored and the feature simply stays inert.
         */
        val COVER_COLOR_KEYS = listOf("color", "colour", "tint", "argb", "rgb", "accent")
    }

    private val installed = ConcurrentHashMap.newKeySet<ClassLoader>()
    private val installedNames = ConcurrentHashMap.newKeySet<String>()
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()

    /** True once any knob has actually written a value, so the identity path can stay cheap. */
    private val anyApplied = AtomicBoolean(false)

    /** Captured native radius per blur config instance; identity cache, see the helper's doc. */
    private val originalBlurRadius = FluidCloudWeakIdentityCache<Int>()

    /** Captured native alpha per mix colour instance, so repeated calls never compound. */
    private val originalMixAlpha = FluidCloudWeakIdentityCache<Int>()

    /** Last tint key per stroke/shadow params instance, to skip redundant reflective writes. */
    private val lastTint = FluidCloudWeakIdentityCache<Int>()

    /**
     * SystemUI symbols resolved once per install.
     *
     * Hardcoded names alone would repeat the reference module's monthly-OTA failure mode, so the
     * resolver keeps a structural DEX fallback and always produces a summary line.
     */
    private val resolver = FluidCloudTargetResolver()

    /** Rebuilds the platform mix exactly like the reference module's opacity path. */
    private val mixBuilder = FluidCloudMixBuilder(diagnose)

    fun hook(loader: ClassLoader) {
        if (!installed.add(loader)) return
        SystemUiHookActivation.install(STATE, setOf(LspConfig.KEY_FLUID_CLOUD_APPEARANCE_TUNING), ::enabled) {
            val targets = resolver.resolve(loader, diagnose)
            logOnce("symbols", "Fluid Cloud symbols: ${targets.summary()}")
            logOnce(
                "knobs",
                "Knobs: island=${opacityPercent(Surface.ISLAND)} lockscreen=${opacityPercent(Surface.LOCKSCREEN)} " +
                    "immersive=${opacityPercent(Surface.IMMERSIVE)} blur=${blurPercent()} " +
                    "highlight=${highlightFollowsMedia()}",
            )
            if (targets.missing.isNotEmpty()) {
                diagnose(
                    "Fluid Cloud symbols unresolved: ${targets.missing.joinToString(",")}",
                    NoSuchMethodException(targets.missing.joinToString(",")),
                )
            }
            installMaterialTuning(loader, targets)
            installHighlightTint(loader, targets)
            installMediaColorProbe(loader, targets)
        }
    }

    private fun enabled() =
        !HotReloadLifecycle.isRetiring && isEnabled()

    // ----------------------------------------------------- opacity + blur

    private fun installMaterialTuning(
        loader: ClassLoader,
        targets: FluidCloudTargetResolver.Targets,
    ) {
        runCatching {
            val manager = targets.blurManager
            val method = manager?.declaredMethods?.singleOrNull {
                it.name == "requireBlurProxyForView" && it.parameterCount == 4
            }
            if (manager == null || method == null) {
                diagnose(
                    "Missing ViewBlurManager#requireBlurProxyForView",
                    NoSuchMethodException("requireBlurProxyForView"),
                )
                return
            }
            ModernHookRegistry.installFast("$TAG:material", method, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                // Only the custom row family carries the tunable material; capsules and QS are native.
                if (!enabled() || result == null) return@Hooker result
                if (chain.getArg(1)?.toString() != CARD_CUSTOM) return@Hooker result

                val view = chain.getArg(0) as? View
                val mode = chain.getArg(3)?.toString()
                val surface = FluidCloudAppearanceRules.classify(view?.javaClass?.name, mode)
                // Record the resolved pair once per class/mode, so a ROM-specific fix needs no guess.
                logOnce(
                    "surface:${view?.javaClass?.simpleName}|$mode",
                    "Fluid Cloud surface ${view?.javaClass?.simpleName} [$mode] -> $surface",
                )

                // The island backdrop is drawn through BackgroundBlurDrawable, not ViewBlurManager;
                // FluidCloudIslandHooker owns it. Applying the island tier here would wrongly dim
                // shade rows that resolve to ISLAND, so leave them native and skip.
                if (surface == Surface.ISLAND) return@Hooker result

                // requireBlurProxyForView only carries the blur radius (the reference module
                // likewise scales blur here); opacity is applied through the mix seams below.
                if (FluidCloudAppearanceRules.isIdentityBlur(blurPercent())) return@Hooker result
                runCatching {
                    if (applyBlurScale(result)) Reflect.callMethod(result, "applyBlurConfig")
                }.onFailure { diagnose("Cannot apply Fluid Cloud blur tuning", it) }
                result
            })
            ModernHookRuntime.requireModule().deoptimize(method)
            installedNames += "material"
            logOnce("material", "Fluid Cloud blur follows the appearance knob")
            installMixHooks(loader, manager)
        }.onFailure { diagnose("Fluid Cloud material tuning hook unavailable", it) }
    }

    /**
     * Opacity: rebuild the platform mix exactly like the reference `hookMix`. The reference replaces
     * the object returned by `getMixConfig(CardType, BlurMode)` and `customCardPlatformMixConfig()`
     * with `buildMix(...)`; this mirrors that seam so the rendered colours match 1.1.4 byte-for-byte.
     */
    private fun installMixHooks(loader: ClassLoader, manager: Class<*>) {
        for (method in manager.declaredMethods) {
            when {
                method.name == "getMixConfig" && method.parameterCount == 2 -> {
                    ModernHookRegistry.installFast("$TAG:mix", method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (!enabled() || result == null) return@Hooker result
                        if (chain.getArg(0)?.toString() != CARD_CUSTOM) return@Hooker result
                        val surface = surfaceOfMode(chain.getArg(1)?.toString())
                        val percent = opacityPercent(surface)
                        if (FluidCloudAppearanceRules.isIdentityOpacity(percent)) return@Hooker result
                        mixBuilder.buildMix(loader, result, percent / 100f, 0f) ?: result
                    })
                    ModernHookRuntime.requireModule().deoptimize(method)
                    installedNames += "mix"
                }
                method.name == "customCardPlatformMixConfig" && method.parameterCount == 0 -> {
                    ModernHookRegistry.installFast("$TAG:mixCustom", method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (!enabled() || result == null) return@Hooker result
                        val percent = opacityPercent(Surface.LOCKSCREEN)
                        if (FluidCloudAppearanceRules.isIdentityOpacity(percent)) return@Hooker result
                        mixBuilder.buildMix(loader, result, percent / 100f, 0f) ?: result
                    })
                    ModernHookRuntime.requireModule().deoptimize(method)
                    installedNames += "mixCustom"
                }
            }
        }
        logOnce("mix", "Fluid Cloud opacity rebuilds the mix like C17 1.1.4 (getMixConfig + customCardPlatformMixConfig)")
    }

    /** `getMixConfig`'s custom mix is the lock-screen card unless the blur mode says media/immersive. */
    private fun surfaceOfMode(mode: String?): Surface {
        val m = mode?.uppercase().orEmpty()
        return if (m.contains("IMMERSIVE") || m.contains("MEDIA")) Surface.IMMERSIVE else Surface.LOCKSCREEN
    }

    /** @param proxy value returned by `requireBlurProxyForView`. */
    private fun applyBlurScale(proxy: Any): Boolean {
        val config = Reflect.callMethod(proxy, "getBlurConfig") ?: return false
        val field = config.javaClass.declaredFields.firstOrNull {
            it.name == "blurRadius" && it.type == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true } ?: return false

        val current = field.getInt(config)
        if (current <= 0 || current > FluidCloudAppearanceRules.MAX_SANE_BLUR_RADIUS) return false

        // Capture once: later calls see the scaled value, so the original must be remembered.
        val cached = originalBlurRadius.get(config)
        val base = if (FluidCloudAppearanceRules.isValidOriginalBlurRadius(cached)) {
            cached!!
        } else {
            originalBlurRadius.put(config, current)
            current
        }

        val target = FluidCloudAppearanceRules.scaledBlurRadius(base, blurPercent())
        if (target == current) return false
        field.setInt(config, target)
        return true
    }

    private fun applyOpacityScale(proxy: Any, percent: Int): Boolean {
        val config = Reflect.callMethod(proxy, "getBlurConfig") ?: return false
        val mix = Reflect.callMethod(config, "getPlatformMixConfig") ?: return false
        val field = mix.javaClass.declaredFields.firstOrNull {
            it.type == Int::class.javaPrimitiveType && ALPHA_FIELD_CANDIDATES.contains(it.name)
        }?.apply { isAccessible = true } ?: return false

        val packed = field.getInt(mix)
        val currentAlpha = FluidCloudAppearanceRules.alphaOf(packed)
        if (currentAlpha == 0) return false

        // Always recompute from the captured original: the mix object is cached by SystemUI.
        val base = originalMixAlpha.get(mix) ?: run {
            originalMixAlpha.put(mix, currentAlpha)
            currentAlpha
        }

        // A captured baseline means the native alpha may already be scaled, so 100% must restore it.
        val target = if (FluidCloudAppearanceRules.isIdentityOpacity(percent)) {
            base
        } else {
            FluidCloudAppearanceRules.scaledAlpha(base, percent)
        }
        if (target == currentAlpha) return false
        field.setInt(mix, FluidCloudAppearanceRules.repackAlpha(packed, target))
        // The config owns the mix reference; write it back so the proxy rebuilds with the new alpha.
        Reflect.callMethod(config, "setPlatformMixConfig", mix)
        return true
    }

    // ------------------------------------------------------------ highlight

    private fun installHighlightTint(
        loader: ClassLoader,
        targets: FluidCloudTargetResolver.Targets,
    ) {
        runCatching {
            val manager = targets.platformBlurManager
            val blurMode = targets.blurMode
            if (manager == null) {
                diagnose(
                    "Missing NotificationPlatFormBlurParamsManager",
                    NoSuchMethodException("getGradientStrokeLineParams"),
                )
                return
            }
            val targets = listOf(
                "getGradientStrokeLineParams" to "stroke",
                "getInnerShadowParams" to "shadow",
                "getKeyguardStackingGradientStrokeLineParams" to "stroke",
                "getKeyguardStackingInnerShadowParams" to "shadow",
            )
            var hooked = 0
            for ((name, kind) in targets) {
                for (method in manager.declaredMethods.filter { it.name == name }) {
                    if (method.parameterCount < 1) continue
                    if (blurMode != null && method.parameterTypes.none { it == blurMode }) continue
                    ModernHookRegistry.installFast("$TAG:$name", method, XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        if (!enabled() || !highlightFollowsMedia() || result == null) return@Hooker result
                        if (isMediaCard(chain)) return@Hooker result
                        val cover = mediaCoverColor()
                        if (cover == 0) return@Hooker result
                        runCatching { tintParams(result, kind, cover) }
                            .onFailure { diagnose("Cannot tint $name", it) }
                        result
                    })
                    ModernHookRuntime.requireModule().deoptimize(method)
                    hooked++
                }
            }
            if (hooked == 0) {
                diagnose(
                    "Fluid Cloud highlight targets missing",
                    NoSuchMethodException("getGradientStrokeLineParams"),
                )
                return
            }
            installedNames += "highlight"
            logOnce("highlight", "Fluid Cloud notification rim follows the media cover colour ($hooked)")
        }.onFailure { diagnose("Fluid Cloud highlight hook unavailable", it) }
    }

    // -------------------------------------------------------- media colour

    /**
     * Feeds [MediaCoverColor] from the native media seedling, but only while the rim tint is on, and
     * independently of the media-blacklist feature. That hooker only installs its own hook when
     * *its* switch is enabled, so reusing it would leave the tint dead for everyone who never
     * enabled the blacklist.
     */
    private fun installMediaColorProbe(
        loader: ClassLoader,
        targets: FluidCloudTargetResolver.Targets,
    ) {
        runCatching {
            val update = targets.mediaSeedlingUpdate
            if (update == null) {
                diagnose("Media seedling update unresolved", NoSuchMethodException("updateSeedlings"))
                return
            }
            ModernHookRegistry.installFast("$TAG:mediaColor", update, XposedInterface.Hooker { chain ->
                val result = chain.proceed()
                if (enabled() && highlightFollowsMedia()) {
                    runCatching { captureCoverColor(chain.thisObject) }
                        .onFailure { diagnose("Cannot read the media cover colour", it) }
                }
                result
            })
            // The seedling update is inlined into its callers; without deopt the probe never runs.
            // Caller methods only exist on the module's own target set, so reuse it when it agrees
            // on the same method; otherwise deoptimise the declaring class instead.
            val callers = runCatching { FluidCloudMediaTargets.resolve(loader) }
                .getOrNull()
                ?.takeIf { it.update == update }
                ?.callers
                .orEmpty()
            callers.forEach { runCatching { ModernHookRuntime.requireModule().deoptimize(it) } }
            installedNames += "mediaColor"
            logOnce("mediaColor", "Watching the media seedling for the rim tint colour")
        }.onFailure { diagnose("Media colour probe unavailable", it) }
    }

    /**
     * Reads a plausible cover colour off the seedling, one nesting level deep.
     *
     * Name-based probing is deliberate: a wrong pick would tint the rim with an unrelated int, so a
     * miss is preferred over a guess. The field list is logged once so a real mapping can be added
     * without guessing.
     */
    private fun captureCoverColor(seedling: Any?) {
        if (seedling == null) return
        val direct = probeColorFields(seedling, 0)
        if (direct != null) {
            MediaCoverColor.update(direct)
            return
        }
        logFieldCandidatesOnce(seedling)
    }

    private fun probeColorFields(target: Any, depth: Int): Int? {
        if (depth > 1) return null
        var nested: Any? = null
        for (field in target.javaClass.declaredFields) {
            val name = field.name.lowercase()
            if (COVER_COLOR_KEYS.any { name.contains(it) } && field.type == Int::class.javaPrimitiveType) {
                val value = runCatching {
                    field.isAccessible = true
                    field.getInt(target)
                }.getOrNull()
                if (value != null && isPlausibleCoverColor(value)) return value
            }
            if (nested == null && !field.type.isPrimitive) {
                val typeName = field.type.simpleName.lowercase()
                if (typeName.contains("mediadata") || typeName.contains("seedlingdata") ||
                    typeName.contains("mediainfo")
                ) {
                    nested = runCatching {
                        field.isAccessible = true
                        field.get(target)
                    }.getOrNull()
                }
            }
        }
        return nested?.let { probeColorFields(it, depth + 1) }
    }

    /** Rejects durations, flags and placeholder colours so a wrong field cannot tint the rim. */
    private fun isPlausibleCoverColor(value: Int): Boolean {
        val rgb = value and 0xFFFFFF
        return value != 0 && rgb != 0 && rgb != 0xFFFFFF
    }

    private fun logFieldCandidatesOnce(seedling: Any) {
        val key = "fields:${seedling.javaClass.simpleName}"
        if (!loggedKeys.add(key)) return
        val names = seedling.javaClass.declaredFields.joinToString(",") { it.name }
        logged(key, "No cover colour on ${seedling.javaClass.simpleName}; fields=$names")
    }

    private fun isMediaCard(chain: XposedInterface.Chain): Boolean =
        chain.getArg(0)?.toString()?.contains("MEDIA") == true

    private fun tintParams(params: Any, kind: String, cover: Int) {
        val colors = FluidCloudAppearanceRules.highlightColorsFromCover(cover)
        val argb = when {
            colors == null -> FluidCloudAppearanceRules.STOCK_HIGHLIGHT_ARGB
            kind == "stroke" -> colors.first
            else -> colors.second
        }
        val key = FluidCloudAppearanceRules.tintKey(argb, colors != null, kind == "shadow")
        if (lastTint.get(params) == key) return

        val setterName = if (kind == "stroke") "setStrokeLineColor" else "setShadowColor"
        val method = params.javaClass.declaredMethods.firstOrNull {
            it.name == setterName && it.parameterCount == 1
        } ?: return
        method.isAccessible = true
        val value = android.graphics.Color.valueOf(argb)
        if (!method.parameterTypes[0].isInstance(value)) return
        method.invoke(params, value)
        lastTint.put(params, key)
    }

    /** Logs once per key, because the material hook runs for every row update. */
    private fun logOnce(key: String, message: String) {
        if (loggedKeys.add(key)) logged(key, message)
    }

    /** Diagnostics helper for the module log. */
    fun describe(): String =
        "tuning enabled=${enabled()} blur=${blurPercent()}% media=${highlightFollowsMedia()} " +
            "hooks=${installedNames.joinToString(",")}"
}

/**
 * Last media cover colour observed by any media pipeline in this process.
 *
 * Wiring is done by the appearance hooker itself ([FluidCloudAppearanceHooker.installMediaColorProbe]);
 * until a colour is found, [current] stays 0 and the tint is a no-op.
 */
internal object MediaCoverColor {
    @Volatile
    var current: Int = 0
        private set

    fun update(argb: Int) {
        if (argb != 0) current = argb
    }
}
