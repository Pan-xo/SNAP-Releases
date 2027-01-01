package dev.panxo.snap

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class DownloadsActivity : PlaybackBrowseActivity() {
    private val store by lazy { OfflineDownloads(this) }
    private val network by lazy { DownloadNetwork(this) }
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var list: LinearLayout
    private var notificationAction: Button? = null
    private var previous = emptyList<Triple<String, DownloadState, String>>()
    private val progressViews = mutableMapOf<String, Pair<ProgressBar, TextView>>()
    private var rendered = false
    private val refresh = object : Runnable {
        override fun run() {
            render()
            ui.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val surface = palette.background
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surface)
            setPadding(dp(18), dp(8), dp(18), 0)
        }
        setBrowseContent(content, surfaceColor = surface)
        val toolbar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        toolbar.addView(action("‹") { closeBrowsePage() }.apply { contentDescription = "Back to SNAP" },
            LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(8) })
        toolbar.addView(text("Downloads", 26, Color.WHITE).apply {
            setTypeface(null, Typeface.BOLD)
            isAccessibilityHeading = true
        }, LinearLayout.LayoutParams(0, -2, 1f))
        content.addView(toolbar)
        content.addView(CheckBox(this).apply {
            text = "Download on Wi-Fi only"
            setTextColor(palette.text)
            buttonTintList = ColorStateList.valueOf(palette.accent)
            minimumHeight = dp(48)
            isChecked = network.wifiOnly
            setOnCheckedChangeListener { _, checked -> network.wifiOnly = checked; render() }
        })
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            val button = action("Show progress in notifications") {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 31)
            }
            notificationAction = button
            content.addView(button)
        }
        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(16))
        }
        content.addView(ScrollView(this).apply {
            isFillViewport = true
            addView(list)
        }, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    override fun onStart() {
        super.onStart()
        ui.post(refresh)
    }

    override fun onStop() {
        ui.removeCallbacks(refresh)
        super.onStop()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 31 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
            notificationAction?.visibility = View.GONE
    }

    private fun render() {
        val rows = store.entries().map { row ->
            if (row.state == DownloadState.READY && store.ready(row.file.key) == null)
                row.copy(state = DownloadState.FAILED, message = "The offline file is missing")
            else row
        }
        val layout = rows.map { Triple(it.file.key, it.state, it.message) }
        if (!rendered || previous != layout) {
            val firstRender = !rendered
            rendered = true
            previous = layout
            progressViews.clear()
            list.removeAllViews()
            if (rows.isEmpty()) list.addView(text(
                "Save an episode or movie from the player to watch it offline.", 16, palette.muted,
            ).apply { setPadding(dp(12), dp(20), dp(12), dp(20)) })
            else rows.forEach(::addDownload)
            if (firstRender) list.revealPlaybackPanel()
        }
        rows.forEach { row ->
            progressViews[row.file.key]?.let { (bar, status) ->
                if (bar.progress != row.percent)
                    bar.setProgress(row.percent, ValueAnimator.areAnimatorsEnabled())
                val message = status(row)
                if (status.text != message) status.text = message
            }
        }
    }

    private fun addDownload(row: OfflineDownload) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(palette.surface)
            }
        }
        card.addView(text(row.episodeLabel, 18, Color.WHITE)
            .apply { setTypeface(null, Typeface.BOLD) })
        val name = row.file.video.path.substringAfterLast('/')
        if (row.seriesLabel != row.episodeLabel)
            card.addView(text(row.seriesLabel, 14, palette.muted))
        val state = text(status(row), 13, palette.accent).apply {
            setPadding(0, dp(8), 0, dp(6))
        }
        card.addView(state)
        if (row.state.pending || row.state == DownloadState.PAUSED) {
            val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = row.percent
                progressTintList = ColorStateList.valueOf(palette.accent)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            card.addView(bar, LinearLayout.LayoutParams(-1, dp(5)))
            progressViews[row.file.key] = bar to state
        }
        val buttons = LinearLayout(this).apply { gravity = Gravity.END }
        if (row.state == DownloadState.READY) buttons.addView(action("Play offline") {
            val ready = store.ready(row.file.key)
            if (ready != null) startActivity(PlayerActivity.offlineIntent(this, ready.file))
            else render()
        })
        else if (row.state.pending) buttons.addView(action("Pause") { store.pause(row.file.key); render() })
        else buttons.addView(action(if (row.state == DownloadState.PAUSED) "Resume" else "Retry") {
            store.enqueue(row.file)
            render()
        })
        buttons.addView(action("Delete") {
            AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Delete download?")
                .setMessage(name)
                .setNegativeButton("Keep", null)
                .setPositiveButton("Delete") { _, _ ->
                    if (!store.delete(row.file.key))
                        Toast.makeText(this, "Could not delete this download", Toast.LENGTH_SHORT).show()
                    render()
                }.show()
        })
        card.addView(buttons)
        list.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
    }

    private fun status(row: OfflineDownload): String = row.message.ifBlank {
        when (row.state) {
            DownloadState.QUEUED -> "Queued"
            DownloadState.WAITING_NETWORK -> if (network.wifiOnly) "Waiting for Wi-Fi" else "Waiting for a connection"
            DownloadState.WAITING_PLAYBACK -> "Waiting for this torrent"
            DownloadState.DOWNLOADING -> "Downloading · ${row.percent}%"
            DownloadState.PAUSED -> "Paused · ${row.percent}%"
            DownloadState.READY -> "Ready to watch offline"
            DownloadState.FAILED -> "Could not finish downloading"
        }
    }

    private fun action(label: String, selected: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        minHeight = dp(48)
        setTextColor(Color.WHITE)
        backgroundTintList = ColorStateList.valueOf(palette.control)
        setOnClickListener { selected() }
    }

    private fun text(value: String, size: Int, color: Int) = TextView(this).apply {
        text = value
        textSize = size.toFloat()
        setTextColor(color)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}

internal fun View.revealPlaybackPanel() {
    animate().cancel()
    visibility = View.VISIBLE
    alpha = 1f
    translationY = 0f
    if (!ValueAnimator.areAnimatorsEnabled()) return
    alpha = 0f
    translationY = 8 * resources.displayMetrics.density
    animate().alpha(1f).translationY(0f).setDuration(180L)
        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}
