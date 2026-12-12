package com.mi.onextbox.lsp

/**
 * Pure maths for the C17 capsule alignment, kept out of the hook so it can be unit tested.
 *
 * Reference: `CapsulePositionHook.java:122-169`
 * `target = (fpMargin - pressedSize / 2 - itemHeight / 2) + RAISE_OFFSET + userOffset`
 */
internal object FluidCloudCapsuleRules {
    /** C17 `CapsulePositionHook.RAISE_OFFSET`. */
    const val RAISE_OFFSET = 96

    const val MIN_OFFSET = -150
    const val MAX_OFFSET = 150

    fun clampOffset(value: Int): Int = value.coerceIn(MIN_OFFSET, MAX_OFFSET)

    /**
     * @return the margin the capsule should use, or null when any input is unusable
     *   (`margin <= 0 || pressed <= 0 || item <= 0`, the same guard as the reference).
     */
    fun targetMargin(fpMargin: Int, pressedSize: Int, itemHeight: Int, userOffset: Int): Int? {
        if (fpMargin <= 0 || pressedSize <= 0 || itemHeight <= 0) return null
        val fpCenter = fpMargin - pressedSize / 2
        return fpCenter - itemHeight / 2 + RAISE_OFFSET + clampOffset(userOffset)
    }
}
