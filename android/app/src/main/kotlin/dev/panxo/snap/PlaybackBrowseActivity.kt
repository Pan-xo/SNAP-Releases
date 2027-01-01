package dev.panxo.snap

import android.app.Activity
import android.app.PictureInPictureUiState
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference

/** A browsing window can display the existing player surface without owning its decoder. */
abstract class PlaybackBrowseActivity : Activity() {
    internal companion object {
        private var lastBrowser: WeakReference<PlaybackBrowseActivity>? = null

        fun lastBrowserIn(task: Int): PlaybackBrowseActivity? = lastBrowser?.get()?.takeIf {
            it.taskId == task && !it.isFinishing && !it.isDestroyed && !it.isInPictureInPictureMode
        }
    }

    private lateinit var body: View
    private var navigation: View? = null
    private var navigationBottomPadding = 0
    private var safeTop = 0
    private var safeBottom = 0
    private var keyboardBottom = 0
    protected var onBrowseInsetsChanged: (() -> Unit)? = null
    private var lastBrowseHeightWithoutKeyboard = 0
    private var dock: LinearLayout? = null
    private lateinit var layout: LinearLayout
    private lateinit var videoSlot: FrameLayout
    private lateinit var expandVideo: View
    private lateinit var details: LinearLayout
    private lateinit var title: TextView
    private lateinit var state: TextView
    private lateinit var toggle: ImageButton
    private lateinit var dismiss: ImageButton
    private var hostedPlayer: PlayerActivity? = null
    private var latestPipLayout: MiniPlayerLayout? = null
    private var previewAspect: Float? = null
    private var autoPip = false
    private var transitioningToPip = false
    private val supportsPip by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }
    internal lateinit var appearance: SnapAppearance
        private set
    internal val palette by lazy { appearance.palette(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        appearance = SnapAppearance.current(this)
        setTheme(appearance.style)
        super.onCreate(savedInstanceState)
    }

    protected fun setBrowseContent(
        content: View,
        footer: View? = null,
        surfaceColor: Int = palette.background,
        topInsetTargets: List<View> = listOf(content),
    ) {
        body = content
        navigation = footer
        val bodyPadding = Rect(content.paddingLeft, content.paddingTop, content.paddingRight, content.paddingBottom)
        val footerPadding = footer?.let { Rect(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom) }
        navigationBottomPadding = footerPadding?.bottom ?: bodyPadding.bottom
        val insetTargets = topInsetTargets.filter { it !== content }.map { it to it.paddingTop }
        val padBodyTop = content in topInsetTargets
        // Keep the first controls below the cutout. Let content scroll underneath it.
        if (content is ScrollView) content.clipToPadding = false
        SnapWindow.configure(window)
        layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(surfaceColor)
            setOnApplyWindowInsetsListener { view, insets ->
                val floating = isInPictureInPictureMode || transitioningToPip
                val area = if (floating) Rect() else SnapWindow.contentInsets(insets, view)
                safeTop = area.top
                safeBottom = if (floating) 0 else SnapWindow.bottomControlInset(insets, area.bottom)
                keyboardBottom = if (floating) 0 else SnapWindow.keyboardInset(insets, view)
                val bottom = maxOf(safeBottom, keyboardBottom)
                val compact = dock?.takeIf { hostedPlayer != null }
                SnapWindow.pad(content, bodyPadding.left + area.left,
                    maxOf(bodyPadding.top, if (padBodyTop) area.top else 0), bodyPadding.right + area.right,
                    maxOf(bodyPadding.bottom, if (footer == null && compact == null) bottom else 0))
                insetTargets.forEach { (target, top) ->
                    SnapWindow.pad(target, target.paddingLeft, maxOf(top, area.top), target.paddingRight, target.paddingBottom)
                }
                if (footer != null && footerPadding != null) {
                    SnapWindow.pad(footer, footerPadding.left + area.left, footerPadding.top,
                        footerPadding.right + area.right, maxOf(footerPadding.bottom, bottom))
                }
                compact?.let { strip ->
                    SnapWindow.pad(strip, area.left, 0, area.right, 0)
                    val params = strip.layoutParams as LinearLayout.LayoutParams
                    val margin = if (footer == null) bottom else 0
                    if (params.bottomMargin != margin) {
                        params.bottomMargin = margin
                        strip.layoutParams = params
                    }
                }
                // Insets can change the usable width without resizing the ScrollView.
                view.post { onBrowseInsetsChanged?.invoke() }
                insets
            }
            addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
            footer?.let { addView(it, LinearLayout.LayoutParams(-1, -2)) }
        }
        setContentView(layout)
        layout.requestApplyInsets()
    }

    /** Size artwork from the window. The keyboard and compact player can change the scroll height. */
    protected fun browseHeightForArtwork(): Int {
        val height = if (keyboardBottom == 0) layout.height else if (Build.VERSION.SDK_INT >= 30)
            windowManager.currentWindowMetrics.bounds.height()
        else return lastBrowseHeightWithoutKeyboard
        val footerHeight = navigation?.let { (it.height - it.paddingBottom).coerceAtLeast(0) } ?: 0
        val usableHeight = (height - safeTop - maxOf(navigationBottomPadding, safeBottom) - footerHeight).coerceAtLeast(0)
        if (keyboardBottom == 0) lastBrowseHeightWithoutKeyboard = usableHeight
        return usableHeight
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::layout.isInitialized && !isInPictureInPictureMode && !transitioningToPip &&
            !SnapWindow.keyboardVisible(layout)) SnapWindow.hideBars(window)
    }

    override fun onResume() {
        super.onResume()
        if (!::body.isInitialized) return
        if (appearance != SnapAppearance.current(this)) {
            recreate()
            return
        }
        lastBrowser = WeakReference(this)
        PlayerActivity.browsingPlayer()?.showInBrowser(this)
    }

    override fun onStop() {
        super.onStop()
        hostedPlayer?.browserStopped(this)
    }

    override fun onDestroy() {
        hostedPlayer?.browserDestroyed(this)
        if (lastBrowser?.get() === this) lastBrowser = null
        super.onDestroy()
    }

    override fun startActivity(intent: Intent) {
        if (hostedPlayer != null && intent.component?.packageName == packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        super.startActivity(intent)
    }

    protected fun closeBrowsePage() {
        if (this !is MainActivity && hostedPlayer?.isBrowseReturnPage(this) == true)
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        finish()
    }

    @Deprecated("Native Activity Back navigation")
    override fun onBackPressed() {
        val compact = hostedPlayer
        if (compact == null) {
            super.onBackPressed()
        } else if (this is MainActivity) {
            moveTaskToBack(true)
        } else closeBrowsePage()
    }

    internal fun mountPlayback(player: PlayerActivity, video: View) {
        if (hostedPlayer === player) return
        val strip = dock ?: createDock()
        hostedPlayer = player
        (video.parent as? ViewGroup)?.removeView(video)
        videoSlot.addView(video, 0, FrameLayout.LayoutParams(-1, -1))
        updateDockLayout()
        if (!isInPictureInPictureMode) SnapMotion.reveal(strip, dp(8))
    }

    internal fun unmountPlayback(player: PlayerActivity) {
        if (hostedPlayer !== player) return
        hostedPlayer = null
        if (videoSlot.childCount > 1) videoSlot.removeViewAt(0)
        transitioningToPip = false
        autoPip = false
        updateDockLayout()
        refreshPip()
    }

    internal fun updatePlayback(
        player: PlayerActivity, heading: CharSequence, playing: Boolean,
        canToggle: Boolean, message: String, automatic: Boolean, aspect: Float?,
    ) {
        if (hostedPlayer !== player) return
        title.text = heading
        details.contentDescription = "Expand player · $heading"
        state.text = message
        state.visibility = if (message.isEmpty()) View.GONE else View.VISIBLE
        toggle.isEnabled = canToggle
        toggle.setImageResource(if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play)
        toggle.contentDescription = if (playing) "Pause compact player" else "Play compact player"
        videoSlot.keepScreenOn = playing
        autoPip = automatic
        previewAspect = aspect
        refreshPip()
    }

    private fun createDock(): LinearLayout {
        fun text(size: Float) = TextView(this).apply {
            textSize = size
            setTextColor(Color.WHITE)
            ellipsize = TextUtils.TruncateAt.END
        }
        videoSlot = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            contentDescription = "Expand player"
            setOnClickListener { hostedPlayer?.expandFromBrowser(this@PlaybackBrowseActivity) }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refreshPip() }
        }
        expandVideo = View(this).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { videoSlot.performClick() }
        }
        videoSlot.addView(expandVideo, FrameLayout.LayoutParams(-1, -1))
        title = text(14f).apply {
            maxLines = 2
            setTypeface(null, android.graphics.Typeface.BOLD)
        }
        state = text(12f).apply {
            maxLines = 1
            setTextColor(palette.muted)
        }
        details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(10), 0, dp(4), 0)
            addView(title)
            addView(state)
            contentDescription = "Expand player"
            setOnClickListener { hostedPlayer?.expandFromBrowser(this@PlaybackBrowseActivity) }
        }
        toggle = icon(android.R.drawable.ic_media_pause, "Pause compact player") { hostedPlayer?.toggleFromBrowser() }
        dismiss = icon(R.drawable.ic_snap_close, "Close compact player") { hostedPlayer?.closeBrowserPlayback() }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(palette.surface)
            addView(videoSlot, LinearLayout.LayoutParams(dp(136), -1))
            addView(details, LinearLayout.LayoutParams(0, -1, 1f))
            addView(toggle, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(dismiss, LinearLayout.LayoutParams(dp(48), dp(48)))
            layout.addView(this, 1, LinearLayout.LayoutParams(-1, dp(78)))
            dock = this
        }
    }

    private fun updateDockLayout() {
        val strip = dock ?: return
        val floating = hostedPlayer != null && (isInPictureInPictureMode || transitioningToPip)
        if (floating) SnapWindow.pad(strip, 0, 0, 0, 0)
        body.visibility = if (floating) View.GONE else View.VISIBLE
        navigation?.visibility = body.visibility
        strip.visibility = if (hostedPlayer == null) View.GONE else View.VISIBLE
        strip.layoutParams = LinearLayout.LayoutParams(-1, if (floating) -1 else dp(78))
        videoSlot.layoutParams = LinearLayout.LayoutParams(if (floating) -1 else dp(136), -1)
        videoSlot.isClickable = !floating
        val controlVisibility = if (floating) View.GONE else View.VISIBLE
        expandVideo.visibility = controlVisibility
        details.visibility = controlVisibility
        toggle.visibility = controlVisibility
        dismiss.visibility = controlVisibility
        layout.requestApplyInsets()
    }

    private fun refreshPip() {
        if (!supportsPip || isInPictureInPictureMode || transitioningToPip || dock == null) return
        val next = MiniPlayerLayout.from(autoPip && hostedPlayer != null,
            previewAspect, Rect().takeIf { videoSlot.getGlobalVisibleRect(it) })
        if (latestPipLayout != next && runCatching { setPictureInPictureParams(next.params()) }.isSuccess)
            latestPipLayout = next
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && supportsPip && autoPip && hostedPlayer != null) {
            val params = MiniPlayerLayout.from(false, previewAspect,
                Rect().takeIf { videoSlot.getGlobalVisibleRect(it) }).params()
            runCatching { enterPictureInPictureMode(params) }
        }
    }

    override fun onPictureInPictureUiStateChanged(state: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(state)
        if (Build.VERSION.SDK_INT >= 35 && state.isTransitioningToPip && hostedPlayer != null) {
            transitioningToPip = true
            updateDockLayout()
        }
    }

    override fun onPictureInPictureModeChanged(active: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(active, config)
        transitioningToPip = false
        updateDockLayout()
        if (!active) refreshPip()
    }

    private fun icon(image: Int, description: String, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(image)
        setColorFilter(Color.WHITE)
        val background = android.util.TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, background, true)
        setBackgroundResource(background.resourceId)
        contentDescription = description
        setOnClickListener { action() }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
