package com.mi.onextbox.lsp

/**
 * Pure rules for the Fluid Cloud appearance tuning knobs (opacity / blur / highlight).
 *
 * No reflection and no side effects, so the arithmetic can be unit tested.
 * Default values mirror the reference module's shipped defaults; see
 * `docs/FluidCloudAppearance_接入说明.md` for the origin of each number.
 *
 * Opacity is split into three tiers because the reference module patches three different native
 * views (expanded island card / lock screen fluid cloud / music lock screen backdrop). The tier is
 * resolved per blur proxy, see [classify].
 */
internal object FluidCloudAppearanceRules {

    // ---- ranges and defaults --------------------------------------------
    const val MIN_OPACITY = 0
    const val MAX_OPACITY = 100
    const val DEF_OPACITY_LOCKSCREEN = 100
    const val DEF_OPACITY_IMMERSIVE = 100

    /** The expanded island card is intentionally more translucent than a lock screen row. */
    const val DEF_OPACITY_ISLAND = 45

    const val MIN_BLUR = 0
    const val MAX_BLUR = 300
    const val DEF_BLUR = 100

    /** Native blur radii stay well below this; anything above is a mis-read, not a valid value. */
    const val MAX_SANE_BLUR_RADIUS = 2000

    const val MIN_ALPHA = 0
    const val MAX_ALPHA = 255

    enum class Surface { ISLAND, LOCKSCREEN, IMMERSIVE }

    fun clampOpacity(value: Int): Int = value.coerceIn(MIN_OPACITY, MAX_OPACITY)

    fun clampBlur(value: Int): Int = value.coerceIn(MIN_BLUR, MAX_BLUR)

    fun opacityScale(value: Int): Float = clampOpacity(value) / 100f

    fun blurScale(value: Int): Float = clampBlur(value) / 100f

    fun isIdentityOpacity(value: Int): Boolean = clampOpacity(value) == MAX_OPACITY

    fun isIdentityBlur(value: Int): Boolean = clampBlur(value) == DEF_BLUR

    fun defaultOpacity(surface: Surface): Int = when (surface) {
        Surface.ISLAND -> DEF_OPACITY_ISLAND
        Surface.LOCKSCREEN -> DEF_OPACITY_LOCKSCREEN
        Surface.IMMERSIVE -> DEF_OPACITY_IMMERSIVE
    }

    /** True when neither knob would change anything for this surface. */
    fun isIdentityTuning(opacityPercent: Int, blurPercent: Int): Boolean =
        isIdentityOpacity(opacityPercent) && isIdentityBlur(blurPercent)

    /**
     * Resolves which opacity tier a blur proxy belongs to.
     *
     * The blur mode name is the reliable hint when present; the view class name is the fallback.
     * Unknown targets fall back to [Surface.ISLAND] (the expanded card), which is also the tier
     * that is safe to be more translucent. Callers log the resolved pair once so the table can be
     * corrected per ROM without guessing.
     */
    fun classify(viewClassName: String?, modeName: String?): Surface {
        val mode = modeName?.uppercase().orEmpty()
        val view = viewClassName.orEmpty()
        return when {
            mode.contains("IMMERSIVE") || mode.contains("MEDIA") -> Surface.IMMERSIVE
            mode.contains("KEYGUARD") || mode.contains("LOCK") -> Surface.LOCKSCREEN
            view.contains("capsule", ignoreCase = true) -> Surface.LOCKSCREEN
            view.contains("immersive", ignoreCase = true) ||
                view.contains("media", ignoreCase = true) -> Surface.IMMERSIVE
            else -> Surface.ISLAND
        }
    }

    /**
     * Scales a captured original blur radius. Returns [original] unchanged when the knob is at
     * 100% so callers can skip the reflective write entirely.
     */
    fun scaledBlurRadius(original: Int, percent: Int): Int {
        if (original <= 0 || original > MAX_SANE_BLUR_RADIUS) return original
        if (isIdentityBlur(percent)) return original
        return (original * blurScale(percent)).toInt().coerceIn(0, MAX_SANE_BLUR_RADIUS)
    }

    /** True only when the stored radius looks like a real captured value rather than a placeholder. */
    fun isValidOriginalBlurRadius(value: Int?): Boolean =
        value != null && value > 0 && value <= MAX_SANE_BLUR_RADIUS

    /**
     * Scales an alpha byte, keeping hue and saturation untouched.
     *
     * Always recomputed from the captured original alpha, so repeated calls converge instead of
     * compounding (the native mix colour object is cached and reused by SystemUI).
     */
    fun scaledAlpha(originalAlpha: Int, percent: Int): Int {
        val alpha = originalAlpha.coerceIn(MIN_ALPHA, MAX_ALPHA)
        if (isIdentityOpacity(percent)) return alpha
        return (alpha * opacityScale(percent)).toInt().coerceIn(MIN_ALPHA, MAX_ALPHA)
    }

    fun repackAlpha(packedArgb: Int, alpha: Int): Int =
        (alpha.coerceIn(MIN_ALPHA, MAX_ALPHA) shl 24) or (packedArgb and 0xFFFFFF)

    fun alphaOf(packedArgb: Int): Int = (packedArgb ushr 24) and 0xFF

    /** Alpha the reference module falls back to when the observed island colour is fully transparent. */
    const val DEFAULT_ISLAND_ALPHA = 174

    /** The fixed dark RGB the reference module forces onto the island backdrop (0x1A1A1F). */
    const val ISLAND_DARK_RGB = 0x1a1a1f

    /**
     * Island backdrop colour: forces the fixed dark RGB (`0x1A1A1F`) and scales only the alpha.
     *
     * Port of the reference `computeDirectBbdColorArgb`'s non-custom branch verbatim, so the island
     * matches C17 1.1.4 exactly rather than preserving the native RGB.
     */
    fun islandColor(base: Int, percent: Int): Int {
        val scaled = if (isIdentityOpacity(percent)) {
            alphaOf(base).let { if (it <= 0) DEFAULT_ISLAND_ALPHA else it }
        } else {
            ((DEFAULT_ISLAND_ALPHA * opacityScale(percent)).toInt()).coerceIn(MIN_ALPHA, MAX_ALPHA)
        }
        return (scaled shl 24) or ISLAND_DARK_RGB
    }

    /**
     * Tier-1 stable simple class names the ColorOS fluid cloud card views keep even after OPPO
     * moves their package into the `plugins.r8.` namespace (the 1.1.4 resolver's tier-1). Matching
     * on the simple name instead of the full name is what keeps the island filter alive across a
     * `seedling.card.` -> `r8.` move, which is exactly where the reference module 1.1.3 broke.
     */
    private val ISLAND_CARD_SIMPLE_NAMES = setOf(
        "CardView", "CardContainer", "CardBackgroundView", "CardGradientOverlayView", "InstantContainer",
    )

    fun isIslandCardName(simpleName: String): Boolean = simpleName in ISLAND_CARD_SIMPLE_NAMES

    /**
     * Packs "follows media" and "night" into the colour's high bits so a single int works as a
     * cache key. Mirrors the reference implementation's trick: one comparison instead of three.
     */
    fun tintKey(argb: Int, followsMedia: Boolean, night: Boolean): Int =
        (if (followsMedia) 1 shl 31 else 0) xor (if (night) 0x40000000 else 0) xor (argb and 0xFFFFFF)

    /**
     * Derives the stroke (near) and shadow (far) accent colours from a media cover colour.
     *
     * A near-grey cover is rejected on purpose: tinting a shadow that has no chroma produces a
     * muddy edge, which reads worse than the stock white rim.
     *
     * @return pair of ARGB colours, or null when the cover colour is unusable.
     */
    fun highlightColorsFromCover(argb: Int): Pair<Int, Int>? {
        val rgb = argb and 0xFFFFFF
        if (rgb == 0) return null
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(rgb or 0xFF000000.toInt(), hsv)
        val saturation = hsv[1]
        if (saturation < 0.08f) return null
        val stroke = android.graphics.Color.HSVToColor(
            floatArrayOf(hsv[0], (saturation * 0.9f).coerceIn(0.38f, 0.55f), 1.0f)
        )
        val shadow = android.graphics.Color.HSVToColor(
            floatArrayOf(hsv[0], (saturation * 1.25f).coerceIn(0.58f, 0.88f), 1.0f)
        )
        return stroke to shadow
    }

    /** Stock rim colour the reference module restores when the tint is switched off. */
    const val STOCK_HIGHLIGHT_ARGB = -1 // 0xFFFFFFFF
}
