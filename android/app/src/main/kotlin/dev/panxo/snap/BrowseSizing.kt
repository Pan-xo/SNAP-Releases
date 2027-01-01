package dev.panxo.snap

import kotlin.math.roundToInt

internal object BrowseSizing {
    fun gutter(width: Int, density: Float): Int =
        (width / 24f).coerceIn(12f * density, 24f * density).roundToInt()

    fun centeredGutter(width: Int, density: Float, maxContentDp: Int): Int =
        maxOf(gutter(width, density), ((width - maxContentDp * density) / 2f).roundToInt())

    fun detailUsesColumns(width: Int, density: Float, fontScale: Float): Boolean =
        width >= 600f * density * fontScale.coerceIn(1f, 1.5f)

    fun posterWidth(width: Int, density: Float): Int {
        val gap = 8f * density
        val compact = (width + gap) / 2.5f - gap
        val preferred = 128f * density + (width - 330f * density).coerceAtLeast(0f) / 10f
        val minimum = minOf(width, (72f * density).roundToInt())
        return minOf(compact, preferred, 176f * density).roundToInt().coerceIn(minimum, width)
    }

    fun shelfPosterWidth(width: Int, density: Float): Int {
        val gap = 8f * density
        val minimum = minOf(width, (72f * density).roundToInt())
        return minOf((width + gap) / 3.3f - gap, 148f * density).roundToInt().coerceIn(minimum, width)
    }

    fun bannerArtworkHeight(width: Int, height: Int, density: Float): Int =
        minOf(width * 1.43f, height * 0.79f, 620f * density).roundToInt()

    fun bannerCopyWidth(width: Int, density: Float): Int =
        if (width >= 620f * density) (width * 0.64f).roundToInt() else width
}
