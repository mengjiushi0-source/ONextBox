package com.mi.onextbox.lsp

import com.mi.onextbox.lsp.FluidCloudAppearanceRules.Surface
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FluidCloudAppearanceRulesTest {

    @Test
    fun islandDefaultsAndClampingMatchC17() {
        assertEquals(45, FluidCloudAppearanceRules.defaultOpacity(Surface.ISLAND))
        assertTrue(FluidCloudAppearanceRules.DEF_REMOVE_ISLAND_MASK)
        assertEquals(0, FluidCloudAppearanceRules.clampOpacity(-10))
        assertEquals(100, FluidCloudAppearanceRules.clampOpacity(150))
        assertTrue(FluidCloudAppearanceRules.isIdentityOpacity(100))
        assertFalse(FluidCloudAppearanceRules.isIdentityOpacity(45))
        assertTrue(FluidCloudAppearanceRules.isIslandStockAppearance(100, false))
        assertFalse(FluidCloudAppearanceRules.isIslandStockAppearance(100, true))
        assertFalse(FluidCloudAppearanceRules.isIslandStockAppearance(45, false))
        assertFalse(FluidCloudAppearanceRules.shouldStripTopCardContentBg(false, 30, true))
        assertFalse(FluidCloudAppearanceRules.shouldStripTopCardContentBg(true, 100, false))
        assertTrue(FluidCloudAppearanceRules.shouldStripTopCardContentBg(true, 100, true))
        assertTrue(FluidCloudAppearanceRules.shouldStripTopCardContentBg(true, 30, false))
    }

    @Test
    fun islandBlurParamMixColorMatchesC17ApplyTintToBlurParam() {
        assertArrayEquals(
            floatArrayOf(0.10f, 0.10f, 0.12f, 0.0f),
            FluidCloudAppearanceRules.islandBlurParamMixColor(0),
            1e-6f,
        )
        assertArrayEquals(
            floatArrayOf(0.10f, 0.10f, 0.12f, 0.306f),
            FluidCloudAppearanceRules.islandBlurParamMixColor(45),
            1e-6f,
        )
        assertArrayEquals(
            floatArrayOf(0.10f, 0.10f, 0.12f, 0.68f),
            FluidCloudAppearanceRules.islandBlurParamMixColor(100),
            1e-6f,
        )
    }

    @Test
    fun islandDirectBbdColorScalesObservedAlphaAndPreserves100Percent() {
        // Explicit non-zero alpha scales with Math.round and forces 0x1A1A1F RGB.
        val scaledHalf = FluidCloudAppearanceRules.islandColor(0xC8112233.toInt(), 50)
        assertEquals((100 shl 24) or 0x1a1a1f, scaledHalf)

        // Zero alpha falls back to DEFAULT_ISLAND_ALPHA (174).
        val zeroBaseAt30 = FluidCloudAppearanceRules.islandColor(0x00112233, 30)
        // round(174 * 0.30) = round(52.2) = 52
        assertEquals((52 shl 24) or 0x1a1a1f, zeroBaseAt30)

        // 100% preserves original non-zero alpha (with dark RGB matching C17).
        assertEquals((0xC8 shl 24) or 0x1a1a1f, FluidCloudAppearanceRules.islandColor(0xC8112233.toInt(), 100))
        assertEquals((174 shl 24) or 0x1a1a1f, FluidCloudAppearanceRules.islandColor(0, 100))
    }

    @Test
    fun excludedAncestorsRejectCapsulesLockscreenAndCustomRows() {
        assertTrue(FluidCloudAppearanceRules.isExcludedIslandAncestorName("com.oplus.systemui.plugins.seedling.capsule.CapsuleContainer"))
        assertTrue(FluidCloudAppearanceRules.isExcludedIslandAncestorName("com.oplus.systemui.statusbar.notification.customcard.OplusCustomRow"))
        assertTrue(FluidCloudAppearanceRules.isExcludedIslandAncestorName("com.android.systemui.statusbar.notification.row.ExpandableNotificationRow"))
        assertTrue(FluidCloudAppearanceRules.isExcludedIslandAncestorName("com.oplus.systemui.keyguard.KeyguardView"))
        assertFalse(FluidCloudAppearanceRules.isExcludedIslandAncestorName("com.oplus.systemui.plugins.seedling.card.ui.view.CardBackgroundView"))
    }

    @Test
    fun lockscreenGateMatchesC17StateAndShadeRules() {
        // C17 FluidCloudHook.isCustomOnLockscreen (:4291): -1 unknown, 1 keyguard, 2 shade-locked.
        assertTrue(FluidCloudAppearanceRules.isLockscreenState(FluidCloudAppearanceRules.STATE_UNKNOWN))
        assertTrue(FluidCloudAppearanceRules.isLockscreenState(FluidCloudAppearanceRules.STATE_KEYGUARD))
        assertTrue(FluidCloudAppearanceRules.isLockscreenState(FluidCloudAppearanceRules.STATE_SHADE_LOCKED))
        // 0 == SHADE: the notification shade must stay native.
        assertFalse(FluidCloudAppearanceRules.isLockscreenState(0))
        assertFalse(FluidCloudAppearanceRules.isLockscreenState(3))

        // C17 FluidCloudHook.isShadeBlurMode (:4351) name prefixes.
        assertTrue(FluidCloudAppearanceRules.isShadeBlurModeName("SHADE_LIGHT"))
        assertTrue(FluidCloudAppearanceRules.isShadeBlurModeName("SHADE_DARK"))
        assertTrue(FluidCloudAppearanceRules.isShadeBlurModeName("NO_BLUR_DARK"))
        assertTrue(FluidCloudAppearanceRules.isShadeBlurModeName("HEADS_UP_MATERIAL_DARK"))
        assertFalse(FluidCloudAppearanceRules.isShadeBlurModeName("WALLPAPER_A"))
        assertFalse(FluidCloudAppearanceRules.isShadeBlurModeName("WALLPAPER_B"))
        assertFalse(FluidCloudAppearanceRules.isShadeBlurModeName(null))
    }

    @Test
    fun mixComparisonUsesC17NearEqualTolerance() {
        // C17 FluidCloudHook.argbNearEqual (:2529-2539): alpha 0 on both sides is equal.
        assertTrue(FluidCloudAppearanceRules.argbNearEqual(0x00112233, 0x00445566, 2))
        assertTrue(FluidCloudAppearanceRules.argbNearEqual(0xFF1A1A1F.toInt(), 0xFF1B1A20.toInt(), 2))
        // A 4-step channel gap exceeds the reference tolerance of 2.
        assertFalse(FluidCloudAppearanceRules.argbNearEqual(0xFF1A1A1F.toInt(), 0xFF1E1A1F.toInt(), 2))
        // Different alpha beyond tolerance must not match.
        assertFalse(FluidCloudAppearanceRules.argbNearEqual(0x801A1A1F.toInt(), 0xFF1A1A1F.toInt(), 2))

        // C17 isMixMatchingExpected (:2551-2554): foreground modes are fixed at 1 / 2.
        assertTrue(
            FluidCloudAppearanceRules.matchesExpectedForeground(
                1, 2, 0xFF1A1A1F.toInt(), 0xFFB3B3B3.toInt(), 0xFF1A1A1F.toInt(), 0xFFB3B3B3.toInt(),
            ),
        )
        assertFalse(
            FluidCloudAppearanceRules.matchesExpectedForeground(
                0, 2, 0xFF1A1A1F.toInt(), 0xFFB3B3B3.toInt(), 0xFF1A1A1F.toInt(), 0xFFB3B3B3.toInt(),
            ),
        )
        // C17 isMixMatchingExpected (:2556-2563): background must stay fully transparent.
        assertTrue(FluidCloudAppearanceRules.isTransparentBackgroundLayer(0x00112233))
        assertFalse(FluidCloudAppearanceRules.isTransparentBackgroundLayer(0xFF112233.toInt()))
    }

    @Test
    fun lockStateKeySeparatesOpacityAndAodProgress() {
        val flat = FluidCloudAppearanceRules.lockStateKey(100, 0f)
        val dim = FluidCloudAppearanceRules.lockStateKey(50, 0f)
        val aod = FluidCloudAppearanceRules.lockStateKey(100, 1f)
        val unmasked = FluidCloudAppearanceRules.lockStateKey(100, 0f, removeLockscreenMask = false)
        val shadeKept = FluidCloudAppearanceRules.lockStateKey(100, 0f, removeShadeMask = false)
        val immDim = FluidCloudAppearanceRules.lockStateKey(100, 0f, immersiveOpacityPercent = 25)
        val immSettled = FluidCloudAppearanceRules.lockStateKey(100, 0f, immersiveProgress = 1f)
        val shadeSurface = FluidCloudAppearanceRules.lockStateKey(100, 0f, onLockscreen = false)
        assertTrue(flat != dim)
        assertTrue(flat != aod)
        assertTrue(flat != unmasked)
        assertTrue(flat != shadeKept)
        assertTrue(flat != immDim)
        assertTrue(flat != immSettled)
        assertTrue(flat != shadeSurface)
        // The same inputs must produce the same key so the per-row cache can short-circuit.
        assertEquals(flat, FluidCloudAppearanceRules.lockStateKey(100, 0f))
    }

    @Test
    fun immersiveOpacityRulesMatchC17() {
        assertEquals(FluidCloudAppearanceRules.IMM_BUCKET_NORMAL, FluidCloudAppearanceRules.immersiveBucket(0f))
        assertEquals(FluidCloudAppearanceRules.IMM_BUCKET_NORMAL, FluidCloudAppearanceRules.immersiveBucket(0.01f))
        assertEquals(FluidCloudAppearanceRules.IMM_BUCKET_FADE, FluidCloudAppearanceRules.immersiveBucket(0.5f))
        assertEquals(FluidCloudAppearanceRules.IMM_BUCKET_SETTLED, FluidCloudAppearanceRules.immersiveBucket(0.99f))
        assertEquals(FluidCloudAppearanceRules.IMM_BUCKET_SETTLED, FluidCloudAppearanceRules.immersiveBucket(1f))

        // Normal lock row follows lockscreenOpacity; settled immersive row follows immersiveOpacity.
        assertEquals(15, FluidCloudAppearanceRules.effectiveLockOpacity(15, 80, 0f))
        assertEquals(80, FluidCloudAppearanceRules.effectiveLockOpacity(15, 80, 1f))

        // Stock lockscreen (100, keep mask) stays unmodified on normal row, modified when immersive < 100.
        assertFalse(FluidCloudAppearanceRules.isLockRowModified(100, 100, removeLockscreenMask = false, immersiveProgress = 0f))
        assertFalse(FluidCloudAppearanceRules.isLockRowModified(100, 30, removeLockscreenMask = false, immersiveProgress = 0f))
        assertTrue(FluidCloudAppearanceRules.isLockRowModified(100, 30, removeLockscreenMask = false, immersiveProgress = 1f))
        assertFalse(FluidCloudAppearanceRules.isLockRowModified(100, 100, removeLockscreenMask = false, immersiveProgress = 1f))
    }

    @Test
    fun lockscreenMaskDefaultsAndStockGateMatchC17() {
        assertTrue(FluidCloudAppearanceRules.DEF_REMOVE_LOCKSCREEN_MASK)
        assertTrue(FluidCloudAppearanceRules.DEF_REMOVE_SHADE_MASK)
        assertTrue(FluidCloudAppearanceRules.isLockscreenStockAppearance(100, removeLockscreenMask = false))
        assertFalse(FluidCloudAppearanceRules.isLockscreenStockAppearance(100, removeLockscreenMask = true))
        assertFalse(FluidCloudAppearanceRules.isLockscreenStockAppearance(40, removeLockscreenMask = false))

        // Lockscreen and shade mask toggles operate independently on OplusCustomRow.
        assertFalse(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = false, onLockscreen = true, removeLockscreenMask = true, removeShadeMask = true))
        assertFalse(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = false, onLockscreen = false, removeLockscreenMask = true, removeShadeMask = true))
        assertTrue(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = true, onLockscreen = true, removeLockscreenMask = true, removeShadeMask = false))
        assertFalse(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = true, onLockscreen = false, removeLockscreenMask = true, removeShadeMask = false))
        assertFalse(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = true, onLockscreen = true, removeLockscreenMask = false, removeShadeMask = true))
        assertTrue(FluidCloudAppearanceRules.shouldStripCustomRowMask(active = true, onLockscreen = false, removeLockscreenMask = false, removeShadeMask = true))

        val stripped = FluidCloudAppearanceRules.lockMaskKey(active = true, onLockscreen = true, removeLockscreenMask = true, removeShadeMask = true)
        val shade = FluidCloudAppearanceRules.lockMaskKey(active = true, onLockscreen = false, removeLockscreenMask = true, removeShadeMask = true)
        val kept = FluidCloudAppearanceRules.lockMaskKey(active = true, onLockscreen = true, removeLockscreenMask = false, removeShadeMask = true)
        val shadeKept = FluidCloudAppearanceRules.lockMaskKey(active = true, onLockscreen = false, removeLockscreenMask = true, removeShadeMask = false)
        val disabled = FluidCloudAppearanceRules.lockMaskKey(active = false, onLockscreen = true, removeLockscreenMask = true, removeShadeMask = true)
        assertEquals(5, setOf(stripped, shade, kept, shadeKept, disabled).size)
    }

    @Test
    fun blurRadiusScalingAndRestoreRules() {
        assertTrue(FluidCloudAppearanceRules.isIdentityBlur(100))
        assertFalse(FluidCloudAppearanceRules.isIdentityBlur(0))
        assertFalse(FluidCloudAppearanceRules.isIdentityBlur(300))

        assertTrue(FluidCloudAppearanceRules.isValidOriginalBlurRadius(80))
        assertFalse(FluidCloudAppearanceRules.isValidOriginalBlurRadius(null))
        assertFalse(FluidCloudAppearanceRules.isValidOriginalBlurRadius(0))
        assertFalse(FluidCloudAppearanceRules.isValidOriginalBlurRadius(FluidCloudAppearanceRules.MAX_SANE_BLUR_RADIUS + 1))

        assertEquals(0, FluidCloudAppearanceRules.scaledBlurRadius(80, 0))
        assertEquals(80, FluidCloudAppearanceRules.scaledBlurRadius(80, 100))
        assertEquals(240, FluidCloudAppearanceRules.scaledBlurRadius(80, 300))
    }

    @Test
    fun lockNotificationHighlightGateMatchesC17() {
        assertTrue(FluidCloudAppearanceRules.shouldTintLockNotification(true, true, true, 0xFF3366CC.toInt()))
        assertFalse(FluidCloudAppearanceRules.shouldTintLockNotification(false, true, true, 0xFF3366CC.toInt()))
        assertFalse(FluidCloudAppearanceRules.shouldTintLockNotification(true, false, true, 0xFF3366CC.toInt()))
        assertFalse(FluidCloudAppearanceRules.shouldTintLockNotification(true, true, false, 0xFF3366CC.toInt()))
        assertFalse(FluidCloudAppearanceRules.shouldTintLockNotification(true, true, true, 0))
        assertFalse(FluidCloudAppearanceRules.shouldTintLockNotification(true, true, true, 0xFF000000.toInt()))
    }
}
