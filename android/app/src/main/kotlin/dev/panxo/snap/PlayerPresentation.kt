package dev.panxo.snap

import android.app.PictureInPictureParams
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.util.Rational
import kotlin.math.roundToInt

internal class PlayerPresentation(context: Context) {
    private val preferences = context.getSharedPreferences("snap_player_settings", Context.MODE_PRIVATE)

    var speed: Float
        get() = preferences.getFloat("playback_speed", 1f).takeIf { it in speeds } ?: 1f
        set(value) {
            require(value in speeds)
            preferences.edit().putFloat("playback_speed", value).apply()
        }

    var automaticMiniPlayer: Boolean
        get() = preferences.getBoolean("auto_picture_in_picture", true)
        set(value) { preferences.edit().putBoolean("auto_picture_in_picture", value).apply() }

    companion object {
        val speeds = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    }
}

internal data class MiniPlayerLayout(
    val automatic: Boolean,
    val aspectRatio: Rational,
    val videoBounds: Rect?,
) {
    fun params(): PictureInPictureParams = PictureInPictureParams.Builder()
        .setAspectRatio(aspectRatio)
        .apply {
            videoBounds?.let(::setSourceRectHint)
            if (Build.VERSION.SDK_INT >= 31) {
                setAutoEnterEnabled(automatic)
                setSeamlessResizeEnabled(true)
            }
        }.build()

    companion object {
        fun from(automatic: Boolean, videoRatio: Float?, viewport: Rect?, zoomed: Boolean = false): MiniPlayerLayout {
            val video = videoRatio?.takeIf { it.isFinite() && it > 0f } ?: 16f / 9f
            // Android accepts a fixed range for regular Picture-in-Picture windows.
            val aspect = Rational((video.coerceIn(1f / 2.39f, 2.39f) * 23_900).roundToInt(), 23_900)
            val bounds = viewport?.takeUnless(Rect::isEmpty)?.let {
                if (zoomed) Rect(it) else fittedBounds(it, video)
            }
            return MiniPlayerLayout(automatic, aspect, bounds)
        }

        private fun fittedBounds(viewport: Rect, ratio: Float): Rect {
            val width = viewport.width()
            val height = viewport.height()
            val fitted = Rect(viewport)
            if (width.toFloat() / height > ratio) {
                fitted.inset((width - (height * ratio).roundToInt().coerceAtLeast(1)) / 2, 0)
            } else {
                fitted.inset(0, (height - (width / ratio).roundToInt().coerceAtLeast(1)) / 2)
            }
            return fitted
        }
    }
}

internal fun videoFillScale(width: Int, height: Int, safeWidth: Int, safeHeight: Int, aspectRatio: Float?): Float {
    if (width <= 0 || height <= 0 || safeWidth <= 0 || safeHeight <= 0) return 1f
    val ratio = aspectRatio?.takeIf { it.isFinite() && it > 0f } ?: (safeWidth.toFloat() / safeHeight)
    val fittedWidth = minOf(safeWidth.toFloat(), safeHeight * ratio).toInt().coerceAtLeast(1)
    val fittedHeight = minOf(safeHeight.toFloat(), safeWidth / ratio).toInt().coerceAtLeast(1)
    return maxOf(1f, width.toFloat() / fittedWidth, height.toFloat() / fittedHeight)
}

/** Null fits the picture. A value of 1 fills the viewport, with room to zoom farther. */
internal fun pinchedFillZoom(current: Float?, change: Float, fillScale: Float): Float? {
    if (!change.isFinite() || change <= 0f) return current
    val next = if (current == null) {
        if (change <= 1f) return null
        maxOf(1f, change / fillScale)
    } else current * change
    return next.takeIf { it >= 1f }?.coerceAtMost(maxOf(1f, 3f / fillScale))
}
