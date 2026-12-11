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
        assertEquals(0, FluidCloudAppearanceRules.clampOpacity(-10))
        assertEquals(100, FluidCloudAppearanceRules.clampOpacity(150))
        assertTrue(FluidCloudAppearanceRules.isIdentityOpacity(100))
        assertFalse(FluidCloudAppearanceRules.isIdentityOpacity(45))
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
}
