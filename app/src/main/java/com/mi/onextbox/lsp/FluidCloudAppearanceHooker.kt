package com.mi.onextbox.lsp

import android.view.View
import com.mi.onextbox.lsp.FluidCloudAppearanceRules.Surface
import com.mi.onextbox.lsp.compat.HotReloadLifecycle
import com.mi.onextbox.lsp.compat.ModernHookRegistry
import com.mi.onextbox.lsp.compat.ModernHookRuntime
import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import io.github.libxposed.api.XposedInterface
import java.util.concurrent.ConcurrentHashMap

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
    private val materialEnabled: () -> Boolean,
    private val removeLockscreenMask: () -> Boolean = { FluidCloudAppearanceRules.DEF_REMOVE_LOCKSCREEN_MASK },
    private val removeShadeMask: () -> Boolean = { FluidCloudAppearanceRules.DEF_REMOVE_SHADE_MASK },
    private val logged: (String, String) -> Unit,
    private val diagnose: (String, Throwable) -> Unit,
) {
    private companion object {
        const val TAG = "ONextBox-FluidTuning"
        const val STATE = "fluid-appearance:tuning"
        const val CARD_CUSTOM = "CUSTOM"

        /**
         * Owner views the C17 rim tint accepts (FluidCloudHook.java:5017-5035). Media carousel
         * and custom-row owners are excluded: their params are driven by the media pipeline.
         */
        const val CLS_CUSTOM_ROW = "OplusCustomRow"
        const val CLS_MEDIA_CAROUSEL = "OplusMediaCarouselView"
        const val CLS_EXPANDABLE_ROW = "ExpandableNotificationRow"
        const val CARD_NOTIFICATION = "NOTIFICATION"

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

    /** Captured native radius per blur config instance; identity cache, see the helper's doc. */
    private val originalBlurRadius = FluidCloudWeakIdentityCache<Int>()

    /** Last tint key per stroke/shadow params instance, to skip redundant reflective writes. */
    private val lastTint = FluidCloudWeakIdentityCache<Int>()

    /**
     * View whose `requireBlurProxyForView` call is currently on the stack. C17 keeps the same
     * thread-local (`FluidCloudHook.java:195`) so the params hooks can reject media-owned params.
     */
    private val ownerView = ThreadLocal<View?>()

    /**
     * SystemUI symbols resolved once per install.
     *
     * Hardcoded names alone would repeat the reference module's monthly-OTA failure mode, so the
     * resolver keeps a structural DEX fallback and always produces a summary line.
     */
    private val resolver = FluidCloudTargetResolver()

    /** Rebuilds the platform mix exactly like the reference module's opacity path. */
    private val mixBuilder = FluidCloudMixBuilder(diagnose)

    /**
     * B2 lock screen opacity. Installed unconditionally so a knob change, a shade transition or a
     * feature toggle can always hand the native recipe back.
     */
    private val lockMixEngine = FluidCloudLockMixEngine(
        enabled = ::enabled,
        lockscreenOpacity = { opacityPercent(Surface.LOCKSCREEN) },
        immersiveOpacity = { opacityPercent(Surface.IMMERSIVE) },
        materialEnabled = materialEnabled,
        removeLockscreenMask = removeLockscreenMask,
        removeShadeMask = removeShadeMask,
        mixBuilder = mixBuilder,
        logged = logged,
        diagnose = diagnose,
    )

    fun hook(loader: ClassLoader) {
        if (!installed.add(loader)) return
        SystemUiHookActivation.install(STATE, setOf(LspConfig.KEY_FLUID_CLOUD_APPEARANCE_TUNING), ::enabled) {
            val targets = resolver.resolve(loader, diagnose)
            logOnce("symbols", "Fluid Cloud symbols: ${targets.summary()}")
            logOnce(
                "knobs",
                "Knobs: island=${opacityPercent(Surface.ISLAND)} lockscreen=${opacityPercent(Surface.LOCKSCREEN)} " +
                    "immersive=${opacityPercent(Surface.IMMERSIVE)} blur=${blurPercent()} " +
                    "highlight=${highlightFollowsMedia()} removeLockMask=${removeLockscreenMask()} " +
                    "removeShadeMask=${removeShadeMask()}",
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
            } else {
                installBlurRadiusSeam(method)
                installOwnerTracking(method)
                installedNames += "blurRadius"
                logOnce("material", "Fluid Cloud blur follows the appearance knob")
            }
            // B2 owns the lock screen mix seams; installed unconditionally so a knob change or a
            // shade transition can always restore the native recipe.
            lockMixEngine.hook(loader, manager)
        }.onFailure { diagnose("Fluid Cloud material tuning hook unavailable", it) }
    }

    /**
     * Blur radius seam only (`ViewBlurManager#requireBlurProxyForView`).
     *
     * The lock screen gate, opacity and restore for the CUSTOM mix are owned by
     * [FluidCloudLockMixEngine]; this seam stays in place for B4's blur radius work.
     */
    private fun installBlurRadiusSeam(method: java.lang.reflect.Method) {
        ModernHookRegistry.installFast("$TAG:material", method, XposedInterface.Hooker { chain ->
            val result = chain.proceed()
            if (!enabled() || result == null) return@Hooker result
            if (chain.getArg(1)?.toString() != CARD_CUSTOM) return@Hooker result
            val percent = blurPercent()
            runCatching {
                if (applyBlurScale(result, percent)) Reflect.callMethod(result, "applyBlurConfig")
            }.onFailure { diagnose("Cannot apply Fluid Cloud blur tuning", it) }
            result
        })
        ModernHookRuntime.requireModule().deoptimize(method)
    }

    /** @param proxy value returned by `requireBlurProxyForView`. */
    private fun installOwnerTracking(method: java.lang.reflect.Method) {
        ModernHookRegistry.installFast("$TAG:owner", method, XposedInterface.Hooker { chain ->
            val view = chain.getArg(0) as? View
            if (view != null) ownerView.set(view)
            chain.proceed()
        })
        ModernHookRuntime.requireModule().deoptimize(method)
    }

    /** @param proxy value returned by `requireBlurProxyForView`. */
    private fun applyBlurScale(proxy: Any, percent: Int): Boolean {
        val config = Reflect.callMethod(proxy, "getBlurConfig") ?: return false
        val field = config.javaClass.declaredFields.firstOrNull {
            it.name == "blurRadius" && it.type == Int::class.javaPrimitiveType
        }?.apply { isAccessible = true } ?: return false

        val current = field.getInt(config)
        if (current <= 0 || current > FluidCloudAppearanceRules.MAX_SANE_BLUR_RADIUS) return false

        val cached = originalBlurRadius.get(config)
        if (FluidCloudAppearanceRules.isIdentityBlur(percent)) {
            if (!FluidCloudAppearanceRules.isValidOriginalBlurRadius(cached)) return false
            if (cached == current) return false
            field.setInt(config, cached!!)
            return true
        }

        // Capture once: later calls see the scaled value, so the original must be remembered.
        val base = if (FluidCloudAppearanceRules.isValidOriginalBlurRadius(cached)) {
            cached!!
        } else {
            originalBlurRadius.put(config, current)
            current
        }

        val target = FluidCloudAppearanceRules.scaledBlurRadius(base, percent)
        if (target == current) return false
        field.setInt(config, target)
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
                        if (!enabled() || result == null) return@Hooker result
                        // C17 gates on the NOTIFICATION card type only (FluidCloudHook.java:1457).
                        val cardType = chain.getArg(0) as? String
                        if (cardType != null && cardType != CARD_NOTIFICATION) return@Hooker result
                        if (!isAllowedNormalNotifHighlightOwner(ownerView.get())) return@Hooker result
                        val onLockscreen = lockMixEngine.isLockscreenSurface(chain.getArg(1))
                        val cover = mediaCoverColor()
                        val tint = FluidCloudAppearanceRules.shouldTintLockNotification(
                            active = enabled(),
                            followsMedia = highlightFollowsMedia(),
                            onLockscreen = onLockscreen,
                            coverArgb = cover,
                        )
                        if (kind == "stroke") FluidCloudAodTranslucentHooker.normalStroke.put(result, true)
                        else FluidCloudAodTranslucentHooker.normalShadow.put(result, true)
                        runCatching { tintParams(result, kind, cover, tint) }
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

    /** C17 `isAllowedNormalNotifHighlightOwner` (`FluidCloudHook.java:5017-5035`). */
    private fun isAllowedNormalNotifHighlightOwner(view: View?): Boolean {
        if (view == null) return false
        val name = view.javaClass.name
        if (name.contains(CLS_MEDIA_CAROUSEL) || name.contains(CLS_CUSTOM_ROW) || name.contains("MediaContainer")) {
            return false
        }
        if (hasAncestorView(view, CLS_CUSTOM_ROW) == null && hasAncestorView(view, CLS_MEDIA_CAROUSEL) == null) {
            val parent = view.parent
            if (parent is View && parent.javaClass.name.contains(CLS_EXPANDABLE_ROW)) return true
            if (hasAncestorView(view, CLS_EXPANDABLE_ROW) != null) return true
        }
        return false
    }

    private fun hasAncestorView(view: View, simpleName: String): View? {
        var parent = view.parent
        while (parent is View) {
            if (parent.javaClass.name.contains(simpleName)) return parent
            parent = parent.parent
        }
        return null
    }

    /**
     * Applies the C17 rim tint (`FluidCloudHook.java:1301-1319`): stroke gets the near colour,
     * shadow the far one, and the stock white rim is written back when [allowTint] turns false.
     * Params that were never tinted are left untouched so media-owned recipes keep their colour.
     */
    private fun tintParams(params: Any, kind: String, cover: Int, allowTint: Boolean) {
        val previous = lastTint.get(params)
        if (!allowTint && previous == null) return
        val colors = if (allowTint) FluidCloudAppearanceRules.highlightColorsFromCover(cover) else null
        val argb = when {
            colors == null -> FluidCloudAppearanceRules.STOCK_HIGHLIGHT_ARGB
            kind == "stroke" -> colors.first
            else -> colors.second
        }
        val key = FluidCloudAppearanceRules.tintKey(argb, colors != null, kind == "shadow")
        if (previous == key) return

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
