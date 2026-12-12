package com.mi.onextbox.lsp

/**
 * Pure rules for the Fluid Cloud appearance tuning knobs (opacity / blur / highlight).
 *
 * No reflection and no side effects, so the arithmetic can be unit tested.
 * Clean-room rewrite referencing C17 `ConfigStore.java` (`:9-82,109-144,1246-1363`) and
 * `DynamicIslandHook.java` (`:1924-1952,2406-2423,4127-4219`).
 *
 * Opacity is split into three tiers because the reference module patches three different native
 * views (expanded island card / lock screen fluid cloud / music lock screen backdrop).
 */
internal object FluidCloudAppearanceRules {

    // ---- ranges and defaults --------------------------------------------
    const val MIN_OPACITY = 0
    const val MAX_OPACITY = 100
    const val DEF_OPACITY_LOCKSCREEN = 100
    const val DEF_OPACITY_IMMERSIVE = 100

    /** The expanded island card is intentionally more translucent than a lock screen row. */
    const val DEF_OPACITY_ISLAND = 45

    /** C17 `ConfigStore.java:835-836` defaults `fc_remove_island_mask` to `true`. */
    const val DEF_REMOVE_ISLAND_MASK = true

    /** C17 `ConfigStore.java:60,834-836` defaults `fc_match_card` (remove lockscreen mask) to `true`. */
    const val DEF_REMOVE_LOCKSCREEN_MASK = true

    /**
     * C17 `ConfigStore.java:69,841,1445` (`fc_remove_shade_mask`), defaulted to `true` per user
     * preference to match island & lockscreen mask toggles.
     */
    const val DEF_REMOVE_SHADE_MASK = true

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

    fun clamp01(value: Float): Float = value.coerceIn(0f, 1f)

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

    /** C17 `ConfigStore.isFcIslandStockAppearance` (`:1574-1577`) subset for opacity + mask. */
    fun isIslandStockAppearance(opacityPercent: Int, removeIslandMask: Boolean): Boolean =
        isIdentityOpacity(opacityPercent) && !removeIslandMask

    /** C17 `ConfigStore.isFcLockNonColorModifiedInternal` (`:1560-1562`) subset for opacity + lock mask. */
    fun isLockscreenStockAppearance(opacityPercent: Int, removeLockscreenMask: Boolean): Boolean =
        isIdentityOpacity(opacityPercent) && !removeLockscreenMask

    /** C17 1.1.4 `DynamicIslandHook.shouldStripTopCardContentBg` (`:6157-6162`). */
    fun shouldStripTopCardContentBg(
        enabled: Boolean,
        opacityPercent: Int,
        removeIslandMask: Boolean,
    ): Boolean = enabled && (!isIdentityOpacity(opacityPercent) || removeIslandMask)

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

    /** C17 `DynamicIslandHook.applyTintToBlurParam` (`:4213-4219` / 1.1.4 bytecode) mix RGB & alpha scale. */
    const val ISLAND_MIX_R = 0.10f
    const val ISLAND_MIX_G = 0.10f
    const val ISLAND_MIX_B = 0.12f
    const val ISLAND_MIX_ALPHA_SCALE = 0.68f
    const val DEFAULT_BLUR_BLEND_MODE = 4

    fun defaultIslandOrigBlendColor(): FloatArray = floatArrayOf(0.702f, 0.702f, 0.702f, 0.302f)

    fun defaultIslandOrigMixColor(): FloatArray = floatArrayOf(0.149f, 0.149f, 0.149f, 0.702f)

    /** C17 `DynamicIslandHook.applyTintToBlurParam` non-custom `mMixColor` [r, g, b, a]. */
    fun islandBlurParamMixColor(opacityPercent: Int): FloatArray = floatArrayOf(
        ISLAND_MIX_R,
        ISLAND_MIX_G,
        ISLAND_MIX_B,
        (opacityScale(opacityPercent) * ISLAND_MIX_ALPHA_SCALE).coerceIn(0f, 1f),
    )

    /**
     * Direct `BackgroundBlurDrawable` fallback island colour: forces `0x1A1A1F` and scales the
     * observed original alpha (falling back to 174 if non-positive) with `Math.round`.
     * Reference: C17 `DynamicIslandHook.computeDirectBbdColorArgb` (`:2406-2423`).
     */
    fun islandColor(base: Int, percent: Int): Int {
        val origAlpha = alphaOf(base).let { if (it <= 0) DEFAULT_ISLAND_ALPHA else it }
        val scaled = kotlin.math.round(origAlpha * opacityScale(percent)).toInt()
            .coerceIn(MIN_ALPHA, MAX_ALPHA)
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
     * Lockscreen, capsule, and media carousel views excluded from island backdrop tinting.
     * Reference: C17 `DynamicIslandHook.isInsideExcludedLockOrCapsuleView` (`:1924-1934`).
     */
    fun isExcludedIslandAncestorName(className: String): Boolean =
        className.contains(".CapsuleContainer") ||
            className.contains(".CapsuleItemView") ||
            className.contains(".CapsuleEarView") ||
            className.contains(".OplusCustomRow") ||
            className.contains(".ExpandableNotificationRow") ||
            className.contains(".OplusMediaCarouselView") ||
            className.contains("KeyguardBottomArea") ||
            className.contains("KeyguardStyle") ||
            className.contains("KeyguardWidget") ||
            className.startsWith("com.oplus.systemui.keyguard.") ||
            className.startsWith("com.oplus.keyguard.")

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

    /**
     * C17 `immersive_fp` default (`ConfigStore.java:1241`): on. The immersive card is supposed to
     * keep the under-display fingerprint usable, so this ships enabled.
     */
    const val DEF_IMMERSIVE_FP = true

    /** C17 `hideFpOnCapsule` default (`ConfigStore.java:753`): on. */
    const val DEF_HIDE_FP_ON_CAPSULE = true

    /** C17 `aod_notif_translucent` default (`ConfigStore.java:754`): off. */
    const val DEF_AOD_NOTIF_TRANSLUCENT = false

    /**
     * C17 rim gate (`FluidCloudHook.java:1330-1332`, `:1461`, `:1502`): the notification rim only
     * follows the media cover while tuning is on, on the lock screen/shade surface, and a usable
     * cover colour exists. Kept here so the same decision is unit-tested.
     */
    fun shouldTintLockNotification(
        active: Boolean,
        followsMedia: Boolean,
        onLockscreen: Boolean,
        coverArgb: Int,
    ): Boolean = active && followsMedia && onLockscreen && (coverArgb and 0xFFFFFF) != 0

    // ---- B2 lock screen gate + mix comparison ----------------------------
    //
    // Clean-room rewrite of C17 `FluidCloudHook.java`:
    //  - `isCustomOnLockscreen` (`:4250-4308`) and `isShadeBlurMode` (`:4340-4358`)
    //  - `argbNearEqual` (`:2529-2539`) and `isMixMatchingExpected` (`:2541-2565`)

    /** AOSP `StatusBarState`: SHADE=0, KEYGUARD=1, SHADE_LOCKED=2; -1 means "not resolved yet". */
    const val STATE_UNKNOWN = -1
    const val STATE_KEYGUARD = 1
    const val STATE_SHADE_LOCKED = 2

    /** C17 `FluidCloudHook.isShadeBlurMode` (`:4351`) name prefixes. */
    private val SHADE_MODE_PREFIXES = listOf("SHADE", "NO_BLUR", "HEADS_UP")

    /** C17 `FluidCloudHook.isShadeBlurMode` (`:4350-4355`): enum name half of the check. */
    fun isShadeBlurModeName(name: String?): Boolean {
        val value = name ?: return false
        return SHADE_MODE_PREFIXES.any { value.startsWith(it) }
    }

    /** C17 `FluidCloudHook.isCustomOnLockscreen` (`:4291`): only keyguard / shade-locked / unknown pass. */
    fun isLockscreenState(state: Int): Boolean =
        state == STATE_UNKNOWN || state == STATE_KEYGUARD || state == STATE_SHADE_LOCKED

    // ---- B3 immersive music lock screen opacity --------------------------

    const val IMMERSIVE_LOW = 0.01f
    const val IMMERSIVE_HIGH = 0.99f
    const val IMM_BUCKET_NORMAL = 0
    const val IMM_BUCKET_FADE = 1
    const val IMM_BUCKET_SETTLED = 2

    /** C17 `FluidCloudHook.resolveImmBucket` (`:212-217`). */
    fun immersiveBucket(progress: Float): Int = when {
        progress >= IMMERSIVE_HIGH -> IMM_BUCKET_SETTLED
        progress > IMMERSIVE_LOW -> IMM_BUCKET_FADE
        else -> IMM_BUCKET_NORMAL
    }

    /** C17 `ConfigStore.isFcImmersiveOpacityModified` (`:1340-1343`) subset for opacity. */
    fun isImmersiveOpacityModified(immersiveOpacityPercent: Int): Boolean =
        !isIdentityOpacity(immersiveOpacityPercent)

    /** Resolves which lock-surface opacity knob owns a custom row at [immersiveProgress]. */
    fun effectiveLockOpacity(
        lockscreenOpacity: Int,
        immersiveOpacity: Int,
        immersiveProgress: Float,
    ): Int = if (immersiveBucket(immersiveProgress) == IMM_BUCKET_SETTLED) {
        clampOpacity(immersiveOpacity)
    } else {
        clampOpacity(lockscreenOpacity)
    }

    /** C17 `FluidCloudHook.syncCustomRowLockMix` / `hasCustomMixDrifted` (`:2585-2586`) gate. */
    fun isLockRowModified(
        lockscreenOpacity: Int,
        immersiveOpacity: Int,
        removeLockscreenMask: Boolean,
        immersiveProgress: Float,
    ): Boolean {
        val lockMod = !isLockscreenStockAppearance(lockscreenOpacity, removeLockscreenMask)
        return if (immersiveBucket(immersiveProgress) == IMM_BUCKET_SETTLED) {
            lockMod || isImmersiveOpacityModified(immersiveOpacity)
        } else {
            lockMod
        }
    }

    /** C17 `FluidCloudHook.argbNearEqual` (`:2529-2539`). */
    fun argbNearEqual(a: Int, b: Int, tolerance: Int): Boolean {
        if (a == b) return true
        val alphaA = alphaOf(a)
        val alphaB = alphaOf(b)
        if (alphaA == 0 && alphaB == 0) return true
        return kotlin.math.abs(alphaA - alphaB) <= tolerance &&
            kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) <= tolerance &&
            kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) <= tolerance &&
            kotlin.math.abs((a and 0xFF) - (b and 0xFF)) <= tolerance
    }

    /** Foreground shader modes C17 rebuilds for the custom card (`FluidCloudHook.java:4450`). */
    const val MIX_FG_TOP_MODE = 1
    const val MIX_FG_BOTTOM_MODE = 2
    const val MIX_COLOR_TOLERANCE = 2

    /** C17 `FluidCloudHook.isMixMatchingExpected` (`:2551-2554`) foreground half. */
    fun matchesExpectedForeground(
        topMode: Int,
        bottomMode: Int,
        topLayerColor: Int,
        bottomLayerColor: Int,
        expectedTop: Int,
        expectedBottom: Int,
    ): Boolean = topMode == MIX_FG_TOP_MODE &&
        bottomMode == MIX_FG_BOTTOM_MODE &&
        argbNearEqual(topLayerColor, expectedTop, MIX_COLOR_TOLERANCE) &&
        argbNearEqual(bottomLayerColor, expectedBottom, MIX_COLOR_TOLERANCE)

    /** C17 `FluidCloudHook.isMixMatchingExpected` (`:2556-2563`) background half. */
    fun isTransparentBackgroundLayer(color: Int): Boolean = alphaOf(color) == 0

    /**
     * C17 `FluidCloudHook.shouldStripCustomRowMask` (`:4311-4319`): lockscreen and shade each obey
     * their own independent toggle.
     */
    fun shouldStripCustomRowMask(
        active: Boolean,
        onLockscreen: Boolean,
        removeLockscreenMask: Boolean,
        removeShadeMask: Boolean,
    ): Boolean = active && (if (onLockscreen) removeLockscreenMask else removeShadeMask)

    /** Per-row state key so an unchanged knob never re-runs the reflective comparison. */
    fun lockStateKey(
        opacityPercent: Int,
        aodProgress: Float,
        removeLockscreenMask: Boolean = DEF_REMOVE_LOCKSCREEN_MASK,
        removeShadeMask: Boolean = DEF_REMOVE_SHADE_MASK,
        immersiveOpacityPercent: Int = DEF_OPACITY_IMMERSIVE,
        immersiveProgress: Float = 0f,
        onLockscreen: Boolean = true,
    ): Long =
        (if (onLockscreen) 1L shl 40 else 0L) or
            ((immersiveBucket(immersiveProgress).toLong() and 3L) shl 38) or
            (clampOpacity(immersiveOpacityPercent).toLong() shl 31) or
            (if (removeShadeMask) 1L shl 18 else 0L) or
            (if (removeLockscreenMask) 1L shl 17 else 0L) or
            (clampOpacity(opacityPercent).toLong() shl 9) or
            Math.round(clamp01(aodProgress) * 255f).toLong()

    /** Per-row mask sync key so repeated draw passes skip redundant MetaBall writes. */
    fun lockMaskKey(
        active: Boolean,
        onLockscreen: Boolean,
        removeLockscreenMask: Boolean,
        removeShadeMask: Boolean = DEF_REMOVE_SHADE_MASK,
    ): Int =
        (if (active) 8 else 0) or
            (if (onLockscreen) 4 else 0) or
            (if (removeLockscreenMask) 2 else 0) or
            (if (removeShadeMask) 1 else 0)
}
