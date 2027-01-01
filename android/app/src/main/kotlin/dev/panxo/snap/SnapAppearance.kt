// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2026 SNAP contributors
package dev.panxo.snap

import android.content.Context
import androidx.core.graphics.ColorUtils

internal enum class SnapAppearance(val label: String, val style: Int) {
    MIDNIGHT("Midnight", R.style.Theme_Snap),
    OLED("OLED Black", R.style.Theme_Snap_Oled),
    FOREST("Forest", R.style.Theme_Snap_Forest),
    VIOLET("Violet", R.style.Theme_Snap_Violet);

    fun save(context: Context) {
        preferences(context).edit().putString(KEY, name).apply()
    }

    fun palette(context: Context): SnapPalette {
        val colors = context.obtainStyledAttributes(style, ATTRIBUTES)
        return try {
            fun color(attr: Int) = colors.getColor(ATTRIBUTES.binarySearch(attr), 0)
            SnapPalette(color(R.attr.snapBackground), color(R.attr.snapSurface), color(R.attr.snapControl),
                color(R.attr.snapAccent), color(R.attr.snapText), color(R.attr.snapMuted), color(R.attr.snapTint))
        } finally {
            colors.recycle()
        }
    }

    companion object {
        private const val KEY = "appearance"
        private val ATTRIBUTES = intArrayOf(R.attr.snapBackground, R.attr.snapSurface, R.attr.snapControl,
            R.attr.snapAccent, R.attr.snapText, R.attr.snapMuted, R.attr.snapTint).apply { sort() }

        private fun preferences(context: Context) = context.getSharedPreferences("snap_appearance", Context.MODE_PRIVATE)

        fun current(context: Context): SnapAppearance {
            val saved = preferences(context).getString(KEY, null)
            return entries.firstOrNull { it.name == saved } ?: MIDNIGHT
        }
    }
}

internal data class SnapPalette(
    val background: Int, val surface: Int, val control: Int, val accent: Int,
    val text: Int, val muted: Int, val tint: Int,
) {
    val glow: Int get() = ColorUtils.blendARGB(background, tint, 0.55f)
    val accentTrack: Int get() = ColorUtils.blendARGB(accent, background, 0.24f)
}

internal fun Context.snapPalette(): SnapPalette = SnapAppearance.current(this).palette(this)
