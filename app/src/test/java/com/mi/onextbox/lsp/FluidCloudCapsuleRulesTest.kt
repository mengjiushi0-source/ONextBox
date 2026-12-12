package com.mi.onextbox.lsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FluidCloudCapsuleRulesTest {
    @Test fun targetMarginMatchesC17Formula() {
        // (fpMargin - pressed/2) - item/2 + RAISE_OFFSET(96) + offset
        // 1200 - 50 = 1150; 1150 - 150 = 1000; 1000 + 96 = 1096
        assertEquals(1096, FluidCloudCapsuleRules.targetMargin(1200, 100, 300, 0))
        assertEquals(1116, FluidCloudCapsuleRules.targetMargin(1200, 100, 300, 20))
        assertEquals(1006, FluidCloudCapsuleRules.targetMargin(1200, 100, 300, -90))
    }

    @Test fun unusableInputsReturnNull() {
        assertNull(FluidCloudCapsuleRules.targetMargin(0, 100, 300, 0))
        assertNull(FluidCloudCapsuleRules.targetMargin(1200, 0, 300, 0))
        assertNull(FluidCloudCapsuleRules.targetMargin(1200, 100, 0, 0))
    }

    @Test fun offsetIsClampedToTheUiRange() {
        assertEquals(150, FluidCloudCapsuleRules.clampOffset(999))
        assertEquals(-150, FluidCloudCapsuleRules.clampOffset(-999))
        assertEquals(0, FluidCloudCapsuleRules.clampOffset(0))
        assertEquals(1246, FluidCloudCapsuleRules.targetMargin(1200, 100, 300, 500))
    }
}
