package dev.panxo.snap

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import dev.panxo.snap.core.NyaaRelease
import dev.panxo.snap.core.TitleRelevance
import java.text.NumberFormat
import kotlin.math.roundToInt

private const val SEEDERS_WIDTH_DP = 72
private const val INITIAL_RELEASE_COUNT = 10
private val seederGreen = Color.rgb(145, 231, 170)

internal fun LinearLayout.addNyaaResultList(count: Int, addRow: LinearLayout.(Int) -> Unit) {
    if (count == 0) return
    addNyaaResultsHeader()
    val visibleCount = minOf(count, INITIAL_RELEASE_COUNT)
    repeat(visibleCount) { addRow(it) }
    if (count == visibleCount) return

    val extraRows = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
    }
    val showMore = "Show ${count - visibleCount} more releases"
    val toggle = Button(context).apply {
        text = showMore
        isAllCaps = false
        minimumHeight = context.dp(48)
    }
    addView(toggle)
    addView(extraRows)
    toggle.setOnClickListener {
        val expanding = extraRows.visibility == View.GONE
        if (expanding && extraRows.childCount == 0) {
            for (index in visibleCount until count) extraRows.addRow(index)
        }
        if (expanding) extraRows.revealPlaybackPanel()
        else {
            extraRows.animate().cancel()
            extraRows.visibility = View.GONE
        }
        toggle.text = if (expanding) "Show fewer releases" else showMore
    }
}

internal fun LinearLayout.addNyaaResultsHeader() {
    val header = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(context.dp(12), context.dp(4), context.dp(12), context.dp(6))
        isAccessibilityHeading = true
    }
    header.addView(TextView(context).apply {
        text = "Release"
        textSize = 12f
        setTextColor(Color.rgb(186, 192, 201))
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    header.addView(TextView(context).apply {
        text = "Seeders"
        textSize = 12f
        gravity = Gravity.END
        setTextColor(seederGreen)
    }, LinearLayout.LayoutParams(context.dp(SEEDERS_WIDTH_DP), LinearLayout.LayoutParams.WRAP_CONTENT))
    addView(header)
}

internal fun LinearLayout.addNyaaResultRow(release: NyaaRelease, relevance: TitleRelevance?, inspect: () -> Unit) {
    val surface = when (relevance) {
        TitleRelevance.SUITABLE -> Color.rgb(23, 44, 33)
        TitleRelevance.UNCERTAIN, TitleRelevance.UNRELATED -> Color.rgb(47, 38, 22)
        null -> Color.rgb(28, 29, 36)
    }
    val seeders = release.seeders?.let { NumberFormat.getIntegerInstance().format(it) }
    val matchLabel = when (relevance) {
        TitleRelevance.SUITABLE -> "Likely match. "
        TitleRelevance.UNCERTAIN -> "Possible match. "
        TitleRelevance.UNRELATED -> "Unlikely match. "
        null -> ""
    }
    val row = object : LinearLayout(context) {
        override fun getAccessibilityClassName(): CharSequence = Button::class.java.name
    }.apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = context.dp(56)
        setPadding(context.dp(12), context.dp(9), context.dp(12), context.dp(9))
        background = RippleDrawable(
            ColorStateList.valueOf(Color.argb(35, 255, 255, 255)),
            GradientDrawable().apply {
                setColor(surface)
                cornerRadius = context.dp(8).toFloat()
            },
            null,
        )
        contentDescription = matchLabel + release.title + ". " +
            (seeders?.let { "$it seeders." } ?: "Seeder count unavailable.") + " Inspect release."
        isFocusable = true
        setOnClickListener { inspect() }
    }
    row.addView(TextView(context).apply {
        text = release.title
        textSize = 14f
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Color.rgb(240, 243, 245))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    row.addView(TextView(context).apply {
        text = seeders ?: "—"
        textSize = 15f
        gravity = Gravity.END
        setTypeface(null, Typeface.BOLD)
        setTextColor(if (seeders == null) Color.rgb(186, 192, 201) else seederGreen)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }, LinearLayout.LayoutParams(context.dp(SEEDERS_WIDTH_DP), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        marginStart = context.dp(8)
    })
    addView(row, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { bottomMargin = context.dp(5) })
}

private fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()
