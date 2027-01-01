package dev.panxo.snap

import dev.panxo.snap.core.SharedRangeHandle
import dev.panxo.snap.core.ProductionFallbackGate
import dev.panxo.snap.core.PlaybackSnapshot
import dev.panxo.snap.core.NativeOwnerRangeAdapter
import dev.panxo.snap.core.Media3ResumePolicy
import dev.panxo.snap.core.PlaybackStallPolicy
import dev.panxo.snap.core.StallAction

import android.app.Activity
import android.app.PictureInPictureUiState
import dev.panxo.snap.core.LanguageTrackPolicy
import dev.panxo.snap.core.PlayerTrack
import dev.panxo.snap.core.PlaybackPolicy
import dev.panxo.snap.core.SelectedStreamFile
import dev.panxo.snap.core.TorrentFileCandidate
import dev.panxo.snap.core.TorrentEpisodeOrder
import dev.panxo.snap.core.MalReleaseScope
import dev.panxo.snap.core.StartupProbe
import dev.panxo.snap.core.StartupStage
import dev.panxo.snap.core.StartupStall
import dev.panxo.snap.core.StartupObservation
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.content.res.ColorStateList
import android.util.Log
import android.widget.ProgressBar
import android.net.Uri
import android.media.session.MediaSession
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.view.View
import android.view.Gravity
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.WindowInsets
import android.os.Build
import android.widget.ImageButton
import android.widget.FrameLayout
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

class PlayerActivity : Activity() {
    companion object {
        internal const val EXTRA_RESUME_CONFIRMED_FILE = "resume_confirmed_file"
        private const val PACK_HASH = "pack_hash"
        private const val PACK_PATH = "pack_path"
        private const val PACK_LENGTH = "pack_length"
        private const val OFFLINE_ONLY = "offline_only"
        private const val STALL_RETRY = "stall_retry"
        private const val STALL_RESUME_POSITION = "stall_resume_position"
        private const val HANDOFF = "episode_handoff"
        private const val AUTOMATIC_PLAYBACK = "automatic_playback"
        private const val NEXT_EPISODE_DELAY_MS = 5_000L
        private var activePlayer: WeakReference<PlayerActivity>? = null
        private var compactPlayer: WeakReference<PlayerActivity>? = null
        internal fun browsingPlayer(): PlayerActivity? = compactPlayer?.get()?.takeIf {
            it.docked && it.visible && !it.isFinishing && !it.isDestroyed
        }
        internal fun episodeIntent(context: android.content.Context, file: ConfirmedEpisodeFile) =
            Intent(context, PlayerActivity::class.java)
                .putExtra("request", file.request.json())
                .putExtra(PACK_HASH, file.hash)
                .putExtra(PACK_PATH, file.video.path)
                .putExtra(PACK_LENGTH, file.video.size)

        internal fun offlineIntent(context: android.content.Context, file: ConfirmedEpisodeFile) =
            episodeIntent(context, file).putExtra(OFFLINE_ONLY, true)
        // Orders stop checkpoints, replay and the next Activity's reads. This
        // process worker is independent of the disposable D05 startup worker.
        private val historyWorker = Executors.newSingleThreadExecutor()
        @Volatile internal var replayResultHook: ((Result<Boolean>) -> Unit)? = null
    }

    private val ui = Handler(Looper.getMainLooper())
    // Only the D05 registry owns native admission/teardown. Activity workers
    // are disposable and must never be trusted as native cleanup owners.
    private var worker = Executors.newSingleThreadExecutor()
    private val diagnosticWorker = Executors.newSingleThreadExecutor()
    private val episodeWorker = Executors.newFixedThreadPool(2)
    private class NativeCycle(val executor: java.util.concurrent.ExecutorService) {
        @Volatile var ticket: NativeCacheAdmission.Ticket? = null
        // Observational identity only. D05's Ticket, not this Activity, owns
        // native resources and their final shutdown.
        @Volatile var engine: TorrentPlaybackSession? = null
        @Volatile var server: TorrentStreamServer? = null
        private val readsCancelled = AtomicBoolean(false)

        fun cancelPendingReads() {
            if (!readsCancelled.compareAndSet(false, true)) return
            engine?.cancelStreamReads()
            server?.let { active -> Thread(active::disconnectDecoder, "SNAP-player-disconnect").start() }
        }
    }
    @Volatile private var nativeCycle: NativeCycle? = null
    private val statsRequestActive = AtomicBoolean(false)
    private val history by lazy { PlaybackHistory(this) }
    private var checkpoint: PlaybackHistory.Session? = null
    private lateinit var request: PlaybackRequest
    private var resumeConfirmedFile = false
    private val downloads by lazy { OfflineDownloads(this) }
    private var offlineMedia: OfflineDownload? = null
    private var downloadSource: OfflineDownloads.PlayingTransfer? = null
    private lateinit var saveOfflineAction: ImageButton
    private val series by lazy { SeriesEpisodeSources(this) }
    private val episodeWork by lazy { TorrentFileWork(this) }
    private val downloadNetwork by lazy { DownloadNetwork(this) }
    private var catalogDetails: MalAnimeDetails? = null
    private var catalogLoading = false
    private var upcomingPrepared: ConfirmedEpisodeFile? = null
    private var upcomingAttempted: EpisodeRow? = null
    private var packWarmup: PackWarmup? = null
    private var pendingPackWarmup: PackWarmup? = null
    private var packWarmupRetryAt = 0L
    @Volatile private var episodeSearchGeneration = 0
    @Volatile private var episodePrefetchGeneration = 0
    private var sourceLookup: AlertDialog? = null
    private data class EpisodeRow(val number: Int?, val video: TorrentVideo? = null)
    private data class PackWarmup(val video: TorrentVideo, val fullFile: Boolean)
    private var watchingReported = false
    private var watchSample: Long? = null
    private val communityWatchSample = CommunityWatchSample()
    private val episodeSignals by lazy { AnonymousEpisodeSignals(applicationContext) }
    private var communityMatchChecked = false
    private var watchAdvanceMs = 0L
    private lateinit var videoLayout: VLCVideoLayout
    private lateinit var media3Layer: FrameLayout
    private var media3: Media3PlayerEngine? = null
    // D01 injects D05's refcounted owner only after a reviewed native lease gate.
    @Volatile private var productionRange: SharedRangeHandle? = null
    private var selectedForPlayback: SelectedStreamFile? = null
    private var libVlcDecoderLease: AutoCloseable? = null
    // A constructor can allocate JNI before returning a trackable object.
    // In that case no decoder teardown acknowledgement may free the D05 lease.
    private var untrackedVlcConstructor = false
    private var initializingVlcMedia: Media? = null
    private var failedVlcMediaRelease = false
    private var fallbackGate = ProductionFallbackGate()
    private var fallbackSnapshot: PlaybackSnapshot? = null
    private var fallbackTracksPending: PlaybackSnapshot? = null
    private var forceLibVlcAfterFailure = false
    private lateinit var status: TextView
    private lateinit var clock: TextView
    private lateinit var fileDetails: TextView
    private lateinit var transferDetails: TextView
    private lateinit var bufferProgress: ProgressBar
    private lateinit var seek: SeekBar
    private lateinit var playerAppearance: SnapAppearance
    private lateinit var playerPalette: SnapPalette
    private val themedControls = java.util.WeakHashMap<Button, Unit>()
    private var selectedFileDownloaded = false
    private var peerDisclosureDialog: AlertDialog? = null
    private lateinit var remainingClock: TextView
    private val presentation by lazy { PlayerPresentation(this) }
    private val supportsMiniPlayer by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }
    private lateinit var fullVideoHost: FrameLayout
    private lateinit var videoContents: FrameLayout
    private lateinit var playerOverlays: FrameLayout
    private lateinit var playerTopBar: LinearLayout
    private lateinit var playerTransport: LinearLayout
    private lateinit var playerFooter: LinearLayout
    private lateinit var landscapeNotice: View
    private lateinit var speedAction: Button
    private var fillZoom: Float? = null
    private var windowInsets: WindowInsets? = null
    private data class PendingDecoderOpen(
        val uri: String, val session: PlaybackHistory.Session, val selected: SelectedStreamFile?,
        val handle: SharedRangeHandle?, val generation: Int,
    )
    private var pendingDecoderOpen: PendingDecoderOpen? = null
    private var playbackHidden = false
    private var presentationBlockedSince = 0L
    private var resumeAfterPresentation: Boolean? = null
    private val displays by lazy { applicationContext.getSystemService(DisplayManager::class.java) }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (observingDisplay && fullVideoHost.display?.displayId == displayId && !isFinishing)
                updateLandscapePlayback()
        }
    }
    private var observingDisplay = false
    private var controlsDialog: AlertDialog? = null
    private var systemControls: PlayerSystemControls? = null
    private var miniPlayerLayout: MiniPlayerLayout? = null
    private var inMiniPlayer = false
    private var enteringMiniPlayer = false
    private var openingAnotherScreen = false
    private var activePlaybackSpeed = 1f
    private var libVlcSpeedApplied = false
    private var docked = false
    private var expandingBrowseVideo = false
    private var compactHost: PlaybackBrowseActivity? = null
    private var browseReturnPage: WeakReference<PlaybackBrowseActivity>? = null
    private val floatingVideo: Boolean
        get() = inMiniPlayer || enteringMiniPlayer || docked || isInPictureInPictureMode
    private lateinit var chrome: FrameLayout
    private lateinit var loadingOverlay: LinearLayout
    private lateinit var recoveryActions: LinearLayout
    private lateinit var nextEpisodePanel: LinearLayout
    private lateinit var playbackHeading: TextView
    private var advanceEpisode: Runnable? = null
    private var selectingFile = false
    private var recoveryActive = false
    private val stall = PlaybackStallPolicy()
    private var stallRetryUsed = false
    private var stallAttemptUntil = 0L
    private var handoffToFrameMs: Long? = null
    private var playbackRequested = true
    private var videoOutputAvailable = false
    private lateinit var revealControlsSurface: View
    private lateinit var playbackToggle: ImageButton
    private lateinit var browseReleaseAction: Button
    private var episodePicker: AlertDialog? = null
    private var releaseVideos = emptyList<TorrentVideo>()
    private lateinit var seekFeedback: TextView
    private var visualPlaying: Boolean? = null
    private var pendingPlaying: Boolean? = null
    private var pendingUntilMs: Long = 0L
    /** Set only by an actual completion callback, never merely by opening a source. */
    private var completionPending = false
    private var replayDialogVisible = false
    private var replayCommitInFlight = false
    private var activeReplayAuth: PlaybackHistory.ReplayAuthorization? = null
    internal var activeReplayDialog: AlertDialog? = null

    private fun revokeReplayAuthorization() {
        activeReplayAuth?.revoke()
        activeReplayAuth = null
    }
    private var manualAudioSelected = false
    private var manualSubtitleSelected = false
    private var trackDialogVisible = false
    private val clearSeekCue = Runnable {
        if (::seekFeedback.isInitialized) seekFeedback.visibility = View.GONE
    }
    private lateinit var diagnosticPanel: LinearLayout
    private val hideChrome = Runnable {
        val exploration = (getSystemService(ACCESSIBILITY_SERVICE)
            as? android.view.accessibility.AccessibilityManager)?.isTouchExplorationEnabled == true
        // The loader is independent of controls. A buffering event must not
        // pin controls over the whole picture indefinitely.
        if (::chrome.isInitialized && !dragging && !trackDialogVisible && episodePicker?.isShowing != true &&
            sourceLookup?.isShowing != true && !exploration && !reportedBuffering && activePlaying()) {
            hideChromeNow()
        }
    }
    private var lib: LibVLC? = null
    private var player: MediaPlayer? = null
    private var localDescriptor: android.os.ParcelFileDescriptor? = null
    @Volatile private var transfer: TorrentPlaybackSession? = null
    @Volatile private var bridge: TorrentStreamServer? = null
    @Volatile private var visible = false
    @Volatile private var generation = 0
    private var playbackKey = ""
    private var restored = false
    private var resumePositionMs = 0L
    /** Media3 must not checkpoint while initial resume/first-frame seek is pending. */
    private var media3ResumeTargetMs = 0L
    private var media3SeekIssued = false
    private var media3FirstFrameRendered = false
    private var lastSaved = 0L
    private var dragging = false
    private var reportedBuffering = false
    private var startup = StartupProbe()
    private var preferredAudioApplied = false
    private var preferredSubtitlesApplied = false
    private val connectivity by lazy { getSystemService(android.net.ConnectivityManager::class.java) }
    private val networkChanges = object : android.net.ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: android.net.Network, properties: android.net.LinkProperties) {
            transfer?.networkChanged(listenInterfaces(properties))
        }
    }
    private val transportCallback = object : MediaSession.Callback() {
        override fun onPlay() { setPlaybackPlaying(true) }
        override fun onPause() { setPlaybackPlaying(false) }
        override fun onSeekTo(pos: Long) {
            if (canControlPlayback() && activeSeekable()) activeSeekTo(pos.coerceIn(0L, activeDuration()))
        }
        override fun onRewind() {
            if (canControlPlayback()) seekBy(-10_000L)
        }
        override fun onFastForward() {
            if (canControlPlayback()) seekBy(10_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        playerAppearance = SnapAppearance.current(this)
        playerPalette = playerAppearance.palette(this)
        setTheme(playerAppearance.style)
        super.onCreate(savedInstanceState)
        CrashRecorder.mark("PLAYER_ACTIVITY_CREATED")
        val parsedRequest = runCatching { PlaybackRequest.parse(intent.getStringExtra("request") ?: "") }
        if (parsedRequest.isFailure) {
            CrashRecorder.mark("PLAYER_REQUEST_INVALID")
            setContentView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 40, 24, 24)
                setBackgroundColor(playerPalette.surface)
                addView(label("SNAP player could not open this request. No torrent was started."))
                addView(controlButton("Back to SNAP") { finish() })
            })
            return
        }
        request = parsedRequest.getOrThrow()
        resumeConfirmedFile = intent.getBooleanExtra(EXTRA_RESUME_CONFIRMED_FILE, false)
        stallAttemptUntil = intent.getLongExtra(STALL_RETRY, 0L)
        stallRetryUsed = intent.hasExtra(STALL_RETRY)
        val surface = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            contentDescription = "SNAP immersive video player"
        }
        fullVideoHost = surface
        videoContents = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            // The window clips the picture. Insets still place the caption surfaces safely inside it.
            clipChildren = false
            clipToPadding = false
        }
        surface.addView(videoContents, FrameLayout.LayoutParams(-1, -1))
        videoLayout = VLCVideoLayout(this).apply {
            clipChildren = false
            findViewById<ViewGroup>(org.videolan.R.id.player_surface_frame)?.clipChildren = false
        }
        videoContents.addView(videoLayout, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        media3Layer = FrameLayout(this).apply {
            visibility = View.GONE
            clipChildren = false
        }
        videoContents.addView(media3Layer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        playerOverlays = FrameLayout(this)
        surface.addView(playerOverlays, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        surface.setOnApplyWindowInsetsListener { _, insets ->
            windowInsets = insets
            layoutVideoInsets()
            applyVideoZoom()
            insets
        }
        // Independent full-video touch target, BEHIND only the small active
        // control hit areas. Tap visible video to toggle all overlay controls.
        // Confirm singles before toggling; a double tap must not hide/show
        // controls and then seek as a second unrelated action.
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleChrome()
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean = true
            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_UP)
                    seekFromVideoDoubleTap(e.x, revealControlsSurface.width)
                return true
            }
            override fun onFling(
                down: MotionEvent?, up: MotionEvent, velocityX: Float, velocityY: Float,
            ): Boolean {
                val notificationEdge = maxOf(dp(48), windowInsets?.let(SnapWindow::topGestureInset) ?: 0)
                if (down == null || down.y < notificationEdge || !hasWindowFocus()) return false
                val distance = up.y - down.y
                if (distance > dp(64) && distance > kotlin.math.abs(up.x - down.x) * 1.3f &&
                    velocityY > dp(180)) return minimizeIntoSnap()
                return false
            }
        })
        var pinching = false
        var pinchFirst = -1
        var pinchSecond = -1
        var pinchSpan = 0f
        var zoomAtPinchStart: Float? = null
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        fun span(event: MotionEvent, first: Int, second: Int): Float = kotlin.math.hypot(
            event.getX(first) - event.getX(second), event.getY(first) - event.getY(second),
        )
        revealControlsSurface = View(this).apply {
            contentDescription = "Show or hide player controls"
            setOnClickListener { toggleChrome() } // Accessibility performClick
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> pinching = false
                    MotionEvent.ACTION_POINTER_DOWN -> if (!pinching) {
                        pinching = true
                        pinchFirst = event.getPointerId(0)
                        pinchSecond = event.getPointerId(1)
                        pinchSpan = span(event, 0, 1).coerceAtLeast(dp(8).toFloat())
                        zoomAtPinchStart = fillZoom
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        gestures.onTouchEvent(cancel)
                        cancel.recycle()
                    }
                    MotionEvent.ACTION_MOVE -> if (pinching && videoOutputAvailable && !floatingVideo) {
                        val first = event.findPointerIndex(pinchFirst)
                        val second = event.findPointerIndex(pinchSecond)
                        if (first >= 0 && second >= 0) {
                            val distance = span(event, first, second)
                            if (kotlin.math.abs(distance - pinchSpan) > touchSlop || fillZoom != zoomAtPinchStart) {
                                changeVideoZoom(pinchedFillZoom(zoomAtPinchStart, distance / pinchSpan, viewportFillScale()))
                            }
                        }
                    }
                }
                // A pinch's final finger lift is part of the pinch, never a seek or tap.
                if (!pinching) gestures.onTouchEvent(event)
                true
            }
        }
        playerOverlays.addView(revealControlsSurface, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        seekFeedback = label("").apply {
            tag = "snap.player.seek_feedback"
            gravity = Gravity.CENTER
            textSize = 15f
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = GradientDrawable().apply {
                setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(playerPalette.control, 130))
                cornerRadius = dp(22).toFloat()
            }
        }
        playerOverlays.addView(seekFeedback, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL,
        ))

        // The player chrome is an OVERLAY, not a vertically stacked panel.
        // Only top, center and bottom controls consume touch area.
        chrome = FrameLayout(this).apply { tag = "snap.player.controls" }
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(2), dp(8), dp(4))
        }
        playerTopBar = topBar
        topBar.addView(iconAction(R.drawable.ic_snap_chevron_down, "Back to browsing") {
            returnToBrowsing()
        })
        playbackHeading = label(request.title.removeSuffix(" · selected release")).apply {
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTypeface(null, Typeface.BOLD)
            textSize = 15f
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        }
        topBar.addView(playbackHeading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        saveOfflineAction = iconAction(android.R.drawable.stat_sys_download, "Save episode offline", ::saveCurrentEpisode)
            .apply { visibility = View.GONE }
        topBar.addView(saveOfflineAction)
        topBar.addView(iconAction(android.R.drawable.ic_menu_info_details, "Playback diagnostics", ::showDiagnostics))
        chrome.addView(topBar, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP,
        ))

        val transport = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        playerTransport = transport
        transport.addView(controlButton("−10") {
            seekWithFeedback(-10_000L)
            showChrome()
        }.apply {
            contentDescription = "Rewind 10 seconds"
            background = bareControlFeedback()
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        },
            LinearLayout.LayoutParams(dp(56), dp(48)).apply { marginEnd = dp(12) })
        playbackToggle = iconAction(android.R.drawable.ic_media_play, "Play or pause") {
            // A completed exact source can be waiting for Replay confirmation
            // BEFORE either decoder exists. Dispatch its terminal state first,
            // never interpret null players as permission to start playback.
            if (completionPending) {
                confirmCompletedReplay()
            } else setPlaybackPlaying(!(pendingPlaying ?: (media3?.wantsPlayback() ?: activePlaying())))
        }.apply {
            // Keep the UI-test ID static; Play/Pause accessibility changes at runtime.
            tag = "snap.player.play_pause"
            minimumWidth = dp(60)
            minimumHeight = dp(60)
            setPadding(dp(13), dp(13), dp(13), dp(13))
        }
        transport.addView(playbackToggle, LinearLayout.LayoutParams(dp(60), dp(60)))
        transport.addView(controlButton("+10") {
            seekWithFeedback(10_000L)
            showChrome()
        }.apply {
            contentDescription = "Forward 10 seconds"
            background = bareControlFeedback()
            setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
        },
            LinearLayout.LayoutParams(dp(56), dp(48)).apply { marginStart = dp(12) })
        chrome.addView(transport, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))

        val footer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), dp(6))
        }
        playerFooter = footer
        val timeline = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        clock = label("00:00").apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        remainingClock = label("—").apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
        }
        timeline.addView(clock)
        seek = SeekBar(this).apply {
            max = 1000
            progressTintList = ColorStateList.valueOf(playerPalette.accentTrack)
            thumbTintList = ColorStateList.valueOf(playerPalette.accent)
            secondaryProgressTintList = ColorStateList.valueOf(Color.rgb(203, 213, 224))
            progressBackgroundTintList = ColorStateList.valueOf(playerPalette.control)
            contentDescription = "Playback position"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) {
                    dragging = true
                    bar.secondaryProgress = 0
                    ui.removeCallbacks(hideChrome)
                }
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val duration = activeDuration()
                    if (duration <= 0 || !activeSeekable()) return
                    val target = duration * progress / bar.max
                    renderPlaybackTime(target, duration)
                    if (!dragging) {
                        activeSeekTo(target)
                        showChrome()
                    }
                }
                override fun onStopTrackingTouch(bar: SeekBar) {
                    if (activeSeekable()) activeDuration().takeIf { it > 0 }?.let {
                        activeSeekTo(it * bar.progress / bar.max)
                    }
                    dragging = false
                    showChrome()
                }
            })
        }
        timeline.addView(seek, LinearLayout.LayoutParams(0, dp(48), 1f))
        timeline.addView(remainingClock)
        footer.addView(timeline)
        val bottomActions = PlayerActionRow(this, controlButton("More") { })
        speedAction = controlButton(speedLabel(presentation.speed), ::showPlaybackSpeed).apply {
            contentDescription = "Playback speed"
        }
        bottomActions.addAction(speedAction)
        bottomActions.addAction(controlButton("Audio") {
            chooseTrack(false); showChrome()
        }.apply { contentDescription = "Audio language" })
        bottomActions.addAction(controlButton("Subtitles") {
            chooseTrack(true); showChrome()
        })
        if (request.localUri.isBlank()) {
            browseReleaseAction = controlButton("Episodes", ::promptBrowseReleaseFiles).apply {
                contentDescription = "Browse episodes"
                tag = "snap.player.other_videos"
                visibility = View.GONE
            }
            bottomActions.addAction(browseReleaseAction, priority = 2)
            bottomActions.addAction(controlButton("Sources", ::showSourceOptions), priority = 1)
        }
        footer.addView(bottomActions, LinearLayout.LayoutParams(-1, -2))
        chrome.addView(footer, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM,
        ))
        playerOverlays.addView(chrome, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        // A compact independent CENTER spinner replaces the permanent green
        // progress line and status strip. It never occupies video height.
        loadingOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(16), 0, dp(16), 0)
        }
        bufferProgress = ProgressBar(this).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            contentDescription = "Video buffering"
        }
        status = label("Preparing video…").apply {
            textSize = 15f
            maxWidth = dp(340)
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
            visibility = View.GONE
        }
        loadingOverlay.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            addView(bufferProgress, LinearLayout.LayoutParams(dp(22), dp(22)))
            addView(status, LinearLayout.LayoutParams(-2, -2))
        })
        recoveryActions = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        loadingOverlay.addView(recoveryActions)
        playerOverlays.addView(loadingOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER,
        ))
        nextEpisodePanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(playerPalette.surface)
            }
        }
        playerOverlays.addView(nextEpisodePanel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.END or Gravity.CENTER_VERTICAL,
        ).apply { marginEnd = dp(20) })
        // Diagnostic snapshots are retained locally but NEVER added to video.
        fileDetails = label("Torrent file metadata pending")
        transferDetails = label("Transfer statistics pending")
        diagnosticPanel = LinearLayout(this)
        landscapeNotice = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(16), dp(20), dp(16))
            setBackgroundColor(Color.BLACK)
            isClickable = true
            visibility = View.GONE
            addView(label("Rotate to landscape or expand this window to watch.").apply {
                gravity = Gravity.CENTER
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
            addView(controlButton("Back to browsing", ::returnToBrowsing))
        }
        surface.addView(landscapeNotice, FrameLayout.LayoutParams(-1, -1))
        SnapWindow.configure(window)
        setContentView(surface)
        surface.requestApplyInsets()
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::returnToBrowsing,
            )
        }
        inMiniPlayer = isInPictureInPictureMode
        updateFloatingOverlays()
        surface.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            updateLandscapePlayback()
            applyVideoZoom()
            refreshMiniPlayer()
        }
        playerOverlays.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layoutPlaybackStatus() }
        showChrome()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    @Deprecated("Native Activity Back navigation")
    override fun onBackPressed() = returnToBrowsing()

    private fun returnToBrowsing() {
        if (!minimizeIntoSnap()) finish()
    }

    private fun minimizeIntoSnap(): Boolean {
        // A confirmed episode can prepare in the compact player before its first frame arrives.
        if (!visible || playbackHidden || isFinishing || openingAnotherScreen || floatingVideo || selectingFile ||
            checkpoint?.let(history::isActive) != true ||
            replayDialogVisible || trackDialogVisible || controlsDialog?.isShowing == true ||
            episodePicker?.isShowing == true || sourceLookup?.isShowing == true) return false
        val browser = PlaybackBrowseActivity.lastBrowserIn(taskId)
        browseReturnPage = browser?.let(::WeakReference)
        // Android must see the in-app navigation as a normal activity change.
        if (supportsMiniPlayer) runCatching { setPictureInPictureParams(miniPlayerGeometry(false).params()) }
        miniPlayerLayout = null
        docked = true
        compactPlayer = WeakReference(this)
        updateFloatingOverlays()
        rescheduleNextEpisode(false)
        val destination = Intent(this, browser?.javaClass ?: MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        if (runCatching { startActivity(destination) }.isFailure) {
            restoreFromBrowser()
            return false
        }
        return true
    }

    internal fun showInBrowser(host: PlaybackBrowseActivity) {
        if (!docked || !visible || host.taskId != taskId || isFinishing) return
        if (compactHost !== host) {
            compactHost?.unmountPlayback(this)
            compactHost = host
            host.mountPlayback(this, videoContents)
            media3?.refreshVideoSurface()
            applyVideoZoom()
        }
        setPlaybackHidden(false)
        updateSystemControls()
    }

    internal fun isBrowseReturnPage(host: PlaybackBrowseActivity): Boolean = browseReturnPage?.get() === host

    internal fun expandFromBrowser(host: PlaybackBrowseActivity) {
        if (compactHost !== host || !docked || expandingBrowseVideo) return
        expandingBrowseVideo = true
        val destination = Intent(host, PlayerActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_USER_ACTION)
        if (runCatching { host.startActivity(destination) }.isFailure) expandingBrowseVideo = false
    }

    internal fun browserStopped(host: PlaybackBrowseActivity) {
        if (compactHost === host && !expandingBrowseVideo) setPlaybackHidden(true)
    }

    internal fun browserDestroyed(host: PlaybackBrowseActivity) {
        if (compactHost !== host) return
        browserStopped(host)
        host.unmountPlayback(this)
        compactHost = null
    }

    internal fun toggleFromBrowser() {
        setPlaybackPlaying(!(pendingPlaying ?: (media3?.wantsPlayback() ?: activePlaying())))
    }

    internal fun closeBrowserPlayback() {
        if (docked) closePlayback()
    }

    private fun closePlayback() {
        if (docked) detachFromBrowser()
        stopPlayback()
        finish()
    }

    private fun detachFromBrowser() {
        if (compactPlayer?.get() === this) compactPlayer = null
        docked = false
        expandingBrowseVideo = false
        browseReturnPage = null
        compactHost?.unmountPlayback(this)
        compactHost = null
    }

    private fun restoreFromBrowser() {
        detachFromBrowser()
        val parent = videoContents.parent as? ViewGroup
        if (parent !== fullVideoHost) {
            parent?.removeView(videoContents)
            fullVideoHost.addView(videoContents, 0, FrameLayout.LayoutParams(-1, -1))
            media3?.refreshVideoSurface()
        }
        updateFloatingOverlays()
        SnapWindow.hideBars(window)
        showChrome()
        updateSystemControls()
    }

    override fun onResume() {
        super.onResume()
        refreshPlayerAppearance()
        if (docked && !isInPictureInPictureMode) restoreFromBrowser()
        if (::playerOverlays.isInitialized && !floatingVideo) playerOverlays.visibility = View.VISIBLE
    }

    private fun refreshPlayerAppearance() {
        val current = SnapAppearance.current(this)
        if (current == playerAppearance) return
        playerAppearance = current
        playerPalette = current.palette(this)
        setTheme(current.style)
        if (::seek.isInitialized) {
            seek.progressTintList = ColorStateList.valueOf(playerPalette.accentTrack)
            seek.thumbTintList = ColorStateList.valueOf(playerPalette.accent)
            seek.progressBackgroundTintList = ColorStateList.valueOf(playerPalette.control)
        }
        if (::seekFeedback.isInitialized) {
            (seekFeedback.background as? GradientDrawable)?.setColor(
                androidx.core.graphics.ColorUtils.setAlphaComponent(playerPalette.control, 130))
        }
        for (control in themedControls.keys.toList()) control.background = controlSurface(24)
    }

    override fun onPause() {
        // The framework can expose PiP before the transition callback arrives.
        // Keep the outgoing frame video-only when automatic PiP is armed.
        if (::playerOverlays.isInitialized && (floatingVideo || automaticMiniPlayerReady()))
            playerOverlays.visibility = View.GONE
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::chrome.isInitialized && !floatingVideo) SnapWindow.hideBars(window)
        // An Android prompt can cover the countdown. Give viewers time to
        // choose after the player becomes interactive again.
        rescheduleNextEpisode(hasFocus)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::fullVideoHost.isInitialized) {
            updateFloatingOverlays()
            fullVideoHost.requestApplyInsets()
        }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < 31 && automaticMiniPlayerReady()) {
            enterMiniPlayer()
        }
    }

    override fun onPictureInPictureUiStateChanged(state: PictureInPictureUiState) {
        super.onPictureInPictureUiStateChanged(state)
        if (Build.VERSION.SDK_INT >= 35 && state.isTransitioningToPip) {
            enteringMiniPlayer = true
            updateFloatingOverlays()
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, config: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, config)
        enteringMiniPlayer = false
        inMiniPlayer = isInPictureInPictureMode
        updateFloatingOverlays()
        rescheduleNextEpisode(hasWindowFocus())
        if (visible && !inMiniPlayer && ::chrome.isInitialized) {
            miniPlayerLayout = null
            SnapWindow.hideBars(window)
            showChrome()
            refreshMiniPlayer()
        }
    }

    private fun updateFloatingOverlays() {
        if (!::playerOverlays.isInitialized) return
        playerOverlays.visibility = if (floatingVideo) View.GONE else View.VISIBLE
        layoutVideoInsets()
        updateLandscapePlayback()
        applyVideoZoom()
        if (floatingVideo) {
            ui.removeCallbacks(hideChrome)
            ui.removeCallbacks(clearSeekCue)
            seekFeedback.visibility = View.GONE
        }
    }

    private fun layoutVideoInsets() {
        val insets = windowInsets ?: return
        val video = if (floatingVideo) Rect() else SnapWindow.cutoutArea(insets)
        val edgeX = maxOf(video.left, video.right)
        val edgeY = maxOf(video.top, video.bottom)
        SnapWindow.pad(videoContents, edgeX, edgeY, edgeX, edgeY)

        val controls = SnapWindow.contentInsets(insets, fullVideoHost)
        SnapWindow.pad(playerTopBar, controls.left + dp(8), controls.top + dp(2), controls.right + dp(8), dp(4))
        SnapWindow.pad(playerFooter, controls.left + dp(12), 0, controls.right + dp(12),
            SnapWindow.bottomControlInset(insets, controls.bottom) + dp(4))
        SnapWindow.pad(loadingOverlay, edgeX + dp(16), 0, edgeX + dp(16), 0)
        val nextParams = nextEpisodePanel.layoutParams as FrameLayout.LayoutParams
        val end = if (playerOverlays.layoutDirection == View.LAYOUT_DIRECTION_RTL) controls.left else controls.right
        val nextMargin = end + dp(12)
        if (nextParams.marginEnd != nextMargin) {
            nextParams.marginEnd = nextMargin
            nextEpisodePanel.layoutParams = nextParams
        }
        layoutPlaybackStatus()
    }

    private fun layoutPlaybackStatus() {
        val loading = loadingOverlay.visibility == View.VISIBLE
        val inline = loading && chrome.visibility == View.VISIBLE && recoveryActions.visibility != View.VISIBLE
        val belowTransport = playerTransport.bottom + dp(4)
        val roomBelowTransport = playerFooter.top - belowTransport
        val placeBelow = inline && roomBelowTransport >= maxOf(dp(22), loadingOverlay.measuredHeight)
        playerTransport.visibility = if (loading && !placeBelow) View.INVISIBLE else View.VISIBLE
        val params = loadingOverlay.layoutParams as FrameLayout.LayoutParams
        val gravity = if (placeBelow) Gravity.TOP or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        val top = if (placeBelow) belowTransport else 0
        if (params.gravity != gravity || params.topMargin != top) {
            params.gravity = gravity
            params.topMargin = top
            loadingOverlay.layoutParams = params
        }
    }

    private fun canPresentPlayback(): Boolean {
        if (playbackHidden) return false
        if (floatingVideo) return true
        if (fullVideoHost.height <= 0 || fullVideoHost.width <= fullVideoHost.height) return false
        val displayId = fullVideoHost.display?.displayId ?: return false
        val display = displays?.getDisplay(displayId) ?: return false
        val mode = display.mode
        // A portrait display can letterbox this activity with a landscape configuration.
        return when (display.rotation) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> mode.physicalHeight > mode.physicalWidth
            else -> mode.physicalWidth > mode.physicalHeight
        }
    }

    private fun updateLandscapePlayback() {
        val ready = canPresentPlayback()
        val showNotice = !playbackHidden && !ready && fullVideoHost.width > 0 && fullVideoHost.height > 0
        landscapeNotice.visibility = if (showNotice) View.VISIBLE else View.GONE
        videoContents.visibility = if (ready) View.VISIBLE else View.INVISIBLE
        playerOverlays.importantForAccessibility = if (showNotice) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (!ready) {
            if (presentationBlockedSince == 0L) {
                presentationBlockedSince = SystemClock.elapsedRealtime()
                startup.setWaitingPaused(true)
                stall.reset()
                rescheduleNextEpisode(false)
            }
            if (resumeAfterPresentation == null && (media3 != null || player != null)) {
                resumeAfterPresentation = playbackWantsPip()
                pendingPlaying = null
                watchSample = null
                if (media3 != null) media3?.pause() else player?.pause()
                updateSystemControls()
            }
            return
        }

        if (presentationBlockedSince != 0L) {
            if (stallAttemptUntil != 0L) stallAttemptUntil += SystemClock.elapsedRealtime() - presentationBlockedSince
            presentationBlockedSince = 0L
            startup.setWaitingPaused(false)
            rescheduleNextEpisode(hasWindowFocus())
        }
        val resume = resumeAfterPresentation
        resumeAfterPresentation = null
        if (resume == true && !completionPending && !recoveryActive && !openingAnotherScreen) {
            if (media3 != null) media3?.play() else player?.play()
        }
        val queued = pendingDecoderOpen ?: return
        pendingDecoderOpen = null
        if (!visible || isFinishing || queued.generation != generation || !history.isActive(queued.session)) return
        runCatching { openPlayer(queued.uri, queued.session, queued.selected, queued.handle) }.onFailure {
            nativeCycle?.ticket?.let(::endNativeTicketOffUi)
            showFailure(IllegalStateException("Could not open the selected episode."), queued.generation)
        }
    }

    private fun setPlaybackHidden(hidden: Boolean) {
        if (!visible || playbackHidden == hidden) return
        playbackHidden = hidden
        if (hidden && restored && videoOutputAvailable && !replayCommitInFlight) {
            val position = activePosition()
            val duration = activeDuration()
            checkpoint?.let { session -> enqueueHistoryWrite { history.save(session, position, duration) } }
        }
        updateLandscapePlayback()
        ui.removeCallbacks(tick)
        if (!hidden) ui.post(tick)
        refreshMiniPlayer()
    }

    private fun rescheduleNextEpisode(hasFocus: Boolean) {
        advanceEpisode?.let { advance ->
            ui.removeCallbacks(advance)
            if (hasFocus && visible && !floatingVideo && canPresentPlayback()) ui.postDelayed(advance, NEXT_EPISODE_DELAY_MS)
        }
    }

    private fun canControlPlayback(): Boolean = canPresentPlayback() && hasControllablePlayback()

    private fun hasControllablePlayback(): Boolean =
        visible && !playbackHidden && !isFinishing && !openingAnotherScreen && !recoveryActive && !completionPending &&
            (media3 != null || player != null) && checkpoint?.let(history::isActive) == true

    private fun canEnterMiniPlayer(): Boolean = supportsMiniPlayer && canControlPlayback() &&
        videoOutputAvailable && !floatingVideo && !selectingFile && !replayDialogVisible &&
        !trackDialogVisible && controlsDialog?.isShowing != true &&
        episodePicker?.isShowing != true && sourceLookup?.isShowing != true

    private fun automaticMiniPlayerReady(): Boolean = canEnterMiniPlayer() && presentation.automaticMiniPlayer &&
        playbackWantsPip()

    // A surface move can briefly stop rendering while the same episode is
    // still meant to play. Keep automatic PiP armed until the viewer pauses.
    private fun playbackWantsPip(): Boolean =
        pendingPlaying ?: (media3?.wantsPlayback() ?: playbackRequested)

    private fun videoAspectRatio(): Float? =
        media3?.videoAspectRatio() ?: player?.currentVideoTrack?.let {
            val pixelAspect = if (it.sarNum > 0 && it.sarDen > 0) it.sarNum.toFloat() / it.sarDen else 1f
            if (it.height > 0) it.width * pixelAspect / it.height else null
        }

    private fun miniPlayerGeometry(automatic: Boolean): MiniPlayerLayout {
        val videoView = if (media3 != null) media3Layer else videoLayout
        val zoomed = fillZoom != null && !floatingVideo
        val bounds = Rect().takeIf { (if (zoomed) fullVideoHost else videoView).getGlobalVisibleRect(it) }
        return MiniPlayerLayout.from(automatic, videoAspectRatio(), bounds, zoomed)
    }

    private fun refreshMiniPlayer() {
        if (!::playerOverlays.isInitialized || !supportsMiniPlayer || floatingVideo) return
        val layout = miniPlayerGeometry(automaticMiniPlayerReady())
        if (layout == miniPlayerLayout) return
        if (runCatching { setPictureInPictureParams(layout.params()) }.isSuccess) miniPlayerLayout = layout
    }

    private fun enterMiniPlayer() {
        if (!canEnterMiniPlayer()) return
        val params = miniPlayerGeometry(automatic = false).params()
        miniPlayerLayout = null
        enteringMiniPlayer = true
        updateFloatingOverlays()
        if (runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)) return
        enteringMiniPlayer = false
        updateFloatingOverlays()
    }

    private fun openPlayerDestination(destination: Intent) {
        openingAnotherScreen = true
        refreshMiniPlayer()
        startActivity(destination)
    }

    private fun handOffPlayback(destination: Intent) {
        episodePrefetchGeneration++
        openPlayerDestination(destination.putExtra(HANDOFF, SystemClock.elapsedRealtime()))
        nativeCycle?.cancelPendingReads()
        finish()
    }

    private fun setPlaybackPlaying(playing: Boolean) {
        if (!canControlPlayback()) return
        playbackRequested = playing
        if (!playing) {
            stall.reset()
            watchSample = null
            communityWatchSample.breakSample()
            if (!recoveryActive) loadingOverlay.visibility = View.GONE
        }
        pendingPlaying = playing
        pendingUntilMs = SystemClock.uptimeMillis() + 900L
        renderPlayPause(playing, animate = true)
        val modern = media3
        if (playing) {
            if (modern != null) modern.play() else player?.play()
        } else {
            if (modern != null) modern.pause() else player?.pause()
        }
        showChrome()
        updateSystemControls()
    }

    private fun updateSystemControls() {
        refreshMiniPlayer()
        if (!visible) return
        val ready = videoOutputAvailable && (media3 != null || player != null)
        val requested = pendingPlaying ?: (media3?.wantsPlayback() ?: playbackRequested)
        val canToggle = ready && canControlPlayback()
        compactHost?.updatePlayback(
            this, playbackHeading.text, ready && requested, canToggle,
            when {
                recoveryActive -> "Playback interrupted"
                completionPending -> "Finished"
                !ready -> "Preparing video…"
                reportedBuffering && requested -> "Buffering…"
                !requested -> "Paused"
                else -> ""
            },
            canToggle && presentation.automaticMiniPlayer && playbackWantsPip(), videoAspectRatio(),
        )
        if (!ready) return
        val controls = systemControls ?: PlayerSystemControls(this, transportCallback, ui).also { systemControls = it }
        controls.update(
            playbackHeading.text.toString().replace('\n', ' '), activeDuration(), activePosition(), activePlaybackSpeed,
            playing = (pendingPlaying ?: activePlaying()) && requested,
            buffering = reportedBuffering && requested && !recoveryActive,
            seekable = activeSeekable(), finished = completionPending || recoveryActive,
        )
    }

    override fun onStart() {
        super.onStart()
        CrashRecorder.mark("PLAYER_ON_START")
        if (!::request.isInitialized) return
        if (!observingDisplay) displays?.let {
            it.registerDisplayListener(displayListener, ui)
            observingDisplay = true
        }
        if (visible) {
            setPlaybackHidden(false)
            return
        }
        inMiniPlayer = isInPictureInPictureMode
        enteringMiniPlayer = false
        updateFloatingOverlays()
        val pinnedHash = intent.getStringExtra(PACK_HASH)
        val key = LocalLibraryStore.sourceKeyFor(request)
        offlineMedia = key?.takeIf { pinnedHash != null || resumeConfirmedFile }?.let(downloads::ready)
            ?.takeIf { row ->
                (request.malId <= 0 || request.malId == row.file.request.malId) &&
                    (pinnedHash == null || row.file.hash.equals(pinnedHash, true) &&
                        row.file.video.path == intent.getStringExtra(PACK_PATH) &&
                        row.file.video.size == intent.getLongExtra(PACK_LENGTH, -1))
            }
        if (intent.getBooleanExtra(OFFLINE_ONLY, false) && offlineMedia == null) {
            status.visibility = View.VISIBLE
            status.text = "This offline file is missing. Open Downloads to save it again."
            bufferProgress.visibility = View.GONE
            return
        }
        if (request.localUri.isBlank() && offlineMedia == null) {
            val disclosure = TorrentPeerDisclosure(this)
            if (!disclosure.isAcknowledged) {
                loadingOverlay.visibility = View.GONE
                val ticket = generation
                peerDisclosureDialog = disclosure.show(this, onContinue = {
                    if (ticket == generation && !isFinishing && !isDestroyed) {
                        peerDisclosureDialog = null
                        startPlayback()
                    }
                }, onCancel = { finish() })
                return
            }
        }
        startPlayback()
    }

    private fun startPlayback() {
        // An old History intent is NOT a fresh Replay confirmation on recreation.
        intent.removeExtra("explicit_replay")
        activePlayer?.get()?.takeIf { it !== this }?.closePlayback()
        activePlayer = WeakReference(this)
        if (worker.isShutdown) worker = Executors.newSingleThreadExecutor()
        openingAnotherScreen = false
        pendingDecoderOpen = null
        visible = true
        playbackHidden = false
        watchingReported = false
        watchSample = null
        communityWatchSample.reset()
        communityMatchChecked = false
        watchAdvanceMs = 0L
        completionPending = false
        seek.secondaryProgress = 0
        selectedFileDownloaded = false
        dismissNextEpisode()
        selectingFile = false
        recoveryActive = false
        stall.reset()
        playbackRequested = true
        videoOutputAvailable = false
        playbackToggle.isEnabled = true
        recoveryActions.visibility = View.GONE
        if (intent.hasExtra(HANDOFF)) {
            status.text = "Getting this episode ready…"
            status.visibility = View.VISIBLE
            bufferProgress.visibility = View.VISIBLE
            loadingOverlay.visibility = View.VISIBLE
        }
        releaseVideos = emptyList()
        upcomingPrepared = null
        upcomingAttempted = null
        packWarmup = null
        pendingPackWarmup = null
        packWarmupRetryAt = 0L
        catalogLoading = false
        saveOfflineAction.visibility = View.GONE
        if (::browseReleaseAction.isInitialized) browseReleaseAction.visibility = View.GONE
        replayDialogVisible = false
        replayCommitInFlight = false
        activeReplayAuth = null
        activeReplayDialog = null
        media3ResumeTargetMs = 0L
        media3SeekIssued = false
        media3FirstFrameRendered = false
        lastSaved = 0L
        startup = StartupProbe()
        if (presentationBlockedSince != 0L) startup.setWaitingPaused(true)
        // One compatibility-only escalation is allowed per new playback lifecycle.
        fallbackGate = ProductionFallbackGate()
        runCatching { connectivity.registerDefaultNetworkCallback(networkChanges) }
        val ticket = ++generation
        refreshMiniPlayer()
        val offline = offlineMedia
        if (offline != null) {
            openOffline(offline, ticket)
        } else if (request.localUri.isNotBlank()) {
            playbackKey = "local." + java.security.MessageDigest.getInstance("SHA-256")
                .digest(request.localUri.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
            CrashRecorder.mark("PLAYER_LOCAL_OPEN")
            val session = history.begin(playbackKey, request)
            checkpoint = session
            historyWorker.execute {
                val resume = try {
                    history.resume(session.key)
                } catch (_: Exception) {
                    showFailure(IllegalStateException("Could not read playback history."), ticket)
                    return@execute
                }
                ui.post {
                    if (visible && ticket == generation && history.isActive(session)) {
                        startWithHistory(session, resume) { openPlayer(session.request.localUri, session) }
                    }
                }
            }
        } else {
            history.beginSelection()
            startup.mark(StartupStage.METADATA_REQUESTED)
            loadingOverlay.visibility = View.VISIBLE
            bufferProgress.visibility = View.VISIBLE
            status.visibility = View.VISIBLE
            status.text = "Preparing source…"
            val cycle = NativeCycle(worker).also { nativeCycle = it }
            cycle.executor.execute {
                try {
                    // Identify the cache writer before starting a native manager.
                    if (!visible || ticket != generation || nativeCycle !== cycle) return@execute
                    val root = torrentWorkRoot()
                    val knownHash = request.magnet.takeIf { resumeConfirmedFile || intent.hasExtra(PACK_HASH) }
                        ?.takeIf(String::isNotBlank)?.let(PlaybackPolicy::magnetHash)
                    val cachedImport = knownHash?.takeIf { request.torrentUri.isNotBlank() }
                        ?.let { TorrentPlaybackSession.cachedMetadata(root, it) }
                    val torrentData = cachedImport ?: request.torrentUri.takeIf(String::isNotBlank)?.let { uri ->
                        try {
                            requireNotNull(contentResolver.openInputStream(Uri.parse(uri))) {
                                "Could not open the torrent file"
                            }.use { readBounded(it, 4_194_304) }
                        } catch (failure: Exception) {
                            if (!resumeConfirmedFile || request.magnet.isBlank() || failure is InterruptedException) {
                                throw failure
                            }
                            null // A removed import can still resolve the original confirmed hash.
                        }
                    }
                    val sourceHash = if (torrentData != null) TorrentPlaybackSession.infoHash(torrentData)
                        else PlaybackPolicy.magnetHash(request.magnet)
                    val sourceCache = TorrentPlaybackSession.sourceCache(root, sourceHash)
                    val attempt = NativeCacheAdmission.reserveWhenAvailable(
                        sourceCache,
                        isCurrent = { visible && ticket == generation && nativeCycle === cycle },
                        onWaiting = {
                            ui.post {
                                if (visible && ticket == generation && nativeCycle === cycle) {
                                    status.text = "Switching sources… Use Back to cancel."
                                }
                            }
                        },
                        allowSourceOverlap = true,
                    ) ?: return@execute
                    if (attempt.verdict != NativeCacheAdmission.Verdict.GRANTED) {
                        showNativeAdmissionBlocked(ticket)
                        return@execute
                    }
                    val admission = requireNotNull(attempt.ticket)
                    cycle.ticket = admission // visible to onStop even before JNI.
                    if (!visible || ticket != generation || nativeCycle !== cycle) {
                        admission.endPlayback()
                        return@execute
                    }
                    ui.post {
                        if (visible && ticket == generation)
                            status.text = "Resolving torrent metadata (normally up to 30 seconds)…"
                    }
                    val settings = TorrentPlaybackSession.networkSettings(listenInterfaces(
                        connectivity.activeNetwork?.let { connectivity.getLinkProperties(it) }))
                    if (!visible || ticket != generation || nativeCycle !== cycle) {
                        admission.endPlayback()
                        return@execute
                    }
                    CrashRecorder.mark("TORRENT_ENGINE_CONSTRUCT")
                    val engine = admission.constructNativeSession(sourceCache) {
                        TorrentPlaybackSession(root, settings, NyaaNetworkSettings(this).route(), sourceHash)
                    }
                    cycle.engine = engine
                    // Do not publish mutable Activity state from a worker.
                    // A completed old ticket could otherwise be followed by
                    // an obsolete transfer assignment over a new generation.
                    if (!visible || ticket != generation || nativeCycle !== cycle) {
                        admission.endPlayback()
                        return@execute
                    }
                    CrashRecorder.mark("TORRENT_METADATA_BEGIN")
                    // The constructor's admission guard is no longer active.
                    // Metadata processing can create directories/write cache:
                    // retain D05's native-operation pin until it truly exits.
                    // A concurrent onStop requests end immediately, but D05
                    // cannot finalize this cache root while the pin is live.
                    val (videos, files) = admission.withTorrentStartup(engine) {
                        val playable = if (torrentData != null) engine.prepareTorrent(torrentData, sourceHash)
                            else engine.prepare(request.magnet, request.metadataUrl.ifBlank { null })
                        playable to engine.metadataFiles()
                    }
                    if (!visible || ticket != generation || nativeCycle !== cycle) {
                        admission.endPlayback()
                        return@execute
                    }
                    startup.mark(StartupStage.METADATA_READY)
                    CrashRecorder.mark("TORRENT_METADATA_READY")
                    ui.post {
                        if (visible && ticket == generation && nativeCycle === cycle && !recoveryActive) {
                            transfer = engine
                            chooseFile(engine, videos, files, ticket)
                        } else {
                            // D05 retains the old native session until its
                            // real teardown acknowledgement, never this UI.
                            endNativeTicketOffUi(admission)
                        }
                    }
                } catch (_: InterruptedException) {
                    cycle.ticket?.endPlayback()
                    if (visible && ticket == generation) {
                        showFailure(IllegalStateException("Source loading was interrupted. Try opening it again."), ticket)
                    }
                } catch (e: Exception) {
                    cycle.ticket?.endPlayback()
                    showFailure(e, ticket)
                } catch (_: LinkageError) {
                    cycle.ticket?.endPlayback()
                    showFailure(IllegalStateException("Native playback library could not load"), ticket)
                }
            }
        }
        ui.post(tick)
    }

    private fun openOffline(offline: OfflineDownload, ticket: Int) {
        history.beginSelection()
        val file = offline.file
        val uri = Uri.fromFile(downloads.mediaFile(offline)).toString()
        historyWorker.execute {
            val result = runCatching {
                val candidate = TorrentFileCandidate(file.video.index, file.video.path, file.video.size)
                val session = requireNotNull(history.prepareTorrent(
                    file.request, file.hash, listOf(candidate), file.video.index, true,
                ))
                session to history.resume(session.key)
            }
            ui.post {
                if (!visible || ticket != generation) return@post
                val (session, resume) = result.getOrElse {
                    showPlaybackRecovery("This download could not be opened.")
                    return@post
                }
                if (!history.activateSelection(session)) return@post
                checkpoint = session
                playbackKey = session.key
                request = session.request
                // Offline history keeps the torrent file key used by streaming.
                resumeConfirmedFile = true
                intent.putExtra("request", request.json()).putExtra(EXTRA_RESUME_CONFIRMED_FILE, true)
                releaseVideos = downloads.entries().filter { it.file.hash == file.hash &&
                    downloads.ready(it.file.key) != null }.map { it.file.video }.distinct()
                selectedFileDownloaded = true
                loadEpisodeCatalog(session)
                updateEpisodeEntry()
                startWithHistory(session, resume) { openPlayer(uri, session) }
            }
        }
    }

    /** A source rejection needs D05 cleanup even while this Activity remains visible.
     * Do not dispatch onto its stoppable worker or close JNI from the UI thread.
     */
    private fun endNativeTicketOffUi(admission: NativeCacheAdmission.Ticket) {
        // This executor is independent of Activity worker.shutdownNow().
        // D05's native finalizer is a separate owner-owned thread.
        Thread({ admission.endPlayback() }, "SNAP-D04-native-end").start()
    }

    private fun abandonUnconfirmedSource(ticket: Int) {
        if (!visible || ticket != generation) return
        val admission = nativeCycle?.ticket ?: return
        endNativeTicketOffUi(admission)
    }

    private fun chooseFile(
        engine: TorrentPlaybackSession, videos: List<TorrentVideo>,
        files: List<TorrentFileCandidate>, ticket: Int, attemptResume: Boolean = resumeConfirmedFile,
        checkRemembered: Boolean = true,
    ) {
        if (!visible || ticket != generation || transfer !== engine || recoveryActive) return
        if (videos.isEmpty()) {
            abandonUnconfirmedSource(ticket)
            showPlaybackRecovery("This release has no playable video.")
            return
        }
        // Only metadata-verified video entries can be browsed; never infer an episode.
        val episodeNames = videos.associate { it.index to TorrentEpisodeOrder.episode(it.path) }
        val sorted = videos.sortedWith(compareBy<TorrentVideo> { episodeNames[it.index]?.season ?: 0 }
            .thenBy { episodeNames[it.index]?.number ?: Int.MAX_VALUE }.thenBy {
            it.path.substringAfterLast('/').lowercase(java.util.Locale.ROOT)
        }.thenBy { it.path }.thenBy { it.index })
        releaseVideos = sorted
        val matched = sorted.indexOfFirst { it.index == request.fileIndex }
        if (matched >= 0 && engine.hash.equals(intent.getStringExtra(PACK_HASH), ignoreCase = true) &&
            sorted[matched].path == intent.getStringExtra(PACK_PATH) &&
            sorted[matched].size == intent.getLongExtra(PACK_LENGTH, -1L)) {
            startVideo(engine, sorted[matched], files, ticket)
            return
        }
        if (attemptResume && matched >= 0) {
            startVideo(engine, sorted[matched], files, ticket) {
                chooseFile(engine, sorted, files, ticket, attemptResume = false)
            }
            return
        }
        // A tap on a release already selects its sole playable file. A pack
        // still needs a clear episode match or previous exact-file selection.
        sorted.singleOrNull()?.let { video ->
            startVideo(engine, video, files, ticket)
            return
        }
        val suggested = TorrentEpisodeOrder.suggestedIndex(
            sorted.map { TorrentFileCandidate(it.index, it.path, it.size) },
            request.episodeHint, MalReleaseScope.forAnime(request.malId),
        )?.let { index -> sorted.single { it.index == index } }
        if (suggested != null && request.reviewedEpisodeFor(suggested.path) == request.episodeHint) {
            startVideo(engine, suggested, files, ticket)
            return
        }
        if (checkRemembered && request.episodeHint == 0) {
            val selectionRequest = request
            val hash = engine.hash
            historyWorker.execute {
                val previous = runCatching { history.rememberedTorrentFile(selectionRequest, hash, sorted) }.getOrNull()
                ui.post {
                    if (!visible || ticket != generation || transfer !== engine || recoveryActive) return@post
                    if (previous != null) startVideo(engine, previous, files, ticket)
                    else chooseFile(engine, sorted, files, ticket, attemptResume = false, checkRemembered = false)
                }
            }
            return
        }
        selectingFile = true
        loadingOverlay.visibility = View.GONE
        val picker = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Choose an episode")
            .setSingleChoiceItems(
                sorted.map { file ->
                    "${file.path} (${file.size / 1_048_576} MiB)" +
                        request.reviewedEpisodeFor(file.path)?.let { "\nMyAnimeList episode $it" }.orEmpty()
                }.toTypedArray(),
                suggested?.let(sorted::indexOf) ?: matched,
            ) { dialog, choice ->
                dialog.dismiss()
                startVideo(engine, sorted[choice], files, ticket)
            }
            .setNegativeButton("Choose another source") { _, _ ->
                abandonUnconfirmedSource(ticket)
                finish()
            }
            .setNeutralButton("Download") { _, _ ->
                fun save(file: TorrentVideo) {
                    val exact = request.copy(
                        magnet = request.magnet.ifBlank { "magnet:?xt=urn:btih:${engine.hash}" },
                        fileIndex = file.index,
                    )
                    queueForOffline(ConfirmedEpisodeFile(exact, file))
                    abandonUnconfirmedSource(ticket)
                    openPlayerDestination(Intent(this, DownloadsActivity::class.java))
                    finish()
                }
                AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                    .setTitle("Download an episode")
                    .setItems(sorted.map { it.path }.toTypedArray()) { _, index -> save(sorted[index]) }
                    .setNegativeButton("Cancel") { _, _ -> chooseFile(engine, sorted, files, ticket, checkRemembered = false) }
                    .setOnCancelListener { chooseFile(engine, sorted, files, ticket, checkRemembered = false) }
                    .show()
            }
            .setOnCancelListener {
                abandonUnconfirmedSource(ticket)
                finish()
            }
            .setOnDismissListener { selectingFile = false }
        picker.show()
    }

    private fun showSourceOptions() {
        if (!visible) return
        val actions = linkedMapOf<String, () -> Unit>()
        if (request.malId > 0) actions["Find another release"] = ::openOtherReleases
        actions["Open a magnet link"] = ::openReplacementMagnet
        if (request.malId > 0 && selectedForPlayback != null) {
            actions["Set MyAnimeList episode"] = ::showMalEpisodePicker
            val report = selectedForPlayback?.let { EpisodeSignal.forPlayback(request, it, wrongEpisode = true) }
            if (BuildConfig.SNAP_COMMUNITY_SIGNALS && report != null) {
                actions["Report wrong episode"] = {
                    showPlayerDialog(AlertDialog.Builder(this).setTitle("Report wrong episode?")
                        .setMessage("SNAP sends the anime ID, episode, public torrent hash and file number for review.")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Report") { _, _ ->
                            if (episodeSignals.enqueue(report)) android.widget.Toast
                                .makeText(this, "Report queued for review", android.widget.Toast.LENGTH_SHORT).show()
                        })
                }
            }
            checkpoint?.let { session ->
                actions["Community recommendations"] = {
                    startActivity(CommunityActivity.open(this, session.request.malId, sourceKey = session.key)
                        .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
                }
            }
        }
        showPlayerDialog(AlertDialog.Builder(this).setTitle("Sources")
            .setItems(actions.keys.toTypedArray()) { _, index -> actions.values.elementAt(index)() }
            .setNegativeButton("Cancel", null))
    }

    private fun showMalEpisodePicker() {
        val session = checkpoint ?: return
        val picker = android.widget.NumberPicker(this).apply {
            minValue = 1
            maxValue = MalCatalog.cachedDetails(session.request.malId)?.episodes
                ?.takeIf { it > 0 }?.coerceAtMost(9999) ?: 9999
            val mapped = dev.panxo.snap.core.EpisodeIdentity.parseCanonicalKey(session.request.episodeKey)?.episode
            value = (mapped ?: session.request.episodeHint).coerceIn(1, maxValue)
            wrapSelectorWheel = false
            contentDescription = "MyAnimeList episode number"
        }
        val currentGeneration = generation
        showPlayerDialog(AlertDialog.Builder(this).setTitle("Track this file on MyAnimeList")
            .setMessage("Choose the episode number for this video. SNAP updates the count when the episode finishes.")
            .setView(picker)
            .setPositiveButton("Confirm episode") { _, _ ->
                picker.clearFocus()
                val episode = picker.value
                enqueueHistoryWrite {
                    val saved = runCatching { history.reviewMalEpisode(session, episode) }.getOrDefault(false)
                    ui.post {
                        if (visible && generation == currentGeneration) {
                            if (saved) communityMatchChecked = false
                            android.widget.Toast.makeText(this,
                                if (saved) "Episode $episode linked" else "This file could not be linked to that episode.",
                                android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null))
    }

    private fun openOtherReleases() {
        val search = Intent(this, AnimeDetailActivity::class.java)
            .putExtra("mal_id", request.malId)
            .putExtra("anime_title", request.title.removeSuffix(" · selected release"))
            .putExtra("choose_source", true)
        if (request.episodeHint > 0) {
            search.putExtra(AnimeDetailActivity.EXTRA_SOURCE_EPISODE, request.episodeHint)
        }
        openPlayerDestination(search)
        finish()
    }

    private fun openReplacementMagnet() {
        val input = android.widget.EditText(this).apply { hint = "Magnet link"; setSingleLine(true) }
        val dialog = AlertDialog.Builder(this).setTitle("Open another source").setView(input)
            .setPositiveButton("Open", null).setNegativeButton("Cancel", null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val magnet = input.text.toString().trim()
            if (runCatching { dev.panxo.snap.core.PlaybackPolicy.magnetHash(magnet) }.isFailure) {
                input.error = "Enter a valid magnet link"
                return@setOnClickListener
            }
            val replacement = PlaybackRequest(request.title, magnet = magnet, malId = request.malId)
            openPlayerDestination(Intent(this, PlayerActivity::class.java).putExtra("request", replacement.json()))
            dialog.dismiss()
            finish()
        }
    }

    private fun promptBrowseReleaseFiles() {
        val session = checkpoint ?: return
        val current = activeEpisodeVideo() ?: return
        if (!visible || !history.isActive(session) || episodePicker?.isShowing == true) return
        val numbered = releaseVideos.map { EpisodeRow(displayEpisodeNumber(it), it) }
        val occupied = numbered.mapNotNull { it.number }.toSet()
        val total = episodeCount() ?: if (releaseVideos.size < 2) {
            (displayEpisodeNumber(current) ?: 0).plus(1).coerceAtMost(9_999)
        } else 0
        val rows = (numbered + (1..total).filterNot { it in occupied }.map { EpisodeRow(it) })
            .sortedBy { it.number ?: Int.MAX_VALUE }
        episodeSearchGeneration++
        dismissNextEpisode()
        ui.removeCallbacks(hideChrome)
        val nameCounts = releaseVideos.groupingBy { it.path.substringAfterLast('/') }.eachCount()
        val labels = rows.map { row ->
            val video = row.video
            val name = video?.path?.substringAfterLast('/')
            val filename = if (nameCounts[name] == 1) name else video?.path
            val heading = listOfNotNull(row.number?.let { "Episode $it" },
                "Current".takeIf { video == current }).joinToString(" · ")
            listOfNotNull(heading.takeIf(String::isNotEmpty), filename).joinToString("\n")
        }
        episodePicker = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Episodes")
            .setSingleChoiceItems(labels.toTypedArray(), rows.indexOfFirst { it.video == current }) { dialog, index ->
                dialog.dismiss()
                openEpisode(session, rows[index], automatic = false)
            }
            .setNegativeButton("Keep watching", null)
            .setOnDismissListener {
                episodePicker = null
                if (visible && !isFinishing) showChrome()
            }
            .show()
    }

    private fun activeEpisodeVideo(): TorrentVideo? = offlineMedia?.file?.video ?: selectedForPlayback?.let {
        TorrentVideo(it.fileIndex, it.normalizedSafePath, it.byteLength)
    }

    private fun episodeCount(): Int? = catalogDetails?.episodes?.takeIf { it in 1..9_999 }
        ?: MalReleaseScope.forAnime(request.malId)?.absoluteEpisodes?.count()

    private fun loadEpisodeCatalog(session: PlaybackHistory.Session) {
        if (request.malId <= 0) return
        catalogDetails = MalCatalog.cachedDetails(request.malId)
        if (catalogDetails != null || catalogLoading || offlineMedia != null) return
        catalogLoading = true
        episodeWorker.execute {
            val details = series.details(session.request)
            ui.post {
                if (!episodeContextIsCurrent(session)) return@post
                catalogLoading = false
                catalogDetails = details
                updateEpisodeEntry()
            }
        }
    }

    private fun updateEpisodeEntry() {
        val current = activeEpisodeVideo()
        if (!::browseReleaseAction.isInitialized || current == null) return
        browseReleaseAction.visibility = if (releaseVideos.size > 1 ||
            request.malId > 0 && (episodeCount() ?: 0) > 1 ||
            (episodeCount() ?: 2) > 1 && displayEpisodeNumber(current) != null) View.VISIBLE else View.GONE
    }

    private fun trackEpisode(session: PlaybackHistory.Session, video: TorrentVideo): ConfirmedEpisodeFile =
        ConfirmedEpisodeFile(session.request.copy(fileIndex = video.index, episodeKey = "",
            episodeHint = displayEpisodeNumber(video) ?: 0), video)

    private fun episodeContextIsCurrent(session: PlaybackHistory.Session): Boolean =
        visible && !isFinishing && checkpoint === session && history.isActive(session)

    private fun launchEpisode(session: PlaybackHistory.Session, file: ConfirmedEpisodeFile, automatic: Boolean) {
        if (!episodeContextIsCurrent(session) || file.key == session.key) return
        dismissNextEpisode()
        val destination = if (downloads.ready(file.key) != null) offlineIntent(this, file) else episodeIntent(this, file)
        handOffPlayback(destination.putExtra(AUTOMATIC_PLAYBACK, automatic))
    }

    private fun openEpisode(session: PlaybackHistory.Session, row: EpisodeRow, automatic: Boolean) {
        if (!episodeContextIsCurrent(session) || row.video != null && row.video == activeEpisodeVideo()) return
        if (upcomingAttempted != row) {
            episodePrefetchGeneration++
            upcomingPrepared = null
            upcomingAttempted = row
        }
        row.video?.let { launchEpisode(session, trackEpisode(session, it), automatic); return }
        val number = row.number ?: return
        upcomingPrepared?.takeIf { it.request.episodeHint == number }?.let {
            launchEpisode(session, it, automatic)
            return
        }
        val ticket = generation
        val lookup = ++episodeSearchGeneration
        val localOnly = offlineMedia != null && !downloadNetwork.connected()
        if (!automatic) {
            ui.removeCallbacks(hideChrome)
            sourceLookup?.dismiss()
            sourceLookup = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Episode $number")
                .setMessage("Looking for releases…")
                .setNegativeButton("Keep watching") { _, _ -> if (episodeSearchGeneration == lookup) episodeSearchGeneration++ }
                .setOnCancelListener { if (episodeSearchGeneration == lookup) episodeSearchGeneration++ }
                .show()
        }
        fun current() = visible && generation == ticket && episodeSearchGeneration == lookup
        val detail = catalogDetails
        episodeWorker.execute {
            val saved = runCatching { series.savedFile(session.request, number) }.getOrNull()
                ?.takeUnless { localOnly && downloads.ready(it.key) == null }
            val search = if (saved == null && !localOnly) runCatching {
                series.search(session.request, number, detail) { !current() }
            }.getOrNull() else null
            val matches = search?.second.orEmpty()
            val exact = if (saved == null && search != null) {
                findExactEpisode(session.request, number, search, ::current, maxCandidates = if (automatic) 2 else 1)
            } else null
            ui.post {
                if (!current() || !episodeContextIsCurrent(session)) return@post
                sourceLookup?.dismiss()
                sourceLookup = null
                val prepared = saved ?: upcomingPrepared?.takeIf { it.request.episodeHint == number } ?: exact
                if (prepared != null) launchEpisode(session, prepared, automatic)
                else if (localOnly) {
                    if (completionPending) dismissNextEpisode()
                    android.widget.Toast.makeText(this, "This episode is not downloaded", android.widget.Toast.LENGTH_SHORT).show()
                } else if (automatic) showEpisodeAdvance(row, session, "Choose a release for episode $number", false)
                else showEpisodeReleases(session, number, matches)
            }
        }
    }

    private fun findExactEpisode(
        request: PlaybackRequest, number: Int,
        search: Pair<dev.panxo.snap.core.DirectNyaaSearch, List<dev.panxo.snap.core.DirectNyaaMatch>>,
        current: () -> Boolean,
        warm: Boolean = false,
        maxCandidates: Int = 2,
        onReady: (ConfirmedEpisodeFile) -> Unit = {},
    ): ConfirmedEpisodeFile? {
        val hash = request.magnet.takeIf(String::isNotBlank)?.let(PlaybackPolicy::magnetHash)
        for (match in SeriesEpisodeSources.automaticMatches(search.second, hash).take(maxCandidates)) {
            if (!current()) return null
            val candidate = series.requestedRelease(request, number, match) ?: continue
            val exact = runCatching {
                episodeWork.withTransfer(candidate, current) { transfer, files ->
                    val file = SeriesEpisodeSources.automaticFile(candidate, search.first, match, files)
                        ?: return@withTransfer null
                    if (current()) onReady(file)
                    if (warm && current()) {
                        transfer.select(file.video, prioritizeForPlayback = false)
                        episodeWork.awaitFile(transfer, file.video, current)
                    }
                    file
                }
            }.getOrNull()
            if (exact != null) return exact
        }
        return null
    }

    private fun showEpisodeReleases(
        session: PlaybackHistory.Session, number: Int, matches: List<dev.panxo.snap.core.DirectNyaaMatch>,
    ) {
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val scroll = android.widget.ScrollView(this).apply { addView(body) }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Episode $number").setView(scroll)
            .setNegativeButton("Keep watching", null).create()
        if (matches.isEmpty()) body.addView(label("No matching releases are available. Try again later."))
        body.addNyaaResultList(matches.size) { index ->
            val match = matches[index]
            addNyaaResultRow(match.release, match.relevance) {
                if (episodeContextIsCurrent(session)) {
                    val candidate = series.requestedRelease(session.request, number, match)
                        ?: return@addNyaaResultRow
                    dialog.dismiss()
                    openPlayerDestination(Intent(this@PlayerActivity, PlayerActivity::class.java)
                        .putExtra("request", candidate.json()))
                    finish()
                }
            }
        }
        sourceLookup = dialog
        dialog.setOnDismissListener {
            if (sourceLookup === dialog) sourceLookup = null
            if (visible && !isFinishing) showChrome()
        }
        dialog.show()
        body.revealPlaybackPanel()
    }

    private fun saveCurrentEpisode() {
        val session = checkpoint ?: return
        val video = activeEpisodeVideo() ?: return
        if (!episodeContextIsCurrent(session)) return
        val file = trackEpisode(session, video)
        val prior = downloads.read(file.key)
        if (prior?.state?.pending == true || downloads.ready(file.key) != null) {
            openPlayerDestination(Intent(this, DownloadsActivity::class.java))
            return
        }
        queueForOffline(file)
    }

    private fun queueForOffline(file: ConfirmedEpisodeFile) {
        downloads.enqueue(file)
        android.widget.Toast.makeText(this, "Added to Downloads", android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun startVideo(
        engine: TorrentPlaybackSession, video: TorrentVideo, files: List<TorrentFileCandidate>, ticket: Int,
        onUnconfirmedResume: (() -> Unit)? = null,
    ) {
        if (!visible || recoveryActive || ticket != generation || transfer !== engine) return
        startup.beginFileSelection()
        val selectionRequest = request
        val observedHash = engine.hash
        historyWorker.execute {
            if (!visible || ticket != generation || transfer !== engine) return@execute
            val prepared = try {
                if (onUnconfirmedResume != null && files.singleOrNull { it.index == video.index }
                        ?.let { history.canResumeTorrent(selectionRequest, observedHash, it) } != true) {
                    ui.post { onUnconfirmedResume() }
                    return@execute
                }
                val session = requireNotNull(history.prepareTorrent(
                    selectionRequest, observedHash, files, video.index, true,
                ))
                session to history.resume(session.key)
            } catch (_: Exception) {
                ui.post {
                    abandonUnconfirmedSource(ticket)
                    showFailure(IllegalStateException("Selected file not confirmed. Choose a different source."), ticket)
                }
                return@execute
            }
            ui.post {
                if (!visible || recoveryActive || ticket != generation || transfer !== engine) return@post
                val (session, resume) = prepared
                if (!history.activateSelection(session)) return@post
                request = session.request
                resumeConfirmedFile = true
                intent.putExtra("request", session.request.json())
                    .putExtra(EXTRA_RESUME_CONFIRMED_FILE, true)
                intent.removeExtra(PACK_HASH)
                intent.removeExtra(PACK_PATH)
                intent.removeExtra(PACK_LENGTH)
                checkpoint = session
                playbackKey = session.key
                startWithHistory(session, resume) {
                    launchConfirmedTorrentVideo(engine, video, session, ticket)
                }
            }
        }
    }

    private fun startWithHistory(
        session: PlaybackHistory.Session, resume: PlaybackHistory.Resume, start: () -> Unit,
    ) {
        resumePositionMs = intent.getLongExtra(STALL_RESUME_POSITION, -1L)
            .takeIf { it in 0..604_800_000L } ?: resume.positionMs
        intent.removeExtra(STALL_RESUME_POSITION)
        if (resume.completed) {
            promptPersistedCompletedReplay(session, start)
        } else start()
    }

    private fun launchConfirmedTorrentVideo(
        engine: TorrentPlaybackSession, video: TorrentVideo,
        session: PlaybackHistory.Session, ticket: Int,
    ) {
        if (!visible || recoveryActive || ticket != generation || transfer !== engine ||
            !history.isActive(session)) return
        checkpoint = session
        request = session.request
        playbackKey = session.key
        val selectedFile = SelectedStreamFile(
            sourceKey = session.key,
            canonicalInfoHash = engine.hash.lowercase(),
            fileIndex = video.index, normalizedSafePath = video.path,
            byteLength = video.size, selectedByUser = true, episodeKey = null,
        )
        selectedForPlayback = selectedFile
        playbackHeading.text = request.title.removeSuffix(" · selected release") +
            (displayEpisodeNumber(video)?.let { "\nEpisode $it" } ?: "")
        fileDetails.text = "Selected: ${formatBytes(video.size)}  ·  Torrent: ${formatBytes(engine.torrentSizeBytes())}"
        startup.mark(StartupStage.VIDEO_SELECTED)
        CrashRecorder.mark("TORRENT_FILE_SELECTED")
        status.text = "Getting this episode ready…"
        status.visibility = View.VISIBLE
        loadingOverlay.visibility = View.VISIBLE
        bufferProgress.visibility = View.VISIBLE
        val cycle = nativeCycle ?: return
        val admission = cycle.ticket ?: return
        try {
            cycle.executor.execute {
            try {
                if (!visible || ticket != generation || nativeCycle !== cycle) {
                    admission.endPlayback()
                    return@execute
                }
                CrashRecorder.mark("TORRENT_SELECT_START")
                // Selection can allocate JNI handles, download queues and
                // cache writers. It must finish before D05 may acknowledge
                // the end of this same-root native session.
                admission.withTorrentStartup(engine) { engine.select(video) }
                startup.mark(StartupStage.PEER_DOWNLOAD_STARTED)
                CrashRecorder.mark("TORRENT_SELECT_READY")
                if (!visible || ticket != generation || !history.isActive(session)) {
                    admission.endPlayback()
                    return@execute
                }
                // D05 registers the listener before start() and keeps its
                // construction guard held until start completes or fails.
                // A concurrent onStop cannot close/unlock and then allow a
                // stale Activity to re-open the same-cache listener.
                val server = admission.constructAndStart(
                    factory = { TorrentStreamServer(engine, video) },
                    start = { it.start() },
                )
                cycle.server = server
                if (!visible || ticket != generation || nativeCycle !== cycle) {
                    admission.endPlayback()
                    return@execute
                }
                startup.mark(StartupStage.HTTP_BRIDGE_READY)
                CrashRecorder.mark("TORRENT_HTTP_BRIDGE_READY")
                // D05 claims the SINGLE native owner only after exact metadata
                // index/path/size has been confirmed and the bridge is live.
                // Atomic factory + owner witness prevents onStop racing an
                // unregistered native owner after the last bridge creation.
                val owner = admission.constructOwner {
                    ProductionTorrentLeaseOwner(
                        engine, server, selectedFile.sourceKey, video, cycle.executor,
                    )
                }
                val pinnedUrl = owner.endpoint
                val ownedHandle = NativeOwnerRangeAdapter(
                    selected = selectedFile,
                    pinnedEndpoint = pinnedUrl,
                    ownerEndpoint = { owner.endpoint },
                    ownerIsActive = { !owner.isEnded() },
                    ownerReadyForReplacement = { owner.readyForReplacement() },
                    acquireOwnerDecoderLease = { owner.acquireDecoderLease(selectedFile.sourceKey) },
                    closePlaybackOwner = { owner.close() },
                )
                ui.post {
                    if (visible && !recoveryActive && ticket == generation && nativeCycle === cycle &&
                        history.isActive(session)) {
                        // UI state publication is serialized with onStop.
                        // Stale native/decoder callbacks cannot overwrite the
                        // newer Activity's owner or loopback bridge.
                        productionRange = ownedHandle
                        bridge = server
                        val download = OfflineDownloads.PlayingTransfer(trackEpisode(session, video), engine)
                        downloadSource = download
                        OfflineDownloads.playingTransfer.set(download)
                        val accepted = runCatching {
                            openPlayer(pinnedUrl, session, selectedFile, ownedHandle)
                        }.isSuccess
                        if (accepted) {
                            saveOfflineAction.visibility = View.VISIBLE
                            updateEpisodeEntry()
                            loadEpisodeCatalog(session)
                        }
                        if (!accepted) {
                            OfflineDownloads.playingTransfer.compareAndSet(download, null)
                            downloadSource = null
                            endNativeTicketOffUi(admission)
                            if (productionRange === ownedHandle) productionRange = null
                            if (bridge === server) bridge = null
                            showFailure(IllegalStateException("Confirmed playback bridge unavailable"), ticket)
                        }
                    } else {
                        endNativeTicketOffUi(admission)
                    }
                }
            } catch (e: Exception) {
                // D05 owns both the pre-owner bridge and final production
                // owner. Do not double-close JNI outside the registry.
                admission.endPlayback()
                if (history.isActive(session)) showFailure(e, ticket)
            } catch (_: LinkageError) {
                admission.endPlayback()
                if (history.isActive(session)) showFailure(
                    IllegalStateException("Native playback library could not load"), ticket
                )
            }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // onStop may have shut this Activity executor down before the
            // explicit file-selection task was queued. Do not crash the UI
            // or leave the pre-owner session retained indefinitely.
            abandonUnconfirmedSource(ticket)
            showFailure(IllegalStateException("Playback was cancelled. Open the source again."), ticket)
        }
    }

    private fun openPlayer(
        uri: String, session: PlaybackHistory.Session, selected: SelectedStreamFile? = null,
        productionHandle: SharedRangeHandle? = null,
    ) {
        if (!visible || !history.isActive(session)) return
        require(request.localUri.isNotBlank() || offlineMedia != null || (selected != null && productionHandle != null)) {
            "Torrent playback requires the confirmed file and live D05 production owner"
        }
        if (productionHandle != null) {
            require(productionHandle.productionLease && selected != null &&
                productionHandle.selected == selected && productionHandle.endpoint == uri
            ) { "D05 production handle does not match selected file and URL" }
            productionRange = productionHandle
        }
        if (!canPresentPlayback()) {
            // A selected stream can finish preparing before Android completes rotation.
            // Keep its existing owner and defer acquisition of the decoder lease.
            pendingDecoderOpen = PendingDecoderOpen(uri, session, selected, productionHandle, generation)
            return
        }
        pendingDecoderOpen = null
        selectedForPlayback = selected
        val ticket = generation
        preferredAudioApplied = false
        preferredSubtitlesApplied = false
        activePlaybackSpeed = 1f
        libVlcSpeedApplied = false
        manualAudioSelected = false
        manualSubtitleSelected = false
        visualPlaying = null
        pendingPlaying = null
        videoOutputAvailable = false
        reportedBuffering = false
        loadingOverlay.visibility = View.VISIBLE
        bufferProgress.visibility = View.VISIBLE
        status.visibility = View.GONE
        if (wantsMedia3()) {
            openMedia3(uri, session, selected, ticket)
            return
        }
        media3Layer.visibility = View.GONE
        videoLayout.visibility = View.VISIBLE
        CrashRecorder.mark("LIBVLC_INIT_BEGIN")
        try {
            val owned = productionRange?.takeIf {
                it.productionLease && selected != null &&
                    it.selected == selected && it.endpoint == uri
            }
            // Never start a torrent decoder using a missing/stale/borrowed lease.
            libVlcDecoderLease = if (selected == null) null else
                requireNotNull(owned) { "LibVLC requires a live native owner" }.acquireDecoderLease()
            // Keep the current 550ms default stable, but allow a deliberately
            // selected 1500ms comparison preset for reproducible A/B tests.
            // Do not treat a smaller cache as inherently faster.
            val cacheMs = when (getSharedPreferences("snap_player_settings", MODE_PRIVATE)
                .getInt("network_cache_ms", 550)) {
                1500 -> 1500
                else -> 550
            }
            untrackedVlcConstructor = true
            val vlc = LibVLC(this, arrayListOf("--network-caching=$cacheMs", "--no-video-title-show"))
            lib = vlc
            untrackedVlcConstructor = false
            untrackedVlcConstructor = true
            val mediaPlayer = MediaPlayer(vlc)
            player = mediaPlayer
            untrackedVlcConstructor = false
            restored = false
            // Separate subtitle and video surfaces keep selectable captions out of the zoom transform.
            mediaPlayer.attachViews(videoLayout, null, true, false)
            applyVideoZoom()
            CrashRecorder.mark("LIBVLC_VIDEO_ATTACHED")
            mediaPlayer.setEventListener { event ->
                val kind = event.type
                val videoOutputs = if (kind == MediaPlayer.Event.Vout) event.voutCount else 0
                val percent = if (kind == MediaPlayer.Event.Buffering) event.buffering else 0f
                // LibVLC event callbacks may arrive off the Android UI thread.
                ui.post {
                    if (!visible || recoveryActive || ticket != generation || player !== mediaPlayer ||
                        !history.isActive(session)) return@post
                    when (kind) {
                        MediaPlayer.Event.Vout -> {
                            if (videoOutputs > 0 &&
                                startup.phase() != StartupStage.VIDEO_OUTPUT_AVAILABLE) {
                                videoOutputAvailable = true
                                recordVideoOutput()
                                reportedBuffering = false
                                loadingOverlay.visibility = View.GONE
                                CrashRecorder.mark("LIBVLC_VIDEO_OUTPUT_AVAILABLE")
                                showChrome()
                                updateSystemControls()
                            }
                        }
                        MediaPlayer.Event.Playing -> {
                            if (!libVlcSpeedApplied) {
                                libVlcSpeedApplied = true
                                applyPlaybackSpeed(presentation.speed)
                            }
                            pendingPlaying = null
                            renderPlayPause(true, animate = false)
                            showChrome()
                            CrashRecorder.mark("LIBVLC_PLAYING")
                            reportedBuffering = false
                            if (videoOutputAvailable) loadingOverlay.visibility = View.GONE
                            else loadingOverlay.visibility = View.VISIBLE
                            // Do not write a permanent "Playing" label over video.
                            if (fallbackSnapshot == null) {
                                restorePosition()
                                if (fallbackTracksPending == null) applyPreferredTracks(mediaPlayer)
                            } else restoreFallbackIfReady(mediaPlayer)
                            applyFallbackTracksIfReady(mediaPlayer)
                            updateSystemControls()
                        }
                        MediaPlayer.Event.TimeChanged,
                        MediaPlayer.Event.LengthChanged -> {
                            if (fallbackSnapshot != null) restoreFallbackIfReady(mediaPlayer)
                            if (fallbackTracksPending != null) applyFallbackTracksIfReady(mediaPlayer)
                        }
                        MediaPlayer.Event.Paused -> {
                            pendingPlaying = null
                            renderPlayPause(false, animate = false)
                            showChrome()
                            updateSystemControls()
                        }
                        MediaPlayer.Event.EncounteredError -> {
                            CrashRecorder.mark("LIBVLC_DECODER_ERROR")
                            Log.e("SNAPPlayer", "VLC reported a playback error; review device logcat")
                            showPlaybackRecovery("This episode stopped playing.")
                        }
                        MediaPlayer.Event.Buffering -> {
                            if (!reportedBuffering) {
                                CrashRecorder.mark("LIBVLC_BUFFERING")
                                reportedBuffering = true
                            }
                            // Buffering progress is shown only by the CENTER
                            // circle, not a horizontal line on player chrome.
                            reportedBuffering = percent < 99.5f
                            if (reportedBuffering && playbackRequested) {
                                loadingOverlay.visibility = View.VISIBLE
                                bufferProgress.visibility = View.VISIBLE
                                status.visibility = View.VISIBLE
                                status.text = "Buffering…"
                            } else if (videoOutputAvailable) {
                                loadingOverlay.visibility = View.GONE
                            }
                        }
                        MediaPlayer.Event.EndReached -> {
                            CrashRecorder.mark("LIBVLC_MEDIA_FINISHED")
                            onVideoCompleted(session)
                        }
                    }
                }
            }
            untrackedVlcConstructor = true
            val media = if (request.localUri.isNotBlank()) {
                val descriptor = contentResolver.openFileDescriptor(Uri.parse(uri), "r")
                    ?: error("Local video could not be opened")
                localDescriptor = descriptor
                Media(vlc, descriptor.fileDescriptor)
            } else Media(vlc, Uri.parse(uri))
            initializingVlcMedia = media
            untrackedVlcConstructor = false
            // The original emulator regression used software decoding, while
            // physical-device builds enabled MediaCodec. Use the tested path
            // by default until vendor hardware decoding passes field tests.
            val hardware = getSharedPreferences("snap_player_settings", MODE_PRIVATE)
                .getBoolean("hardware_decoder", false)
            CrashRecorder.mark(if (hardware) "LIBVLC_HARDWARE_DECODER" else "LIBVLC_SOFTWARE_DECODER")
            media.setHWDecoderEnabled(hardware, false)
            media.addOption(":http-reconnect")
            // Reduce redundant VLC network buffering; verified torrent pieces
            // remain gated by the local HTTP bridge. This is not an instant
            // startup guarantee if the torrent has slow or inaccessible peers.
            if (request.localUri.isBlank() && offlineMedia == null) media.addOption(":network-caching=$cacheMs")
            mediaPlayer.media = media
            try {
                media.release()
            } catch (failure: Throwable) {
                // Even if best-effort retry succeeds, the first native close
                // exception leaves ownership uncertain. Never free D05 lease.
                failedVlcMediaRelease = true
                throw failure
            }
            initializingVlcMedia = null
            startup.mark(StartupStage.DECODER_REQUESTED)
            CrashRecorder.mark("LIBVLC_PLAY_REQUESTED")
            mediaPlayer.play()
        } catch (e: Exception) {
            releaseFailedLibVlcInitialization()
            CrashRecorder.mark("LIBVLC_INIT_FAILURE")
            Log.e("SNAPPlayer", "Unable to initialize video engine", e)
            status.text = "Unable to initialize player: ${e.message ?: e.javaClass.simpleName}"
        }
        catch (_: LinkageError) {
            releaseFailedLibVlcInitialization()
            CrashRecorder.mark("LIBVLC_NATIVE_LOAD_FAILURE")
            status.text = "Video engine is unavailable on this device."
        }
    }

    /**
     * Interim mode policy: local user media uses actual Media3 by default.
     * Torrent playback keeps the verified LibVLC path until D05/D01 approve
     * production same-stream decoder lifetime. A manual Media3 trial can read
     * the one already-created selected-file URL, never start a new torrent.
     */
    private fun wantsMedia3(): Boolean {
        val pref = getSharedPreferences("snap_player_settings", MODE_PRIVATE)
            .getString("engine", "auto")
        if (forceLibVlcAfterFailure) return false
        return when (pref) {
            "media3" -> true
            "libvlc" -> false
            else -> request.localUri.isNotBlank() || offlineMedia != null || productionRange?.productionLease == true
        }
    }

    private fun activePlaying(): Boolean =
        media3?.snapshot()?.playing ?: (player?.isPlaying == true)

    private fun activePosition(): Long =
        media3?.snapshot()?.positionMs ?: (player?.time ?: 0L).coerceAtLeast(0L)

    private fun activeDuration(): Long =
        media3?.snapshot()?.durationMs ?: (player?.length ?: 0L).coerceAtLeast(0L)

    private fun activeSeekable(): Boolean =
        media3?.snapshot()?.seekable ?: (player?.isSeekable == true)

    private fun activeSeekTo(position: Long) {
        seek.secondaryProgress = 0
        stall.reset()
        watchSample = null
        communityWatchSample.breakSample()
        val target = position.coerceAtLeast(0L)
        val modern = media3
        if (modern != null) {
            // Explicit gesture/seekbar/Replay overrides an older pending
            // checkpoint only for this exact already-confirmed source.
            media3ResumeTargetMs = target
            media3SeekIssued = true
            modern.seekTo(target)
        } else player?.time = target
    }

    private fun openMedia3(
        uri: String, session: PlaybackHistory.Session,
        selected: SelectedStreamFile?, ticket: Int,
    ) {
        CrashRecorder.mark("MEDIA3_INIT_BEGIN")
        videoLayout.visibility = View.GONE
        media3Layer.visibility = View.VISIBLE
        val callback = object : Media3PlayerEngine.Observer {
            private val fallbackQueue = DeferredFallbackDecision()
            private fun current() =
                visible && !recoveryActive && ticket == generation && history.isActive(session) && media3 != null

            override fun onFirstVideoFrame() {
                if (!current()) return
                videoOutputAvailable = true
                media3FirstFrameRendered = true
                reportedBuffering = false
                recordVideoOutput()
                CrashRecorder.mark("MEDIA3_FIRST_FRAME")
                loadingOverlay.visibility = View.GONE
                showChrome()
                updateSystemControls()
            }

            override fun onBuffering(buffering: Boolean) {
                if (!current()) return
                reportedBuffering = buffering
                if (buffering && playbackRequested) {
                    loadingOverlay.visibility = View.VISIBLE
                    bufferProgress.visibility = View.VISIBLE
                    status.text = if (videoOutputAvailable) "Buffering…" else "Getting this episode ready…"
                    status.visibility = View.VISIBLE
                } else if (videoOutputAvailable) loadingOverlay.visibility = View.GONE
            }

            override fun onPlaying(playing: Boolean) {
                if (!current()) return
                pendingPlaying = null
                renderPlayPause(media3?.wantsPlayback() ?: playing, animate = false)
                if (playing) showChrome() else ui.removeCallbacks(hideChrome)
                updateSystemControls()
            }

            override fun onTracksChanged() {
                if (!current()) return
                media3?.let(::applyMedia3Preferences)
            }

            override fun onCompleted() {
                if (!current()) return
                onVideoCompleted(session)
            }

            override fun onError(failure: dev.panxo.snap.core.PlaybackFailure) {
                if (!current()) return
                val failingDecoder = media3 ?: return
                CrashRecorder.mark("MEDIA3_ERROR_${failure.kind}")
                reportedBuffering = false
                loadingOverlay.visibility = View.VISIBLE
                bufferProgress.visibility = View.GONE
                status.visibility = View.VISIBLE
                // Do not call old.release() while inside Media3's listener
                // dispatch. ListenerSet may defer the nested release-timeout
                // callback until the outer onPlayerError returns; releasing
                // here could drop D05's decoder lease before it is observed.
                fallbackQueue.defer(
                    post = { action -> ui.post { action() } },
                    stillCurrent = { current() && media3 === failingDecoder },
                ) {
                    if (tryCompatibilityFallback(uri, session, selected, ticket, failure))
                        return@defer
                    showPlaybackRecovery("This episode could not start. Try it again or pick another release.")
                }
            }
        }
        try {
            // Capture the D05 decoder lease BEFORE ExoPlayer construction.
            // A partially throwing builder/view constructor cannot create an
            // unowned native decoder and cannot authorize another manager.
            val verified = if (selected == null) null else
                requireNotNull(productionRange?.takeIf {
                    it.productionLease && it.selected == selected && it.endpoint == uri &&
                        selected.sourceKey == session.key
                }) { "Media3 requires the exact live D05 owner" }
            val acquiredLease = verified?.acquireDecoderLease()
            val adapter = Media3PlayerEngine(this, media3Layer, callback, acquiredLease)
            media3 = adapter
            val position = resumePositionMs
            media3ResumeTargetMs = position
            media3SeekIssued = false
            media3FirstFrameRendered = false
            restored = false
            if (selected == null) {
                adapter.prepareLocal(Uri.parse(uri), position)
            } else {
                require(selected.sourceKey == session.key) { "Selected source changed" }
                adapter.prepare(requireNotNull(verified), position)
            }
            applyVideoZoom()
            applyPlaybackSpeed(presentation.speed)
            // A successful prepare() is not evidence that Media3 rendered
            // or completed the requested seek. Guard history saves until
            // actual first frame and verified source-scoped millisecond time.
            startup.mark(StartupStage.DECODER_REQUESTED)
            CrashRecorder.mark("MEDIA3_PLAY_REQUESTED")
            adapter.play()
            renderPlayPause(true, animate = false)
        } catch (failure: Exception) {
            // An uncertain release retains the native decoder lease.
            runCatching { media3?.release() }.onFailure {
                nativeCycle?.ticket?.markDecoderReleaseFailed()
            }
            media3 = null
            nativeCycle?.ticket?.let(::endNativeTicketOffUi)
            CrashRecorder.mark("MEDIA3_INIT_FAILURE")
            loadingOverlay.visibility = View.VISIBLE
            bufferProgress.visibility = View.GONE
            status.visibility = View.VISIBLE
            status.text = "Media3 initialization failed. Choose LibVLC for the next playback."
            showChrome()
        }
    }

    /**
     * Only a D05 production lease supports this exact-file decoder handoff.
     * No new TorrentPlaybackSession, source switch or HTTP server is created.
     */
    private fun tryCompatibilityFallback(
        uri: String, session: PlaybackHistory.Session,
        selected: SelectedStreamFile?, ticket: Int,
        failure: dev.panxo.snap.core.PlaybackFailure,
    ): Boolean {
        val old = media3 ?: return false
        val source = productionRange ?: return false
        if (!visible || ticket != generation || !history.isActive(session) ||
            !source.productionLease || source.endpoint != uri ||
            source.selected != selected || selectedForPlayback != selected
        ) return false
        val original = runCatching {
            old.playbackSnapshot(generation.toLong(), userPaused = !(resumeAfterPresentation ?: old.wantsPlayback()))
        }.getOrNull() ?: return false
        if (!fallbackGate.request(source, original, failure, selected)) return false

        // A failure before first frame may report provisional 0ms. Preserve the
        // existing source-scoped resume checkpoint rather than silently
        // restarting the selected file from its beginning. #75 separately
        // prevents zero-position checkpoints before confirmed Media3 seek.
        val snapshot = if (!videoOutputAvailable && original.positionMs == 0L) {
            original.copy(positionMs = resumePositionMs)
        } else original

        // Invalidate late Media3 events before releasing its decoder lease.
        media3 = null
        forceLibVlcAfterFailure = true
        val released = runCatching { old.release() }.isSuccess
        if (!released) nativeCycle?.ticket?.markDecoderReleaseFailed()
        // D05 must *prove* that the owner survived release with ZERO decoder
        // leases. A no-op borrowed handle, late cancel, failed release or a
        // stale selected source cannot start a second decoder.
        if (!released || !fallbackGate.replacementReady(source, selected, snapshot)) {
            CrashRecorder.mark("MEDIA3_REPLACEMENT_LEASE_NOT_READY")
            bufferProgress.visibility = View.GONE
            status.visibility = View.VISIBLE
            status.text = "Media decoder cannot be replaced safely. " +
                "Return to the source or inspect diagnostics."
            showChrome()
            return true
        }

        // Never write a possibly provisional decoder position to D08 here.
        // The same-file replacement revalidates the seek before checkpoint.
        fallbackSnapshot = snapshot
        fallbackTracksPending = snapshot
        CrashRecorder.mark("MEDIA3_COMPATIBILITY_FALLBACK")
        val switched = runCatching {
            openPlayer(uri, session, selected, source)
        }.isSuccess
        if (!switched) {
            CrashRecorder.mark("MEDIA3_COMPATIBILITY_REPLACEMENT_FAILED")
            bufferProgress.visibility = View.GONE
            status.visibility = View.VISIBLE
            status.text = "The compatibility decoder could not initialize."
            showChrome()
        }
        return true
    }

    private fun applyMedia3Preferences(adapter: Media3PlayerEngine) {
        val prefs = PlaybackPreferences(this).choice()
        val available = adapter.tracks()
        fun matches(track: PlayerTrack, target: String): Boolean {
            val named = LanguageTrackPolicy.supported[target] ?: target
            return LanguageTrackPolicy.canonical(track.language ?: "") == target ||
                track.label.contains(named, ignoreCase = true)
        }
        if (!preferredAudioApplied && !manualAudioSelected) {
            val wanted = available.firstOrNull {
                it.kind == PlayerTrack.Kind.AUDIO && matches(it, prefs.audio)
            }
            if (wanted != null) {
                preferredAudioApplied = true
                adapter.selectAudio(wanted.runtimeKey)
            }
        }
        if (!preferredSubtitlesApplied && !manualSubtitleSelected) {
            if (prefs.subtitles == "none") {
                preferredSubtitlesApplied = true
                adapter.selectSubtitle(null)
            } else {
                val wanted = available.firstOrNull {
                    it.kind == PlayerTrack.Kind.SUBTITLE && matches(it, prefs.subtitles)
                }
                if (wanted != null) {
                    preferredSubtitlesApplied = true
                    adapter.selectSubtitle(wanted.runtimeKey)
                }
            }
        }
    }

    private fun chooseMedia3Track(adapter: Media3PlayerEngine, subtitles: Boolean) {
        val type = if (subtitles) PlayerTrack.Kind.SUBTITLE else PlayerTrack.Kind.AUDIO
        val available = adapter.tracks().filter { it.kind == type }
        val names = if (subtitles) listOf("Off") + available.map { it.label }
        else available.map { it.label }
        if (names.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No available audio tracks.")
                .setPositiveButton("OK", null).show()
            return
        }
        val selected = if (subtitles) {
            available.indexOfFirst { adapter.selected(it.runtimeKey) } + 1
        } else available.indexOfFirst { adapter.selected(it.runtimeKey) }
        trackDialogVisible = true
        ui.removeCallbacks(hideChrome)
        AlertDialog.Builder(this)
            .setTitle(if (subtitles) "Subtitles" else "Audio language")
            .setSingleChoiceItems(names.toTypedArray(), selected.coerceAtLeast(-1)) { dialog, index ->
                if (subtitles) {
                    adapter.selectSubtitle(if (index == 0) null else available[index - 1].runtimeKey)
                    manualSubtitleSelected = true
                    preferredSubtitlesApplied = true
                } else {
                    adapter.selectAudio(available[index].runtimeKey)
                    manualAudioSelected = true
                    preferredAudioApplied = true
                }
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .setOnDismissListener { trackDialogVisible = false; showChrome() }
            .show()
    }

    /**
     * Unifies both affirmative Replay paths behind a revocable exact-session/generation
     * authorization. The worker executes SQLite commit off-UI; authorization is revoked
     * at onStop/onDestroy entry before decoder/native cleanup, on dialog cancellation,
     * or when superseded.
     */
    private fun executeAffirmativeReplay(
        dialog: android.content.DialogInterface,
        session: PlaybackHistory.Session,
        ticket: Int,
        onSuccess: () -> Unit,
        onFailure: () -> Unit,
    ) {
        if (activeReplayDialog !== dialog || replayCommitInFlight || !completionPending ||
            !visible || ticket != generation || checkpoint !== session ||
            playbackKey != session.key || !history.isActive(session) ||
            LocalLibraryStore.sourceKeyFor(session.request) != session.key) {
            return
        }
        val auth = history.authorizeReplay(session, ticket)
        if (auth == null) {
            onFailure()
            return
        }
        activeReplayAuth = auth
        replayCommitInFlight = true
        val observeResult = replayResultHook
        historyWorker.execute {
            val result = try {
                Result.success(history.allowReplay(session, userConfirmed = true, authorization = auth))
            } catch (failure: Exception) {
                Result.failure(failure)
            }
            ui.post {
                // A committed transaction remains committed after a stop.
                // Decoder startup is a separate, main-thread decision.
                if (activeReplayAuth !== auth || !visible || auth.generation != generation ||
                    checkpoint !== session || !history.isActive(session)) return@post
                activeReplayAuth = null
                replayCommitInFlight = false
                if (result.getOrNull() == true) {
                    completionPending = false
                    resumePositionMs = 0L
                    onSuccess()
                } else {
                    onFailure()
                }
            }
            observeResult?.invoke(result)
        }
    }

    /**
     * A persisted completion is checked BEFORE any decoder or torrent file
     * selection operation. A previous Activity's explicit_replay Intent bit
     * is never proof of fresh affirmative confirmation.
     */
    private fun promptPersistedCompletedReplay(
        session: PlaybackHistory.Session, onConfirmed: () -> Unit,
    ) {
        if (!visible || checkpoint !== session || playbackKey != session.key ||
            !history.isActive(session) ||
            LocalLibraryStore.sourceKeyFor(session.request) != session.key ||
            replayDialogVisible) return
        val generationAtPrompt = generation
        showCompletionReplayAction()
        updateSystemControls()
        // This initial, pre-decoder dialog IS the active Replay confirmation.
        // Never create a second modal via the transport overlay.
        replayDialogVisible = true
        loadingOverlay.visibility = View.GONE
        bufferProgress.visibility = View.GONE
        activeReplayDialog = AlertDialog.Builder(this)
            .setTitle("Replay completed video?")
            .setMessage("This selected file is already completed. Restart it only if you choose Replay.")
            .setPositiveButton("Replay") { dialog, _ ->
                executeAffirmativeReplay(
                    dialog = dialog,
                    session = session,
                    ticket = generationAtPrompt,
                    onSuccess = {
                        onConfirmed()
                    },
                    onFailure = {
                        nativeCycle?.ticket?.let(::endNativeTicketOffUi)
                        status.text = "Replay could not verify this completed file."
                        status.visibility = View.VISIBLE
                    },
                )
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                if (activeReplayDialog !== dialog || replayCommitInFlight) return@setNegativeButton
                revokeReplayAuthorization()
                nativeCycle?.ticket?.let(::endNativeTicketOffUi)
                finish()
            }
            .setOnCancelListener { dialog ->
                if (activeReplayDialog !== dialog || replayCommitInFlight) return@setOnCancelListener
                revokeReplayAuthorization()
                nativeCycle?.ticket?.let(::endNativeTicketOffUi)
                finish()
            }
            .setOnDismissListener { dialog ->
                if (activeReplayDialog !== dialog) return@setOnDismissListener
                replayDialogVisible = false
                activeReplayDialog = null
                if (visible && checkpoint === session && history.isActive(session) &&
                    completionPending) {
                    playbackToggle.contentDescription = "Replay completed video"
                }
            }
            .show()
    }

    /**
     * A completed source stays terminal until the viewer explicitly chooses
     * "Replay" for this exact active session. This is separate from Play,
     * activity creation, source confirmation and normal resume.
     */
    private fun showCompletionReplayAction() {
        completionPending = true
        pendingPlaying = null
        renderPlayPause(false, animate = false)
        playbackToggle.contentDescription = "Replay completed video"
    }

    private fun dismissNextEpisode() {
        advanceEpisode?.let(ui::removeCallbacks)
        advanceEpisode = null
        if (::nextEpisodePanel.isInitialized) {
            nextEpisodePanel.animate().cancel()
            nextEpisodePanel.visibility = View.GONE
        }
    }

    private fun displayEpisodeNumber(video: TorrentVideo): Int? = SeriesEpisodeSources.episodeNumber(
        if (video == activeEpisodeVideo()) request else request.copy(episodeKey = "", episodeHint = 0),
        video,
    )

    private fun nextEpisode(): EpisodeRow? {
        val current = activeEpisodeVideo() ?: return null
        val files = releaseVideos.map { TorrentFileCandidate(it.index, it.path, it.size) }
        val nextIndex = TorrentEpisodeOrder.nextIndex(files, current.index)
        val packed = releaseVideos.singleOrNull { it.index == nextIndex }?.let { EpisodeRow(displayEpisodeNumber(it), it) }
        val number = displayEpisodeNumber(current)
        if (packed != null && (request.malId <= 0 || number != null && packed.number == number + 1)) return packed
        if (number == null || number >= (episodeCount() ?: 9_999)) return null
        if (releaseVideos.size > 1 && request.malId <= 0) return null
        return EpisodeRow(number + 1)
    }

    private fun prepareNextEpisodeIfReady() {
        val session = checkpoint ?: return
        if (completionPending || openingAnotherScreen || !restored || !videoOutputAvailable || !episodeContextIsCurrent(session))
            return
        val duration = activeDuration()
        val reachedMidpoint = duration > 0L && activePosition() >= (duration + 1) / 2L
        if (!reachedMidpoint && packWarmup == null) return
        val row = nextEpisode() ?: return
        row.video?.let { video ->
            preparePackEpisode(session, PackWarmup(video, selectedFileDownloaded && downloadNetwork.available()))
            return
        }
        if (!reachedMidpoint || !selectedFileDownloaded || !downloadNetwork.available()) return
        if (upcomingAttempted == row) return
        upcomingAttempted = row
        val generationAtStart = generation
        val prefetchTicket = ++episodePrefetchGeneration
        fun current() = visible && generation == generationAtStart && episodePrefetchGeneration == prefetchTicket &&
            !Thread.currentThread().isInterrupted
        val number = row.number ?: return
        val detail = catalogDetails
        val activeHash = downloadSource?.file?.hash ?: offlineMedia?.file?.hash
        episodeWorker.execute {
            val saved = runCatching { series.savedFile(session.request, number) }.getOrNull()
            fun publish(file: ConfirmedEpisodeFile) = ui.post {
                if (current() && episodeContextIsCurrent(session)) upcomingPrepared = file
            }
            if (saved != null) {
                publish(saved)
                if (downloads.ready(saved.key) == null && !saved.hash.equals(activeHash, true)) {
                    runCatching {
                        episodeWork.withTransfer(saved.request, { current() && downloadNetwork.available() }) { native, files ->
                            if (saved.video in files) {
                                native.select(saved.video)
                                episodeWork.awaitFile(native, saved.video, { current() && downloadNetwork.available() })
                            }
                        }
                    }
                }
            } else {
                val search = runCatching {
                    series.search(session.request, number, detail) { !current() || !downloadNetwork.available() }
                }.getOrNull() ?: return@execute
                findExactEpisode(session.request, number, search, { current() && downloadNetwork.available() },
                    warm = true, onReady = { publish(it) })
            }
        }
    }

    private fun preparePackEpisode(session: PlaybackHistory.Session, plan: PackWarmup) {
        if (plan == packWarmup || pendingPackWarmup != null || SystemClock.elapsedRealtime() < packWarmupRetryAt) return
        val cycle = nativeCycle ?: return
        val native = cycle.engine ?: return
        val ticket = generation
        val prefetchTicket = episodePrefetchGeneration
        fun current() = visible && generation == ticket && episodePrefetchGeneration == prefetchTicket && nativeCycle === cycle
        pendingPackWarmup = plan
        try {
            cycle.executor.execute {
                val accepted = current() && runCatching { native.prefetch(plan.video, plan.fullFile) }.getOrDefault(false)
                ui.post {
                    if (pendingPackWarmup !== plan) return@post
                    pendingPackWarmup = null
                    if (!current() || !episodeContextIsCurrent(session)) return@post
                    if (accepted) packWarmup = plan
                    else packWarmupRetryAt = SystemClock.elapsedRealtime() + 5_000L
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            pendingPackWarmup = null
            packWarmupRetryAt = SystemClock.elapsedRealtime() + 5_000L
        }
    }

    private fun onVideoCompleted(session: PlaybackHistory.Session) {
        if (!visible || checkpoint !== session || !history.isActive(session) || completionPending) return
        enqueueHistoryWrite { history.completed(session) }
        showCompletionReplayAction()
        loadingOverlay.visibility = View.GONE
        showChrome()
        val next = nextEpisode() ?: return
        showEpisodeAdvance(next, session, next.number?.let { "Next episode · $it" } ?: "Next episode", true)
    }

    private fun showEpisodeAdvance(row: EpisodeRow, session: PlaybackHistory.Session, heading: String, autoAdvance: Boolean) {
        val ticket = generation
        fun advance(automatic: Boolean) {
            if (generation == ticket && completionPending && !replayDialogVisible && !replayCommitInFlight &&
                hasWindowFocus() && !floatingVideo) {
                dismissNextEpisode()
                if (automatic && row.video == null && upcomingPrepared == null) {
                    nextEpisodePanel.removeAllViews()
                    nextEpisodePanel.addView(label("Preparing next episode…"))
                    nextEpisodePanel.addView(controlButton("Stay here") {
                        episodeSearchGeneration++
                        dismissNextEpisode()
                    })
                    nextEpisodePanel.revealPlaybackPanel()
                }
                openEpisode(session, row, automatic)
            }
        }
        nextEpisodePanel.removeAllViews()
        nextEpisodePanel.addView(label(heading).apply {
            setTypeface(null, Typeface.BOLD)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        })
        nextEpisodePanel.addView(controlButton(if (autoAdvance) "Play next" else "Choose a release") {
            advance(autoAdvance)
        })
        nextEpisodePanel.addView(controlButton("Stay here") {
            episodeSearchGeneration++
            dismissNextEpisode()
        })
        nextEpisodePanel.revealPlaybackPanel()
        if (autoAdvance) {
            advanceEpisode = Runnable { advance(true) }
            rescheduleNextEpisode(hasWindowFocus())
        }
    }

    private fun confirmCompletedReplay() {
        episodeSearchGeneration++
        dismissNextEpisode()
        if (replayDialogVisible || replayCommitInFlight || !completionPending) return
        val session = checkpoint ?: return
        if (!visible || !history.isActive(session) || playbackKey != session.key ||
            LocalLibraryStore.sourceKeyFor(session.request) != session.key) return
        // A persisted completed source opens a separate pre-decoder dialog;
        // its fresh positive choice supplies the deferred decoder-start closure.
        // This in-decoder Replay path MUST NEVER clear SQLite when neither
        // player exists: there is nothing safe to seek/restart afterward.
        if (media3 == null && player == null) {
            status.text = "Reopen this completed source to confirm Replay."
            status.visibility = View.VISIBLE
            return
        }
        val ticket = generation
        replayDialogVisible = true
        activeReplayDialog = AlertDialog.Builder(this)
            .setTitle("Replay completed video?")
            .setMessage("Restart this confirmed file from the beginning? " +
                "Its completed status changes only when you choose Replay.")
            .setPositiveButton("Replay") { dialog, _ ->
                executeAffirmativeReplay(
                    dialog = dialog,
                    session = session,
                    ticket = ticket,
                    onSuccess = {
                        pendingPlaying = true
                        pendingUntilMs = SystemClock.uptimeMillis() + 900L
                        activeSeekTo(0L)
                        // RestorePosition must not seek to old ended time.
                        restored = true
                        renderPlayPause(true, animate = true)
                        val modern = media3
                        if (modern != null) modern.play() else player?.play()
                        showChrome()
                    },
                    onFailure = {
                        AlertDialog.Builder(this)
                            .setMessage("This file could not be replayed safely. " +
                                "Open the same confirmed source again from History.")
                            .setPositiveButton("OK", null).show()
                    },
                )
            }
            .setNegativeButton("Cancel") { dialog, _ ->
                if (activeReplayDialog !== dialog || replayCommitInFlight) return@setNegativeButton
                revokeReplayAuthorization()
            }
            .setOnDismissListener { dialog ->
                if (activeReplayDialog !== dialog) return@setOnDismissListener
                replayDialogVisible = false
                activeReplayDialog = null
                if (completionPending) playbackToggle.contentDescription = "Replay completed video"
            }
            .show()
    }

    private fun showEngineSelection() {
        val choices = arrayOf(
            "Automatic (Media3 local, LibVLC torrents)",
            "Media3 experimental (next source)",
            "LibVLC compatibility (next source)",
        )
        val preferences = getSharedPreferences("snap_player_settings", MODE_PRIVATE)
        val current = when (preferences.getString("engine", "auto")) {
            "media3" -> 1
            "libvlc" -> 2
            else -> 0
        }
        AlertDialog.Builder(this).setTitle("Choose player for next playback")
            .setSingleChoiceItems(choices, current) { dialog, index ->
                val value = when (index) { 1 -> "media3"; 2 -> "libvlc"; else -> "auto" }
                preferences.edit().putString("engine", value).apply()
                dialog.dismiss()
                AlertDialog.Builder(this)
                    .setMessage("Selection saved. Return to the source and reopen it to use the new engine. Current playback is unchanged.")
                    .setPositiveButton("OK", null).show()
            }.setNegativeButton("Cancel", null).show()
    }

    /** Transfer exact-file millisecond position and pause state, never a new torrent. */
    private fun restoreFallbackIfReady(p: MediaPlayer) {
        val snapshot = fallbackSnapshot ?: return
        if (snapshot.positionMs > 0L && (!p.isSeekable || p.length <= 0L)) return
        if (snapshot.positionMs > 0L) {
            p.time = snapshot.positionMs.coerceAtMost((p.length - 2_000L).coerceAtLeast(0L))
        }
        restored = true
        fallbackSnapshot = null
        if (snapshot.userPaused) p.pause()
    }

    /** Runtime track IDs differ across decoders; transfer language/label and explicit Off. */
    private fun applyFallbackTracksIfReady(p: MediaPlayer) {
        val snapshot = fallbackTracksPending ?: return
        val audio = snapshot.audio
        val subtitles = snapshot.subtitle
        val audioRows = p.audioTracks?.map { it.id to (it.name ?: "") }.orEmpty()
        val subtitleRows = p.spuTracks?.map { it.id to (it.name ?: "") }.orEmpty()
        fun preferred(rows: List<Pair<Int, String>>, language: String?, label: String?): Int? {
            return (language?.let { LanguageTrackPolicy.preferredId(rows, it) })
                ?: rows.firstOrNull { (_, name) ->
                    !label.isNullOrBlank() && name.contains(label, ignoreCase = true)
                }?.first
        }
        val wantAudio = !audio.language.isNullOrBlank() || !audio.label.isNullOrBlank()
        val audioId = preferred(audioRows, audio.language, audio.label)
        val audioDone = !wantAudio || (audioId != null &&
            runCatching { p.setAudioTrack(audioId) }.getOrDefault(false))
        if (audioDone && wantAudio) {
            manualAudioSelected = true
            preferredAudioApplied = true
        }
        val subtitleDone = when {
            subtitles.subtitlesOff -> p.spuTrack < 0 ||
                runCatching { p.setSpuTrack(-1) }.getOrDefault(false)
            subtitles.language == null && subtitles.label == null -> true
            else -> preferred(subtitleRows, subtitles.language, subtitles.label)
                ?.let { id -> runCatching { p.setSpuTrack(id) }.getOrDefault(false) } ?: false
        }
        if (subtitleDone) {
            manualSubtitleSelected = true
            preferredSubtitlesApplied = true
        }
        if (audioDone && subtitleDone) fallbackTracksPending = null
    }

    private fun restorePosition() {
        if (restored) return
        val p = player ?: return
        val saved = resumePositionMs
        if (saved > 0 && p.isSeekable && p.length > 0) {
            p.time = saved.coerceAtMost((p.length - 2000).coerceAtLeast(0))
            restored = true
        } else if (saved == 0L) restored = true
    }

    private fun applyPreferredTracks(p: MediaPlayer) {
        val prefs = PlaybackPreferences(this).choice()
        if (!preferredAudioApplied && !manualAudioSelected) {
            val tracks = p.audioTracks?.map { it.id to (it.name ?: "") }.orEmpty()
            val candidate = LanguageTrackPolicy.preferredId(tracks, prefs.audio)
            if (candidate != null && p.setAudioTrack(candidate)) {
                preferredAudioApplied = true
                CrashRecorder.mark("PREFERRED_AUDIO_APPLIED")
            }
        }
        if (!preferredSubtitlesApplied && !manualSubtitleSelected) {
            val tracks = p.spuTracks?.map { it.id to (it.name ?: "") }.orEmpty()
            val candidate = LanguageTrackPolicy.preferredId(tracks, prefs.subtitles)
            if (candidate != null && p.setSpuTrack(candidate)) {
                preferredSubtitlesApplied = true
                CrashRecorder.mark("PREFERRED_SUBTITLE_APPLIED")
            }
        }
    }

    private fun chooseTrack(subtitles: Boolean) {
        media3?.let { chooseMedia3Track(it, subtitles); return }
        val p = player ?: return
        val raw = if (subtitles) p.spuTracks else p.audioTracks
        val available = raw?.filter { it.id >= 0 }.orEmpty()
        val names = if (subtitles) {
            listOf("Off") + available.map { it.name ?: "Subtitle track" }
        } else {
            available.map { it.name ?: "Audio track" }
        }
        if (names.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No available audio tracks.")
                .setPositiveButton("OK", null).show()
            return
        }
        val selectedId = if (subtitles) p.spuTrack else p.audioTrack
        val selected = if (subtitles && selectedId < 0) 0 else {
            available.indexOfFirst { it.id == selectedId } + (if (subtitles) 1 else 0)
        }
        ui.removeCallbacks(hideChrome)
        trackDialogVisible = true
        AlertDialog.Builder(this)
            .setTitle(if (subtitles) "Subtitles" else "Audio language")
            .setSingleChoiceItems(names.toTypedArray(), selected.coerceAtLeast(-1)) { dialog, index ->
                if (subtitles) {
                    val id = if (index == 0) -1 else available[index - 1].id
                    if (p.setSpuTrack(id)) {
                        manualSubtitleSelected = true
                        preferredSubtitlesApplied = true
                    }
                } else if (p.setAudioTrack(available[index].id)) {
                    manualAudioSelected = true
                    preferredAudioApplied = true
                }
                dialog.dismiss()
            }.setNegativeButton("Close", null)
            .setOnDismissListener { trackDialogVisible = false; showChrome() }
            .show()
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!visible || playbackHidden || recoveryActive || openingAnotherScreen) return
            val read = transfer?.readProgress()
            if (!selectingFile && !completionPending) {
                if (read != null) startup.observeReaderActivity(read.activity)
                val timedOut = startup.startupTimeout()
                if (timedOut != null) {
                    showPlaybackRecovery(if (timedOut == StartupStall.METADATA) {
                        "The release details didn’t arrive."
                    } else "This episode is taking too long to load.")
                    return
                }
            }
            if (recoverStalledPlayback(read)) return
            startup.warning()?.takeUnless { recoveryActive || selectingFile || completionPending }?.let { warning ->
                // VLC can report isPlaying=true before video output is
                // actually available; never suppress a stalled-video warning
                // solely because the audio clock is running.
                status.text = when (warning.reason) {
                    StartupStall.METADATA ->
                        "Waiting for torrent details…"
                    StartupStall.PEERS_OR_PIECES ->
                        "Waiting for peers or video data…"
                    StartupStall.DECODER_OR_BRIDGE ->
                        "Waiting for the video decoder…"
                }
                loadingOverlay.visibility = View.VISIBLE
                status.visibility = View.VISIBLE
                bufferProgress.visibility = View.VISIBLE
            }
            player?.let { p ->
                if (::playbackToggle.isInitialized) {
                    val pending = pendingPlaying?.takeIf {
                        SystemClock.uptimeMillis() < pendingUntilMs
                    }
                    if (pending == null) pendingPlaying = null
                    if (!completionPending)
                        renderPlayPause(pending ?: p.isPlaying, animate = false)
                }
                if (!dragging) renderTimeline(p.time, p.length)
                restorePosition()
                if (!preferredAudioApplied || !preferredSubtitlesApplied) applyPreferredTracks(p)
                reportWatching(p.isPlaying, p.time)
                observeCommunityPlayback(p.isPlaying, p.time, p.length)
                if (System.currentTimeMillis() - lastSaved > 5000 && p.time >= 0 && restored &&
                    !completionPending) {
                    val position = p.time
                    val duration = p.length
                    checkpoint?.let { enqueueHistoryWrite { history.save(it, position, duration) } }
                    lastSaved = System.currentTimeMillis()
                }
            }
            media3?.let { active ->
                val observation = active.snapshot()
                if (!restored && !completionPending) {
                    when (val gate = Media3ResumePolicy.decide(
                        requestedMs = media3ResumeTargetMs,
                        observedMs = observation.positionMs,
                        durationMs = observation.durationMs,
                        seekable = observation.seekable,
                        firstVideoFrameRendered = media3FirstFrameRendered,
                        explicitSeekAlreadyRequested = media3SeekIssued,
                    )) {
                        Media3ResumePolicy.Decision.SaveAllowed -> restored = true
                        is Media3ResumePolicy.Decision.Seek -> {
                            // One bounded retry on the SAME selected file. Do
                            // not open another torrent or transfer progress.
                            media3SeekIssued = true
                            active.seekTo(gate.positionMs)
                            CrashRecorder.mark("MEDIA3_RESUME_SEEK_REQUESTED")
                        }
                        Media3ResumePolicy.Decision.Wait -> Unit
                    }
                }
                if (::playbackToggle.isInitialized) {
                    val pending = pendingPlaying?.takeIf {
                        SystemClock.uptimeMillis() < pendingUntilMs
                    }
                    if (pending == null) pendingPlaying = null
                    if (!completionPending)
                        renderPlayPause(pending ?: active.wantsPlayback(), animate = false)
                }
                val duration = observation.durationMs ?: 0L
                if (!dragging) renderTimeline(
                    observation.positionMs, duration, observation.bufferedPositionMs.takeIf { restored },
                )
                reportWatching(observation.playing, observation.positionMs)
                observeCommunityPlayback(observation.playing, observation.positionMs, duration)
                if (System.currentTimeMillis() - lastSaved > 5000 && restored && !completionPending) {
                    checkpoint?.let { enqueueHistoryWrite { history.save(it, observation.positionMs, duration) } }
                    lastSaved = System.currentTimeMillis()
                }
            }
            refreshTransferProgress()
            prepareNextEpisodeIfReady()
            updateSystemControls()
            ui.postDelayed(this, 1000)
        }
    }

    private fun recoverStalledPlayback(read: SelectedFileReadProgress?): Boolean {
        if (!canPresentPlayback() || !playbackRequested || selectingFile || completionPending || dragging || replayDialogVisible ||
            (player == null && media3 == null)) {
            stall.reset()
            return false
        }
        val now = SystemClock.elapsedRealtime()
        if (stallAttemptUntil != 0L && !videoOutputAvailable && now >= stallAttemptUntil) {
            if (read?.awaitingPiece == true) {
                // A decoder retry reached the network again. Let the selected-file stall policy monitor it.
                stallAttemptUntil = 0L
            } else {
                showPlaybackRecovery("This episode did not resume. Retry or choose another release.")
                return true
            }
        }
        val selected = transfer
        val canRetry = !stallRetryUsed && !floatingVideo && hasWindowFocus() &&
            (selected == null || read != null && read.activity > 0L && !read.awaitingPiece)
        return when (stall.observe(now, activePosition(), read?.activity ?: 0L, read?.awaitingPiece == true, canRetry)) {
            StallAction.NONE -> false
            StallAction.PRIORITIZE_FILE -> {
                CrashRecorder.mark("PLAYBACK_REPRIORITIZE_SELECTED_FILE")
                diagnosticWorker.execute { runCatching { selected?.prioritizeActiveReaders() } }
                status.text = "Waiting for video data…"
                status.visibility = View.VISIBLE
                bufferProgress.visibility = View.VISIBLE
                loadingOverlay.visibility = View.VISIBLE
                false
            }
            StallAction.RETRY_DECODER -> {
                CrashRecorder.mark("PLAYBACK_RETRY_SELECTED_FILE")
                retryExactEpisode(now + 20_000L)
                true
            }
            StallAction.SHOW_RECOVERY -> {
                showPlaybackRecovery(if (read?.awaitingPiece == true) "Video data stopped arriving. Retry or choose another release."
                    else "The video stopped making progress. Retry or choose another release.")
                true
            }
        }
    }

    private fun refreshTransferProgress() {
        if (request.localUri.isNotBlank() || offlineMedia != null) {
            transferDetails.text = if (offlineMedia != null) "Offline download" else "Local file · No torrent traffic"
            return
        }
        val activeTransfer = transfer ?: return
        if (!statsRequestActive.compareAndSet(false, true)) return
        val activeProbe = startup
        val nextFile = packWarmup?.video
        diagnosticWorker.execute {
            try {
                val details = runCatching { activeTransfer.stats() }
                    .getOrDefault("Transfer statistics unavailable")
                if (activeProbe.phase() != StartupStage.VIDEO_OUTPUT_AVAILABLE) {
                    runCatching { activeTransfer.startupReadiness() }.getOrNull()?.let { snap ->
                        if (snap.connectedPeers > 0) activeProbe.observe(StartupObservation.FIRST_CONNECTED_PEER)
                        if (snap.headVerified) activeProbe.observe(StartupObservation.VERIFIED_HEAD_PIECE)
                        if (snap.tailVerified) activeProbe.observe(StartupObservation.VERIFIED_TAIL_PIECE)
                    }
                }
                val received = runCatching { activeTransfer.verifiedSelectedFileBytes() }.getOrNull()
                val nextReceived = nextFile?.let { runCatching { activeTransfer.verifiedFileBytes(it) }.getOrNull() }
                if (received != null) activeProbe.observeVerifiedFileBytes(received)
                val selected = activeTransfer.selectedSizeBytes()
                val entire = activeTransfer.torrentSizeBytes()
                ui.post {
                    if (!visible || transfer !== activeTransfer || startup !== activeProbe) return@post
                    transferDetails.text = details
                    if (received != null && selected > 0) {
                        val downloadedPercent = (received.toDouble() / selected * 100).toInt()
                        selectedFileDownloaded = received >= selected
                        val nextProgress = if (nextFile != null && nextReceived != null && packWarmup?.video == nextFile)
                            "\nNext episode cache: ${formatBytes(nextReceived)} / ${formatBytes(nextFile.size)}" else ""
                        fileDetails.text = "Video: ${formatBytes(selected)}  ·  " +
                            "Torrent: ${formatBytes(entire)}  ·  " +
                            "Verified file download: $downloadedPercent% (${formatBytes(received)})" + nextProgress
                    }
                }
            } finally {
                statsRequestActive.set(false)
            }
        }
    }

    private fun observeCommunityPlayback(playing: Boolean, position: Long, duration: Long) {
        if (!BuildConfig.SNAP_COMMUNITY_SIGNALS || communityMatchChecked || selectedForPlayback == null || request.malId <= 0) return
        if (!episodeSignals.enabled) {
            communityWatchSample.reset()
            return
        }
        if (!playing || !restored || !videoOutputAvailable || completionPending || dragging) {
            communityWatchSample.breakSample()
            return
        }
        if (!communityWatchSample.advance(SystemClock.elapsedRealtime(), position, duration)) return
        val session = checkpoint ?: return
        val file = selectedForPlayback ?: return
        communityMatchChecked = true
        enqueueHistoryWrite {
            if (!episodeSignals.enabled) return@enqueueHistoryWrite
            val key = LocalLibraryStore(applicationContext).use { it.confirmedSource(session.key)?.reviewedEpisodeKey }
                ?: return@enqueueHistoryWrite
            EpisodeSignal.forPlayback(session.request, file, wrongEpisode = false, reviewedKey = key)
                ?.let(episodeSignals::enqueue)
        }
    }

    private fun reportWatching(playing: Boolean, position: Long) {
        val session = checkpoint ?: return
        if (watchingReported || session.request.malId <= 0) return
        if (!playing || !restored || !videoOutputAvailable || completionPending) {
            watchSample = null
            return
        }
        val previous = watchSample
        watchSample = position
        if (previous != null) (position - previous).takeIf { it in 1..5_000L }?.let { watchAdvanceMs += it }
        if (watchAdvanceMs < 2_000L) return
        watchingReported = true
        val deliberate = !intent.getBooleanExtra(AUTOMATIC_PLAYBACK, false)
        enqueueHistoryWrite { history.noteWatching(session, deliberate) }
    }

    /**
     * A partial LibVLC initialization may already own a native decoder.
     * Release its objects off-UI, then release D05's lease only if every
     * decoder close returned successfully. Retain the lease otherwise.
     */
    private fun releaseFailedLibVlcInitialization() {
        val failedPlayer = player.also { player = null }
        val failedVlc = lib.also { lib = null }
        val failedDescriptor = localDescriptor.also { localDescriptor = null }
        val failedMedia = initializingVlcMedia.also { initializingVlcMedia = null }
        val untrackedNativeObject = (untrackedVlcConstructor || failedVlcMediaRelease).also {
            untrackedVlcConstructor = false
            failedVlcMediaRelease = false
        }
        val failedLease = libVlcDecoderLease.also { libVlcDecoderLease = null }
        val admission = nativeCycle?.ticket
        admission?.let(::endNativeTicketOffUi)
        Thread({
            val released = DecoderClosePolicy.closeAllOrRetain(
                actions = listOf(
                    { failedPlayer?.stop() },
                    { failedPlayer?.release() },
                    { failedMedia?.release() },
                    { failedVlc?.release() },
                    { failedDescriptor?.close() },
                ),
                lease = { failedLease?.close() },
                knownComplete = !untrackedNativeObject,
            )
            if (!released) admission?.markDecoderReleaseFailed()
        }, "SNAP-D04-failed-decoder-release").start()
    }

    override fun onStop() {
        if (observingDisplay) {
            displays?.unregisterDisplayListener(displayListener)
            observingDisplay = false
        }
        if (isFinishing || openingAnotherScreen || !visible) {
            if (docked) detachFromBrowser()
            stopPlayback()
        } else if (!docked) setPlaybackHidden(true)
        super.onStop()
    }

    private fun stopPlayback() {
        if (!visible && peerDisclosureDialog == null) return
        visible = false
        pendingDecoderOpen = null
        playbackHidden = false
        resumeAfterPresentation = null
        presentationBlockedSince = 0L
        if (activePlayer?.get() === this) activePlayer = null
        systemControls?.close()
        systemControls = null
        controlsDialog?.dismiss()
        controlsDialog = null
        peerDisclosureDialog?.dismiss()
        peerDisclosureDialog = null
        dismissNextEpisode()
        revokeReplayAuthorization()
        val stoppedSession = history.invalidate()
        activeReplayDialog?.let { runCatching { it.dismiss() }; activeReplayDialog = null }
        startup.mark(StartupStage.STOPPED)
        CrashRecorder.mark("PLAYER_ON_STOP")
        episodePicker?.dismiss()
        episodeSearchGeneration++
        episodePrefetchGeneration++
        sourceLookup?.dismiss()
        sourceLookup = null
        downloadSource?.let { OfflineDownloads.playingTransfer.compareAndSet(it, null) }
        downloadSource = null
        runCatching { connectivity.unregisterNetworkCallback(networkChanges) }
        generation++
        // Cancel Activity-owned startup/selection work, never D05 teardown.
        // The coordinator requests native end promptly; it must not wait
        // indefinitely for a worker blocked in native metadata resolution.
        val closingCycle = nativeCycle
        nativeCycle = null
        closingCycle?.cancelPendingReads()
        closingCycle?.executor?.shutdownNow()
        // Request ENDING immediately on an independent thread. D05 still
        // defers native teardown until all decoder leases and operation pins
        // actually quiesce; a slow VLC release cannot delay the end request.
        closingCycle?.ticket?.let(::endNativeTicketOffUi)
        ui.removeCallbacks(tick)
        ui.removeCallbacks(hideChrome)
        ui.removeCallbacks(clearSeekCue)
        pendingPlaying = null
        val terminal = completionPending && !replayCommitInFlight
        var finalCheckpoint: Pair<Long, Long>? = null
        val modern = media3
        media3 = null
        if (modern != null) {
            val observation = runCatching { modern.snapshot() }.getOrNull()
            if (observation != null && (restored || terminal)) {
                finalCheckpoint = observation.positionMs to (observation.durationMs ?: 0L)
            }
            // D05 may already have ENDING requested; actual native cleanup
            // waits for successful decoder lease close and does not create a
            // second TorrentPlaybackSession.
            runCatching { modern.release() }.onFailure {
                closingCycle?.ticket?.markDecoderReleaseFailed()
            }
        }
        val p = player
        player = null
        if (p != null) {
            if (finalCheckpoint == null && (restored || terminal) && p.time >= 0) {
                finalCheckpoint = p.time to p.length
            }
            // Preserve the last stage if a vendor-specific native VLC teardown crashes.
            CrashRecorder.mark("LIBVLC_DETACH_BEGIN")
            runCatching { p.setEventListener(null) }
            runCatching { p.pause() }
            runCatching { p.detachViews() }
            CrashRecorder.mark("LIBVLC_DETACH_DONE")
        }
        if (stoppedSession != null && stoppedSession === checkpoint && !replayCommitInFlight) {
            val saved = finalCheckpoint ?: if (terminal && (modern != null || p != null)) 0L to 0L else null
            saved?.let { (position, duration) ->
                enqueueHistoryWrite { history.saveStopped(stoppedSession, position, duration, terminal) }
            }
        }
        checkpoint = null
        val vlc = lib
        lib = null
        val descriptor = localDescriptor
        localDescriptor = null
        productionRange = null
        val decoderLease = libVlcDecoderLease
        libVlcDecoderLease = null
        fallbackSnapshot = null
        fallbackTracksPending = null
        forceLibVlcAfterFailure = false
        selectedForPlayback = null
        CrashRecorder.mark("TORRENT_PAUSE_BEGIN")
        // Pausing a libtorrent session may block on native initialization.
        // Do not call this from the main Android lifecycle thread.
        Thread({
            CrashRecorder.mark("PLAYER_RELEASE_BEGIN")
            // Decoders/leases are released before ending the playback owner.
            // The D05 ticket still retains the native session if construction
            // or shutdown is in flight; never close JNI on this UI thread.
            // A failed native or descriptor release (even if retried later)
            // cannot unlock the D05 owner or signal a false COMPLETED.
            val released = DecoderClosePolicy.closeAllOrRetain(
                actions = listOf(
                    { p?.stop() },
                    { p?.release() },
                    { vlc?.release() },
                    { descriptor?.close() },
                ),
                lease = { decoderLease?.close() },
            )
            if (!released) closingCycle?.ticket?.markDecoderReleaseFailed()

            // Do NOT wait for Activity worker termination before requesting
            // native end: a blocked/non-interruptible metadata read could keep
            // the old owner alive forever. D05 defers cleanup while construct
            // or owner binding is active and never unlocks before COMPLETED.
            val admission = closingCycle?.ticket
            admission?.endPlayback()

            // A ticket may be published in the tiny reserve→field assignment
            // window after onStop. The startup worker itself detects stale
            // generation and calls endPlayback; re-read it after a BOUNDED
            // worker wait as an additional cancellation safeguard.
            val workerDrained = if (closingCycle == null) true else try {
                closingCycle.executor.awaitTermination(
                    2, java.util.concurrent.TimeUnit.SECONDS
                )
            } catch (_: InterruptedException) { false }
            val lateAdmission = closingCycle?.ticket
            if (lateAdmission != null && lateAdmission !== admission)
                lateAdmission.endPlayback()

            // Do not clear a different generation's newly published fields.
            if (closingCycle != null && transfer === closingCycle.engine) transfer = null
            if (closingCycle != null && bridge === closingCycle.server) bridge = null

            // Diagnostics only: the D05 registry, never D04's wait result,
            // decides whether a new Activity can reserve this cache root.
            val observed = lateAdmission ?: admission
            val phase = if (observed == null) null else runCatching {
                observed.awaitPhase(2, java.util.concurrent.TimeUnit.SECONDS)
            }.getOrDefault(NativeCacheAdmission.Phase.FAILED)
            CrashRecorder.mark(when {
                phase == NativeCacheAdmission.Phase.COMPLETED -> "PLAYER_RELEASE_COMPLETED"
                !workerDrained -> "PLAYER_RELEASE_WORKER_PENDING"
                observed != null -> "PLAYER_RELEASE_NOT_COMPLETE"
                else -> "PLAYER_RELEASE_NO_NATIVE_RESERVATION"
            })
        }, "SNAP-D04-admission-release").start()
    }

    override fun onDestroy() {
        if (docked) detachFromBrowser()
        stopPlayback()
        systemControls?.close()
        systemControls = null
        revokeReplayAuthorization()
        history.invalidate()
        activeReplayDialog?.let { runCatching { it.dismiss() }; activeReplayDialog = null }
        CrashRecorder.mark("PLAYER_ON_DESTROY")
        // Normally onStop has already taken ownership of this cycle. If
        // destruction occurs before that handoff, fail closed and request
        // D05 cleanup independently of the now-disposable Activity worker.
        val orphan = nativeCycle
        if (orphan != null) {
            visible = false
            generation++
            nativeCycle = null
            orphan.executor.shutdownNow()
            Thread({
                orphan.ticket?.endPlayback()
                try {
                    orphan.executor.awaitTermination(
                        2, java.util.concurrent.TimeUnit.SECONDS
                    )
                } catch (_: InterruptedException) {
                    // A late published ticket is still retained by D05.
                }
                orphan.ticket?.endPlayback()
            }, "SNAP-D04-destroy-recovery").start()
        }
        enqueueHistoryWrite { history.close() }
        worker.shutdownNow()
        diagnosticWorker.shutdownNow()
        episodeWorker.shutdownNow()
        super.onDestroy()
    }

    private fun enqueueHistoryWrite(action: () -> Unit) {
        historyWorker.execute {
            try {
                action()
            } catch (_: Exception) {
                CrashRecorder.mark("PLAYER_HISTORY_WRITE_FAILED")
            }
        }
    }

    private fun showNativeAdmissionBlocked(ticket: Int) = ui.post {
        if (visible && ticket == generation) {
            showPlaybackRecovery("This release is still closing. Try a different release or go back.")
        }
    }

    private fun showFailure(e: Exception, ticket: Int) = ui.post {
        if (visible && ticket == generation) {
            // Native pause may block; let onStop tear down the engine safely.
            // Never invoke libtorrent teardown on Android's main/UI thread.
            CrashRecorder.mark("TORRENT_START_FAILED")
            Log.e("SNAPPlayer", "Torrent player startup failed", e)
            showPlaybackRecovery(when (e) {
                is TorrentMetadataUnavailable -> "Couldn’t get the torrent details. Retry or choose a more active release."
                is TorrentCacheSpaceUnavailable -> "Free some storage, then retry this episode."
                else -> "Could not open the episode. Try again or choose another release."
            })
        }
    }

    private fun showPlaybackRecovery(message: String) {
        if (recoveryActive || !visible || openingAnotherScreen) return
        recoveryActive = true
        startup.mark(StartupStage.FAILED)
        reportedBuffering = false
        // Decoder and native teardown still run through onStop and the cache admission gate.
        runCatching { media3?.pause() }
        runCatching { player?.pause() }
        updateSystemControls()
        ui.removeCallbacks(tick)
        playbackToggle.isEnabled = false
        ui.removeCallbacks(hideChrome)
        loadingOverlay.visibility = View.VISIBLE
        bufferProgress.visibility = View.GONE
        status.text = message
        status.visibility = View.VISIBLE
        recoveryActions.removeAllViews()
        recoveryActions.addView(controlButton("Retry episode") { retryExactEpisode() })
        if (::browseReleaseAction.isInitialized && browseReleaseAction.visibility == View.VISIBLE) {
            recoveryActions.addView(controlButton("Choose another episode", ::promptBrowseReleaseFiles))
        }
        recoveryActions.addView(controlButton(if (request.malId > 0) "Find another release" else "Go back") {
            if (request.malId > 0) openOtherReleases() else finish()
        })
        recoveryActions.visibility = View.VISIBLE
    }

    private fun retryExactEpisode(stallDeadline: Long? = null) {
        if (isFinishing) return
        val current = checkpoint?.request ?: request
        val destination = Intent(this, PlayerActivity::class.java).putExtras(intent)
            .putExtra("request", current.json())
        if (current.fileIndex >= 0) destination.putExtra(EXTRA_RESUME_CONFIRMED_FILE, true)
        selectedForPlayback?.takeIf { it.fileIndex == current.fileIndex }?.let { selected ->
            destination.putExtra(PACK_HASH, selected.canonicalInfoHash)
                .putExtra(PACK_PATH, selected.normalizedSafePath).putExtra(PACK_LENGTH, selected.byteLength)
        }
        if (stallDeadline != null) destination.putExtra(STALL_RETRY, stallDeadline).putExtra(AUTOMATIC_PLAYBACK, true)
        else {
            destination.removeExtra(STALL_RETRY)
            destination.removeExtra(AUTOMATIC_PLAYBACK)
        }
        if (restored) destination.putExtra(STALL_RESUME_POSITION, activePosition())
        else if (stallDeadline != null) destination.putExtra(STALL_RESUME_POSITION, resumePositionMs)
        handOffPlayback(destination)
    }

    private fun showPlayerDialog(builder: AlertDialog.Builder): AlertDialog {
        controlsDialog?.dismiss()
        return builder.create().also { dialog ->
            controlsDialog = dialog
            dialog.setOnDismissListener {
                if (controlsDialog === dialog) controlsDialog = null
                if (visible && !isFinishing) refreshMiniPlayer()
            }
            dialog.show()
            refreshMiniPlayer()
        }
    }

    private fun showPlaybackSpeed() {
        val speeds = PlayerPresentation.speeds
        val selected = if (media3 != null || player != null) activePlaybackSpeed else presentation.speed
        showPlayerDialog(AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Playback speed")
            .setSingleChoiceItems(speeds.map(::speedLabel).toTypedArray(), speeds.indexOf(selected)) { dialog, index ->
                val speed = speeds[index]
                if (media3 == null && player == null || applyPlaybackSpeed(speed)) {
                    presentation.speed = speed
                    speedAction.text = speedLabel(speed)
                    updateSystemControls()
                } else {
                    android.widget.Toast.makeText(this, "This video could not change speed",
                        android.widget.Toast.LENGTH_SHORT).show()
                }
                dialog.dismiss()
            }.setNegativeButton("Done", null))
    }

    private fun speedLabel(speed: Float): String = speed.toString().removeSuffix(".0") + "×"

    private fun applyPlaybackSpeed(speed: Float): Boolean {
        val applied = media3?.setPlaybackSpeed(speed) ?: player?.let {
            it.rate = speed
            it.rate == speed
        } ?: false
        if (applied) {
            activePlaybackSpeed = speed
            speedAction.text = speedLabel(speed)
        }
        return applied
    }

    private fun changeVideoZoom(zoom: Float?) {
        if (zoom == fillZoom) return
        fillZoom = zoom
        applyVideoZoom()
        refreshMiniPlayer()
        seekFeedback.text = when (zoom) {
            null -> "Original size"
            1f -> "Zoomed to fill"
            else -> "Zoom ${(viewportFillScale() * zoom * 100).toInt()}%"
        }
        seekFeedback.contentDescription = null
        val params = seekFeedback.layoutParams as FrameLayout.LayoutParams
        params.gravity = Gravity.CENTER
        seekFeedback.layoutParams = params
        seekFeedback.visibility = View.VISIBLE
        ui.removeCallbacks(clearSeekCue)
        ui.postDelayed(clearSeekCue, 650L)
    }

    private fun viewportFillScale(): Float = videoFillScale(
        fullVideoHost.width, fullVideoHost.height,
        videoContents.width - videoContents.paddingLeft - videoContents.paddingRight,
        videoContents.height - videoContents.paddingTop - videoContents.paddingBottom,
        videoAspectRatio(),
    )

    private fun applyVideoZoom() {
        val scale = fillZoom?.takeUnless { floatingVideo }?.let { viewportFillScale() * it } ?: 1f
        media3?.setVideoZoom(scale)
        if (::videoLayout.isInitialized) videoLayout.findViewById<View>(org.videolan.R.id.surface_video)?.let { picture ->
            picture.scaleX = scale
            picture.scaleY = scale
        }
    }

    private fun recordVideoOutput() {
        startup.mark(StartupStage.VIDEO_OUTPUT_AVAILABLE)
        stallAttemptUntil = 0L
        if (handoffToFrameMs == null) handoffToFrameMs = intent.getLongExtra(HANDOFF, 0L).takeIf { it > 0L }
            ?.let { SystemClock.elapsedRealtime() - it }?.takeIf { it in 0..300_000L }
        applyVideoZoom()
    }

    /** No credentials, source URLs, info hashes, filenames or watch history. */
    private fun showDiagnostics() {
        val currentTransfer = transfer
        val details = buildString {
            appendLine("SNAP ${BuildConfig.VERSION_NAME}")
            appendLine("Mode: ${if (currentTransfer == null) "local" else "torrent"}")
            appendLine("Engine: ${if (media3 != null) "Media3" else "LibVLC"}")
            appendLine("Player: ${if (activePlaying()) "playing" else "waiting/paused"}")
            appendLine("Status: ${status.text}")
            appendLine(startup.diagnostics())
            handoffToFrameMs?.let { appendLine("Episode switch to video output: ${it}ms") }
            appendLine("Transfer snapshot: ${transferDetails.text}")
            appendLine("File snapshot: ${fileDetails.text}")
        }
        showPlayerDialog(AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Playback diagnostics")
            .setMessage(details)
            .setPositiveButton("Copy") { _, _ ->
                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("SNAP diagnostics", details))
            }
            .setNeutralButton("Engine for next playback") { _, _ -> showEngineSelection() }
            .setNegativeButton("Close", null))
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun iconAction(drawable: Int, description: String, action: () -> Unit): ImageButton =
        ImageButton(this).apply {
            setImageResource(drawable)
            setColorFilter(Color.WHITE)
            contentDescription = description
            minimumWidth = dp(48)
            minimumHeight = dp(48)
            background = bareControlFeedback()
            stateListAnimator = null
            setPadding(dp(11), dp(11), dp(11), dp(11))
            setOnClickListener { action() }
        }

    private fun toggleChrome() {
        if (::chrome.isInitialized && chrome.visibility == View.VISIBLE) hideChromeNow()
        else showChrome()
    }

    private fun seekFromVideoDoubleTap(x: Float, width: Int) {
        val delta = doubleTapSeekDelta(x, width) ?: run {
            showChrome()
            return
        }
        if (!seekWithFeedback(delta)) showChrome()
    }

    private fun seekWithFeedback(delta: Long): Boolean {
        if (!seekBy(delta)) return false
        seekFeedback.text = if (delta > 0) "+10 seconds" else "−10 seconds"
        seekFeedback.contentDescription = if (delta > 0) "Forward 10 seconds" else "Rewind 10 seconds"
        val params = seekFeedback.layoutParams as FrameLayout.LayoutParams
        params.gravity = (if (delta > 0) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        params.leftMargin = dp(28)
        params.rightMargin = dp(28)
        seekFeedback.layoutParams = params
        seekFeedback.visibility = View.VISIBLE
        ui.removeCallbacks(clearSeekCue)
        ui.postDelayed(clearSeekCue, 650L)
        return true
    }

    private fun seekBy(delta: Long): Boolean {
        val duration = activeDuration()
        if (!activeSeekable() || duration <= 0) return false
        val target = (activePosition() + delta).coerceIn(0L, duration)
        activeSeekTo(target)
        renderTimeline(target, duration)
        return true
    }

    private fun renderTimeline(position: Long, duration: Long, bufferedPosition: Long? = null) {
        renderPlaybackTime(position, duration)
        seek.progress = timelineProgress(position, duration)
        seek.secondaryProgress = if (bufferedPosition != null && bufferedPosition > position)
            timelineProgress(bufferedPosition, duration) else 0
    }

    private fun timelineProgress(position: Long, duration: Long): Int =
        if (duration > 0) (position.coerceIn(0L, duration).toDouble() / duration * seek.max).toInt() else 0

    private fun renderPlaybackTime(position: Long, duration: Long) {
        val elapsed = position.coerceIn(0L, if (duration > 0) duration else Long.MAX_VALUE)
        clock.text = time(elapsed)
        remainingClock.text = if (duration > 0) "−${time(duration - elapsed)}" else "—"
        clock.contentDescription = "Elapsed ${clock.text}"
        remainingClock.contentDescription = if (duration > 0)
            "${time(duration - elapsed)} remaining" else "Time remaining unavailable"
    }

    private fun renderPlayPause(playing: Boolean, animate: Boolean) {
        if (!::playbackToggle.isInitialized) return
        if (completionPending) {
            // Ended Media3 may still have playWhenReady=true, and VLC may
            // dispatch Paused after EndReached. Neither may overwrite Replay.
            playbackToggle.animate().cancel()
            visualPlaying = false
            playbackToggle.setImageResource(android.R.drawable.ic_media_play)
            playbackToggle.contentDescription = "Replay completed video"
            playbackToggle.alpha = 1f
            playbackToggle.scaleX = 1f
            playbackToggle.scaleY = 1f
            return
        }
        if (visualPlaying == playing) return
        visualPlaying = playing
        playbackToggle.animate().cancel()
        playbackToggle.setImageResource(
            if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
        )
        playbackToggle.contentDescription = if (playing) "Pause" else "Play"
        if (animate && SnapMotion.enabled(playbackToggle)) {
            playbackToggle.alpha = 0.74f
            playbackToggle.scaleX = 0.9f
            playbackToggle.scaleY = 0.9f
            playbackToggle.animate().alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(110L).start()
        } else {
            playbackToggle.alpha = 1f
            playbackToggle.scaleX = 1f
            playbackToggle.scaleY = 1f
        }
    }

    private fun hideChromeNow() {
        if (!::chrome.isInitialized) return
        chrome.animate().cancel()
        chrome.visibility = View.GONE
        layoutPlaybackStatus()
        ui.removeCallbacks(hideChrome)
        revealControlsSurface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    private fun showChrome() {
        if (!::chrome.isInitialized || floatingVideo) return
        val wasHidden = chrome.visibility != View.VISIBLE
        chrome.animate().cancel()
        chrome.visibility = View.VISIBLE
        if (wasHidden) SnapMotion.reveal(chrome)
        else chrome.alpha = 1f
        layoutPlaybackStatus()
        revealControlsSurface.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        ui.removeCallbacks(hideChrome)
        if (activePlaying() || pendingPlaying == true)
            ui.postDelayed(hideChrome, 3000L)
    }

    private fun controlButton(title: String, onClick: () -> Unit) = Button(this).apply {
        text = title
        textSize = 13f
        isAllCaps = false
        minimumHeight = dp(48)
        setTextColor(Color.WHITE)
        background = controlSurface(24)
        themedControls[this] = Unit
        stateListAnimator = null
        setOnClickListener { onClick() }
    }

    private fun controlSurface(radius: Int) = RippleDrawable(
        ColorStateList.valueOf(Color.argb(56, 255, 255, 255)),
        GradientDrawable().apply {
            setColor(androidx.core.graphics.ColorUtils.setAlphaComponent(playerPalette.background, 180))
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1).coerceAtLeast(1), androidx.core.graphics.ColorUtils.setAlphaComponent(playerPalette.accent, 75))
        },
        null,
    )

    private fun bareControlFeedback() = RippleDrawable(
        ColorStateList.valueOf(Color.argb(48, 255, 255, 255)), null,
        android.graphics.drawable.ColorDrawable(Color.WHITE),
    )
    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> "%.2f GiB".format(java.util.Locale.US, bytes / 1_073_741_824.0)
        bytes >= 1_048_576L -> "%.1f MiB".format(java.util.Locale.US, bytes / 1_048_576.0)
        else -> "${bytes / 1024} KiB"
    }

    private fun label(value: String) = TextView(this).apply {
        text = value; setTextColor(Color.WHITE); setPadding(8, 8, 8, 8)
    }
    private fun listenInterfaces(properties: android.net.LinkProperties?): String {
        // Android's public network API supplies explicit addresses without
        // relying on native interface-enumeration/netlink privileges.
        val addresses = properties?.linkAddresses.orEmpty()
            .map { it.address }.filter { !it.isLoopbackAddress && !it.isLinkLocalAddress }
            .mapNotNull { address -> address.hostAddress?.let {
                if (address is java.net.Inet6Address) "[$it]:0" else "$it:0"
            } }
        // Loopback fallback is suitable for tests only: on a real phone it
        // prevents connecting to any external torrent peers.
        return addresses.distinct().sorted().joinToString(",").ifBlank { "0.0.0.0:0,[::]:0" }
    }
    private fun time(ms: Long): String = "%02d:%02d".format((ms.coerceAtLeast(0) / 60000), (ms.coerceAtLeast(0) / 1000) % 60)
}

internal fun readBounded(input: java.io.InputStream, maximum: Int): ByteArray {
    val output = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.read(buffer, 0, minOf(buffer.size, maximum + 1 - output.size()))
        if (count < 0) break
        output.write(buffer, 0, count)
        require(output.size() <= maximum) { "File exceeds size limit" }
    }
    return output.toByteArray()
}

/** Side double taps seek ±10s. Center gestures reveal the overlay only. */
internal fun doubleTapSeekDelta(x: Float, width: Int): Long? {
    if (width <= 0 || !x.isFinite() || x < 0f || x > width) return null
    return when {
        x < width * 0.40f -> -10_000L
        x > width * 0.60f -> 10_000L
        else -> null
    }
}
