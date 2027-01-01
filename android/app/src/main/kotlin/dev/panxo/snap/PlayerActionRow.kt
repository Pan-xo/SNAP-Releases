package dev.panxo.snap

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu

/** Keeps complete player actions visible and puts the rest in a menu on narrow windows. */
internal class PlayerActionRow(context: Context, private val more: Button) : LinearLayout(context) {
    private class Action(val button: Button, val slot: FrameLayout, val priority: Int)

    private val actions = mutableListOf<Action>()
    private var overflow = emptyList<Action>()
    private val gap = (6 * resources.displayMetrics.density).toInt()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        more.setOnClickListener { openOverflow() }
        addView(more, LayoutParams(-2, -2))
    }

    fun addAction(button: Button, priority: Int = 0) {
        val slot = FrameLayout(context).apply {
            addView(button, FrameLayout.LayoutParams(-2, -2))
        }
        actions.add(Action(button, slot, priority))
        addView(slot, childCount - 1, LayoutParams(-2, -2).apply { marginEnd = gap })
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = View.MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val unspecified = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        val candidates = actions.filter { it.button.visibility == View.VISIBLE }
        val widths = candidates.associateWith {
            it.button.measure(unspecified, unspecified)
            it.button.measuredWidth + gap
        }
        val shown = if (View.MeasureSpec.getMode(widthMeasureSpec) == View.MeasureSpec.UNSPECIFIED ||
            widths.values.sum() <= available) candidates.toSet() else {
            more.measure(unspecified, unspecified)
            var room = available - more.measuredWidth
            buildSet {
                for (action in candidates.sortedByDescending { it.priority }) {
                    val width = widths.getValue(action)
                    if (width <= room) {
                        add(action)
                        room -= width
                    }
                }
            }
        }
        overflow = candidates.filterNot { it in shown }
        for (action in actions) action.slot.visibility = if (action in shown) View.VISIBLE else View.GONE
        more.visibility = if (overflow.isEmpty()) View.GONE else View.VISIBLE
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    private fun openOverflow() {
        val choices = overflow
        PopupMenu(context, more).apply {
            choices.forEachIndexed { index, action ->
                menu.add(0, index, index, action.button.contentDescription ?: action.button.text)
                    .isEnabled = action.button.isEnabled
            }
            setOnMenuItemClickListener { row -> choices[row.itemId].button.performClick() }
            show()
        }
    }
}
