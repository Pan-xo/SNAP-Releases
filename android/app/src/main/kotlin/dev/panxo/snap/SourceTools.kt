package dev.panxo.snap

import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** Only a user opening the panel requests a search. Restoring a picked file stays local. */
internal fun LinearLayout.addSourceTools(
    vararg actions: View,
    onOpen: () -> Unit = {},
): (Boolean) -> Unit {
    val density = resources.displayMetrics.density
    val options = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        actions.forEach { addView(it) }
    }
    val toggle = Button(context).apply {
        text = "Didn’t find a source?"
        isAllCaps = false
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        minHeight = (48 * density).toInt()
        setPaddingRelative((12 * density).toInt(), 0, (12 * density).toInt(), 0)
        setTextColor(Color.WHITE)
        background = GradientDrawable().apply {
            setColor(Color.rgb(32, 34, 41))
            cornerRadius = 10 * density
        }
    }
    fun setExpanded(expanded: Boolean) {
        options.visibility = if (expanded) View.VISIBLE else View.GONE
        val arrow = if (expanded) android.R.drawable.arrow_up_float else android.R.drawable.arrow_down_float
        toggle.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, arrow, 0)
        if (Build.VERSION.SDK_INT >= 30) toggle.stateDescription = if (expanded) "Expanded" else "Collapsed"
    }
    setExpanded(false)
    toggle.setOnClickListener {
        val opening = options.visibility != View.VISIBLE
        setExpanded(opening)
        if (opening) {
            onOpen()
            options.post {
                if (options.isShown) {
                    val preview = minOf(options.height, (160 * density).toInt())
                    options.requestRectangleOnScreen(Rect(0, 0, options.width, preview))
                }
            }
        }
    }
    addView(toggle)
    addView(options)
    return ::setExpanded
}
