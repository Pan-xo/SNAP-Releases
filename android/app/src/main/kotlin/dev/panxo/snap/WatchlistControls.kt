package dev.panxo.snap

import android.app.Activity
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.PopupMenu
import android.widget.TextView
import dev.panxo.snap.core.WatchAction
import dev.panxo.snap.core.WatchActionKind
import dev.panxo.snap.core.WatchStatus

internal class WatchlistControls(
    private val activity: Activity,
    private val list: MalWatchlist,
    private val anime: () -> WatchlistAnime,
    private val saveLabel: String = "Save to My List",
    cornerRadiusDp: Int = 12,
    showRating: Boolean = false,
) : LinearLayout(activity) {
    private val palette = activity.snapPalette()
    private val surface = GradientDrawable().apply { cornerRadius = dp(cornerRadiusDp).toFloat() }
    private val primary = Button(activity).apply {
        isAllCaps = false
        minimumWidth = 0
        minWidth = 0
        minimumHeight = dp(48)
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        background = actionRipple()
        stateListAnimator = null
        setPaddingRelative(dp(8), 0, dp(8), 0)
        setOnClickListener { renderAction(it) }
    }
    private val divider = View(activity).apply {
        setBackgroundColor(Color.argb(62, 255, 255, 255))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val remove = ImageButton(activity).apply {
        setImageResource(R.drawable.ic_snap_close)
        setColorFilter(Color.WHITE)
        scaleType = ImageView.ScaleType.FIT_CENTER
        background = actionRipple()
        setPadding(dp(14), dp(14), dp(14), dp(14))
        setOnClickListener { confirmWatchlistRemoval(activity, list, anime()) { render() } }
    }
    private val note = TextView(activity).apply {
        textSize = 12f
        setTextColor(palette.muted)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val rating = if (showRating) Button(activity).apply {
        isAllCaps = false
        minimumHeight = dp(48)
        setTextColor(palette.accent)
        background = RippleDrawable(ColorStateList.valueOf(Color.argb(45, 255, 255, 255)),
            GradientDrawable().apply {
                setColor(palette.control)
                cornerRadius = dp(12).toFloat()
            }, null)
        stateListAnimator = null
        setOnClickListener { chooseRating() }
    } else null
    private val progress = if (showRating) Button(activity).apply {
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { chooseProgress() }
    } else null
    private val advanced = if (showRating) Button(activity).apply {
        text = "More MAL list options"
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { anime().let { showMalAdvancedEntry(activity, it.id, it.title) } }
    } else null

    init {
        orientation = VERTICAL
        addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = surface
            clipToOutline = true
            addView(primary, LayoutParams(0, -2, 1f))
            addView(divider, LayoutParams(dp(1), dp(24)))
            addView(remove, LayoutParams(dp(48), dp(48)))
        })
        addView(note)
        rating?.let { addView(it, LayoutParams(-1, -2).apply { topMargin = dp(8) }) }
        progress?.let { addView(it, LayoutParams(-1, -2)) }
        advanced?.let { addView(it, LayoutParams(-1, -2)) }
        render()
    }

    fun render(item: WatchlistItem = list.item(anime())) {
        val status = item.progress?.status
        val action = if (item.conflict) "Review list change" else status?.let { "${it.label} ▾" } ?: "+ $saveLabel"
        val changed = primary.text.isNotEmpty() && primary.text != action
        primary.text = action
        primary.contentDescription = when {
            item.conflict -> "Review My List change for ${item.anime.title}"
            status != null -> "${status.label}. Change My List status for ${item.anime.title}"
            else -> "Save ${item.anime.title} to My List"
        }
        surface.setColor(if (status != null) palette.glow else palette.control)
        primary.isEnabled = list.accountReady()
        remove.visibility = if (status != null && !item.conflict) VISIBLE else GONE
        divider.visibility = remove.visibility
        remove.isEnabled = primary.isEnabled
        remove.contentDescription = "Remove ${item.anime.title} from watchlist"
        rating?.apply {
            val score = item.progress?.score ?: 0
            text = if (score == 0) "Rate anime" else "Your rating · $score/10"
            isEnabled = list.accountReady() && !item.conflict
        }
        progress?.apply {
            visibility = if (item.progress == null) GONE else VISIBLE
            text = "Episodes watched · ${item.progress?.watched ?: 0}"
            isEnabled = list.accountReady() && !item.conflict
        }
        advanced?.apply {
            visibility = if (list.connected() && item.progress != null) VISIBLE else GONE
            isEnabled = list.accountReady() && !item.conflict && !item.pending
        }
        note.text = when {
            item.conflict -> "Choose how to sync this title."
            item.pending -> "Pending MyAnimeList sync"
            else -> ""
        }
        note.visibility = if (note.text.isEmpty()) GONE else VISIBLE
        if (changed && isAttachedToWindow) SnapMotion.reveal(getChildAt(0))
    }

    private fun actionRipple() = RippleDrawable(
        ColorStateList.valueOf(Color.argb(45, 255, 255, 255)), null, ColorDrawable(Color.WHITE),
    )

    private fun chooseRating() {
        val title = anime()
        val ticket = list.version()
        var selected = list.item(title).progress?.score ?: 0
        val choices = Array(11) { score -> if (score == 0) "No rating" else "$score/10" }
        AlertDialog.Builder(activity).setTitle("Rate ${title.title}")
            .setSingleChoiceItems(choices, selected) { _, index -> selected = index }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save rating") { _, _ ->
                if (list.version() == ticket && list.accountReady() && !list.item(title).conflict) {
                    list.change(title, WatchAction(WatchActionKind.SET_SCORE, score = selected))
                    render()
                }
            }.show()
    }

    private fun chooseProgress() {
        val title = anime()
        val ticket = list.version()
        val saved = list.item(title).progress ?: return
        val picker = NumberPicker(activity).apply {
            minValue = 0
            maxValue = title.total.takeIf { it > 0 }?.coerceAtMost(9999) ?: 9999
            value = saved.watched.coerceIn(minValue, maxValue)
            wrapSelectorWheel = false
            contentDescription = "Episodes watched"
        }
        AlertDialog.Builder(activity).setTitle("Episodes watched").setView(picker)
            .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                picker.clearFocus()
                val current = list.item(title)
                if (list.version() == ticket && list.accountReady() && !current.conflict && current.progress != null) {
                    list.change(title, WatchAction(WatchActionKind.SET_WATCHED, episode = picker.value))
                    render()
                }
            }.show()
    }

    private fun renderAction(anchor: View) {
        val title = anime()
        val item = list.item(title)
        when {
            item.conflict -> reviewWatchlistChange(activity, list, item) { render() }
            item.progress == null -> {
                list.change(title, WatchAction(WatchActionKind.SAVE))
                render()
            }
            else -> showWatchlistStatuses(anchor, list, item) { render() }
        }
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).toInt()
}

internal fun showWatchlistStatuses(anchor: View, list: MalWatchlist, item: WatchlistItem, changed: () -> Unit) {
    val ticket = list.version()
    PopupMenu(anchor.context, anchor).apply {
        WatchStatus.entries.forEachIndexed { index, status ->
            menu.add(1, index, index, status.label).isChecked = item.progress?.status == status
        }
        menu.setGroupCheckable(1, true, true)
        setOnMenuItemClickListener { row ->
            if (ticket == list.version()) {
                list.change(item.anime, WatchAction(WatchActionKind.SET_STATUS, WatchStatus.entries[row.itemId]))
                changed()
            }
            true
        }
        show()
    }
}

internal fun confirmWatchlistRemoval(activity: Activity, list: MalWatchlist, anime: WatchlistAnime, changed: () -> Unit) {
    val ticket = list.version()
    val from = if (list.connected()) "SNAP and MyAnimeList" else "this device’s watchlist"
    AlertDialog.Builder(activity).setTitle("Remove from watchlist?")
        .setMessage("Remove ${anime.title} and its list progress from $from?")
        .setNegativeButton("Cancel", null)
        .setPositiveButton("Remove") { _, _ ->
            if (ticket == list.version()) {
                list.change(anime, WatchAction(WatchActionKind.REMOVE))
                changed()
            }
        }.show()
}

internal fun reviewWatchlistChange(activity: Activity, list: MalWatchlist, item: WatchlistItem, changed: () -> Unit) {
    val ticket = list.version()
    val malStatus = item.progress?.let {
        val score = if (it.score == 0) "no rating" else "rated ${it.score}/10"
        "${it.status.label} · $score"
    } ?: "Removed"
    fun resolve(apply: Boolean) {
        if (ticket != list.version()) return
        list.resolveConflict(item.anime.id, apply)
        changed()
    }
    AlertDialog.Builder(activity).setTitle(item.anime.title)
        .setMessage("MyAnimeList shows $malStatus. Choose which change to keep.")
        .setPositiveButton("Apply SNAP change") { _, _ -> resolve(true) }
        .setNegativeButton("Keep MyAnimeList") { _, _ -> resolve(false) }
        .show()
}
