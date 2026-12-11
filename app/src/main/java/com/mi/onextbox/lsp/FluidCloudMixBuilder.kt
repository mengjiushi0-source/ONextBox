package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.compat.ModernReflect as Reflect
import java.lang.reflect.Constructor

/**
 * Faithful Kotlin port of the C17 1.1.4 opacity mix rebuild.
 *
 * The reference module does NOT scale a single alpha: it recomputes two foreground colours from the
 * opacity and the AOD progress ([computeFgColors], a byte-for-byte port of
 * `FluidCloudHook.computeExpectedMixFgColorsForOpacity`), then rebuilds a `MixColorWithShader` /
 * `BlurMixSingleWithShader` / `BlurMixMultiWithShader` object through reflection
 * ([buildMix], a port of `FluidCloudHook.buildMixForOpacity` + `ensureMixCtors`) and returns it in
 * place of the platform mix. This mirrors that exactly so the rendered result matches 1.1.4 rather
 * than an alpha approximation.
 *
 * The reflected classes are `com.oplusos.systemui.common.blurability.*` — stable, non-obfuscated
 * names the reference module relies on directly.
 */
internal class FluidCloudMixBuilder(private val diagnose: (String, Throwable) -> Unit) {

    private class Ctors(val shader: Constructor<*>, val single: Constructor<*>, val multi: Constructor<*>?)

    private val lock = Any()
    private val cache = HashMap<Int, Any>()
    private val built = ArrayList<Any>(0x40)
    private var ctors: Ctors? = null

    // ------------------------------------------------------------- public

    /**
     * @param originalMix the object returned by the platform `getMixConfig` / `customCardPlatformMixConfig`
     * @param opacity 0..1, already divided by 100
     * @param aodProgress 0..1 AOD reveal progress (0 in the non-AOD case, which is the common path)
     * @param modified whether the knob actually changes the recipe; `false` keeps the native alpha (0xAE)
     * @param stripLockscreenMask whether `placeHolderColor` should be zeroed (`FluidCloudHook.java:4427-4432`)
     */
    fun buildMix(
        loader: ClassLoader,
        originalMix: Any?,
        opacity: Float,
        aodProgress: Float,
        modified: Boolean = true,
        stripLockscreenMask: Boolean = true,
    ): Any? {
        val colors = computeFgColors(opacity, aodProgress, modified, custom = true, fcColorEnabled = false, fcColor = 0)
        val c0 = colors[0]
        val c1 = colors[1]

        val isMulti = originalMix != null && originalMix.javaClass.name.contains("Multi")
        var mirrorScale = 1.0f
        var alphaWithBlurAmount = false
        var placeHolderColor = 0
        if (isMulti) {
            (readField(originalMix, "mirrorScale") as? Float)?.let { mirrorScale = it }
            alphaWithBlurAmount = (readField(originalMix, "alphaWithBlurAmount") as? Boolean) ?: false
            if (!stripLockscreenMask) {
                placeHolderColor = (readField(originalMix, "placeHolderColor") as? Int) ?: 0
            }
        }

        var hash = ((c0 * 31 + c1) * 31 + 2) * 31 + (if (isMulti) 1 else 0)
        if (isMulti) {
            hash = hash * 31 + java.lang.Float.floatToIntBits(mirrorScale)
            hash = hash * 31 + (if (alphaWithBlurAmount) 1 else 0)
            hash = hash * 31 + placeHolderColor
        }

        synchronized(lock) {
            cache[hash]?.let { return it }
            val ctor = ensureCtors(loader) ?: return null
            val shaderMain = ctor.shader.newInstance(1, c0, 2, c1)
            val shaderZero = ctor.shader.newInstance(0, 0, 0, 0)
            val mix = if (isMulti && ctor.multi != null) {
                ctor.multi.newInstance(shaderMain, shaderZero, mirrorScale, alphaWithBlurAmount, placeHolderColor)
            } else {
                ctor.single.newInstance(shaderMain)
            }
            if (cache.size >= 0x140) cache.clear()
            cache[hash] = mix
            built.add(mix)
            if (built.size >= 0x200) built.clear()
            return mix
        }
    }

    /** Identity check for a mix this builder produced, mirroring C17's `BUILT_MIX_SET` (`:122`). */
    fun isBuilt(mix: Any?): Boolean = mix != null && synchronized(lock) { built.any { it === mix } }

    // ------------------------------------------------------- colour math

    /** Port of `FluidCloudHook.computeExpectedMixFgColorsForOpacity`. Returns [color0, color1]. */
    fun computeFgColors(
        opacity: Float,
        progressRaw: Float,
        modified: Boolean,
        custom: Boolean,
        fcColorEnabled: Boolean,
        fcColor: Int,
    ): IntArray {
        val progress = easeAodProgress(progressRaw)
        val useCustom = modified && custom && fcColorEnabled
        val one = 1.0f

        var v2 = 0x1a1a1f // c0 rgb source
        var p0 = 0        // c1 rgb source
        var v3: Int       // c0 alpha
        var p3f = one     // multiplier for the shadow factor

        if (modified) {
            if (useCustom) {
                val alphaScale = colorAlphaScale(fcColor)
                v2 = 0xffffff and fcColor
                v3 = clampAlpha(java.lang.Math.round(235.0f * opacity * alphaScale))
                val r = (fcColor shr 16) and 0xff
                val g = (fcColor shr 8) and 0xff
                val b = fcColor and 0xff
                val rr = clampAlpha(java.lang.Math.round(((r * 0.45f + 140.25f) - 179.0f) * alphaScale + 179.0f))
                val gg = clampAlpha(java.lang.Math.round(((g * 0.45f + 140.25f) - 179.0f) * alphaScale + 179.0f))
                val bb = clampAlpha(java.lang.Math.round(((b * 0.45f + 140.25f) - 179.0f) * alphaScale + 179.0f))
                p0 = (rr shl 16) or (gg shl 8) or bb
                p3f = alphaScale
            } else {
                v3 = clampAlpha(java.lang.Math.round(174.0f * opacity))
                p0 = 0xb3b3b3
                p3f = one
            }
        } else {
            v3 = 0xae
            p0 = 0xb3b3b3
            p3f = one
        }

        // goto_2: blend toward 0x3D per channel and toward 0x88 for the alpha as progress rises.
        var c0rgb = v2
        var alphaOut = v3
        if (progress > 0.001f) {
            val r = (v2 shr 16) and 0xff
            val g = (v2 shr 8) and 0xff
            val b = v2 and 0xff
            val rr = clampAlpha(java.lang.Math.round(r + (0x3d - r) * progress))
            val gg = clampAlpha(java.lang.Math.round(g + (0x3d - g) * progress))
            val bb = clampAlpha(java.lang.Math.round(b + (0x3d - b) * progress))
            c0rgb = (rr shl 16) or (gg shl 8) or bb
            alphaOut = clampAlpha(java.lang.Math.round(v3 + (0x88 - v3) * progress))
        }
        val color0 = (alphaOut shl 24) or c0rgb

        val shadowFactor = if (useCustom) (one - clamp01(opacity * p3f)) else one
        val shadowAlpha = clampAlpha(java.lang.Math.round((one - progress) * 77.0f * shadowFactor))
        val color1 = if (shadowAlpha > 0) (shadowAlpha shl 24) or p0 else 0
        return intArrayOf(color0, color1)
    }

    /** C17 `FluidCloudHook.easeAodProgress` (`:801-810`) with `sVisualAodControlled = false`. */
    fun easedAodProgress(raw: Float): Float = easeAodProgress(raw)

    private fun easeAodProgress(raw: Float): Float {
        val p = clamp01(raw)
        if (p <= 0.001f) return 0f
        if (p >= 0.999f) return 1f
        // sVisualAodControlled is false on the paths this rebuild serves (no custom AOD animator).
        return Math.pow(p.toDouble(), 1.45).toFloat()
    }

    private fun clamp01(f: Float): Float = Math.max(0f, Math.min(1f, f))

    private fun clampAlpha(i: Int): Int = if (i < 0) 0 else if (i > 255) 255 else i

    private fun colorAlphaScale(argb: Int): Float = ((argb ushr 24) and 255) / 255.0f

    // ----------------------------------------------------------- reflection

    private fun ensureCtors(loader: ClassLoader): Ctors? {
        ctors?.let { return it }
        return try {
            val shaderCls = Reflect.findClassIfExists(MIX_COLOR_WITH_SHADER, loader)
                ?: throw IllegalStateException("Missing $MIX_COLOR_WITH_SHADER")
            val singleCls = Reflect.findClassIfExists(MIX_SINGLE, loader)
                ?: throw IllegalStateException("Missing $MIX_SINGLE")
            val multiCls = Reflect.findClassIfExists(MIX_MULTI, loader)
            val shader = shaderCls.getDeclaredConstructor(
                Integer.TYPE, Integer.TYPE, Integer.TYPE, Integer.TYPE,
            ).apply { isAccessible = true }
            val single = singleCls.getDeclaredConstructor(shaderCls).apply { isAccessible = true }
            val multi = multiCls?.getDeclaredConstructor(
                shaderCls, shaderCls, java.lang.Float.TYPE, java.lang.Boolean.TYPE, Integer.TYPE,
            )?.apply { isAccessible = true }
            Ctors(shader, single, multi).also { ctors = it }
        } catch (error: Throwable) {
            diagnose("Fluid Cloud mix constructors unavailable", error)
            null
        }
    }

    /** Whitespace/constructor parameter helper for callers that only need the colours. */
    @Suppress("unused")
    fun isAvailable(loader: ClassLoader): Boolean = ensureCtors(loader) != null

    private fun readField(target: Any, name: String): Any? = runCatching {
        Reflect.getObjectField(target, name)
    }.getOrNull()

    private companion object {
        const val MIX_COLOR_WITH_SHADER = "com.oplusos.systemui.common.blurability.MixColorWithShader"
        const val MIX_SINGLE = "com.oplusos.systemui.common.blurability.BlurMixConfig\$BlurMixSingleWithShader"
        const val MIX_MULTI = "com.oplusos.systemui.common.blurability.BlurMixConfig\$BlurMixMultiWithShader"
    }
}
