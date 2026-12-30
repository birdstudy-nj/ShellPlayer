package com.mytv.player

import android.app.Activity
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaFormat
import android.media.MediaPlayer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class PlayerActivity : Activity(), SurfaceHolder.Callback {

    private companion object {
        const val INITIAL_BARS_TIMEOUT_MS = 6_000L
        const val MANUAL_BAR_TIMEOUT_MS = 60_000L
        const val BRIEF_HUD_TIMEOUT_MS = 4_000L
        const val SEEK_RESUME_STAY_MS = 2_000L
        const val SEEK_FALLBACK_TIMEOUT_MS = 6_000L
        const val RESUME_WARMUP_PLAY_MS = 3_000L
        const val STALL_AUTORECOVER_MAX_RETRIES = 2
        const val DOUBLE_BACK_INTERVAL_MS = 2_500L
        const val SEEK_AUTO_PLAY_WINDOW_MS = 15_000L
        const val SEEK_AUTO_PLAY_COOLDOWN_MS = 800L
        const val SEEK_AUTO_PLAY_BUF_FALLBACK_MS = 3_000L
        const val SEEK_AUTO_PLAY_MAX_ATTEMPTS = 4
    }

    private enum class TopBarSource {
        NONE,
        INITIAL,
        UP_KEY,
        MENU_FOLLOW,
        SEEK
    }

    private enum class ResumeState {
        NONE,
        WAIT_PLAY_3S,
        SEEKING,
        DONE
    }

    private data class StallRecoverProfile(
        val timeoutMs: Long,
        val cooldownMs: Long,
        val minDeliveredBytes: Long,
        val minBufferedBytes: Long,
        val tierTag: String
    )

    private lateinit var shortcut: ShortcutItem
    private val isRemoteSource: Boolean
        get() = shortcut.type != SourceType.LOCAL

    private lateinit var filePath: String
    private lateinit var fileName: String
    private var fileSize: Long = 0L

    private val playlist = mutableListOf<PlaylistItem>()
    private var playlistIndex = 0

    // 主视图与控制器
    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleOverlay: SubtitleOverlayView
    private lateinit var subtitles: PlayerSubtitleController
    private lateinit var panels: PlayerPanelController

    private lateinit var topTelemetryContainer: LinearLayout
    private lateinit var topTelemetryBar: TextView
    private lateinit var topClockText: TextView
    private val clockFmt = SimpleDateFormat("HH:mm", Locale.US)
    private lateinit var alertBanner: TextView
    private lateinit var seekPreviewBox: LinearLayout
    private lateinit var seekPreviewDelta: TextView
    private lateinit var seekPreviewTarget: TextView
    private lateinit var seekPreviewHint: TextView

    // 底部精简控制栏
    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var capsuleRow: LinearLayout
    private lateinit var subTrackBtn: Button
    private lateinit var subSyncBtn: Button
    private lateinit var subStyleBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var ratioBtn: Button
    private lateinit var debugBtn: Button
    private lateinit var episodeBtn: Button

    // 顶/底栏显隐、延迟续播状态机、跳转后自动起播与解码卡死自救
    private var topBarSource: TopBarSource = TopBarSource.NONE
    private var awaitingSeekResume: Boolean = false
    private var seekCommitTimeMs: Long = 0L
    private var seekResumeLastPos: Int = -1
    private var lastBackPressMs: Long = 0L

    private var userPaused: Boolean = false
    private var isActivityPaused: Boolean = false
    private var isPlayerBuffering: Boolean = false
    private var lastBufferingStartMs: Long = 0L
    private var seekAutoPlayPending: Boolean = false
    private var seekAutoPlayIssuedAtMs: Long = 0L
    private var seekAutoPlayDeadlineMs: Long = 0L
    private var seekAutoPlayLastKickMs: Long = 0L
    private var seekAutoPlayBasePosMs: Int = -1
    private var seekAutoPlayAttempts: Int = 0

    private var resumeState: ResumeState = ResumeState.NONE
    private var pendingResumeTargetMs: Int = 0
    private var pendingResumeDelayNote: String = ""
    private var resumeWarmupBasePosMs: Int = -1
    private var resumeSeekIssuedAtMs: Long = 0L
    private var resumeSeekBasePosMs: Int = -1
    private var systemSubDisabledForSession: Boolean = false
    private var lastObservedPosMs: Int = -1
    private var lastPosChangeTimeMs: Long = 0L
    private var stallStartDeliveredBytes: Long = 0L
    private var lastAutoRecoverMs: Long = 0L
    private var autoRecoverAttempts: Int = 0
    private var autoRecoverAnchorPosMs: Int = -1
    private var cachedTracksSummary: String = "-"
    private var isTouchDraggingSeekBar: Boolean = false

    // 播放器状态
    private var mediaPlayer: MediaPlayer? = null
    private var surfaceReady = false
    private var isPrepared = false
    private var videoWidth = 0
    private var videoHeight = 0
    private var aspectMode = AspectMode.ORIGINAL

    // 音轨与文件头元数据
    @Volatile private var headerInfo: MediaHeaderInfo = MediaHeaderInfo()
    private val audioTracks = mutableListOf<PlayerPanelController.AudioItem>()
    private var selectedAudioMpIndex: Int = -1
    private var rawTrackSummary: String = ""

    private var capsuleMode = false
    private var isSeekPreviewing = false
    private var seekBasePosMs = 0
    private var seekAccumDeltaMs = 0
    private var seekHoldStartMs = 0L
    private var seekLastStepTickMs = 0L

    private var autoNextRemainingSec = 0
    private var autoNextActive = false

    private var lastProgressSaveMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    private fun normalHintText(): String = I18n.t(
        "确定:暂停  左右:快进退  上键:状态条  下键:进度/选中按钮  菜单:全展开  返回:隐藏/退出",
        "OK:Pause  L/R:Seek  Up:Stats  Down:Bar/Tools  Menu:All  Back:Hide/Exit"
    )

    private val hideHudRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true && !capsuleMode && !isSeekPreviewing && !isTouchDraggingSeekBar) {
            hudLayout.visibility = View.GONE
            if (topBarSource == TopBarSource.MENU_FOLLOW || topBarSource == TopBarSource.INITIAL) {
                hideTopBarInternal()
            }
        }
    }

    private val hideTopBarRunnable = Runnable {
        if (topBarSource == TopBarSource.UP_KEY ||
            topBarSource == TopBarSource.INITIAL ||
            topBarSource == TopBarSource.SEEK
        ) {
            hideTopBarInternal()
        }
    }

    private val hideAlertRunnable = Runnable {
        if (!autoNextActive) alertBanner.visibility = View.GONE
    }

    private val commitSeekFallbackRunnable = Runnable {
        if (isSeekPreviewing) commitSeekPreview()
    }

    private val autoNextTickRunnable = object : Runnable {
        override fun run() {
            if (!autoNextActive) return
            val nextIdx = playlistIndex + 1
            if (nextIdx >= playlist.size) {
                cancelAutoNext()
                return
            }
            if (autoNextRemainingSec <= 0) {
                cancelAutoNext()
                switchToEpisode(nextIdx)
            } else {
                val nextName = playlist[nextIdx].name
                alertBanner.text = I18n.t(
                    "${autoNextRemainingSec} 秒后自动连播下一集：$nextName（确定立即播 / 返回取消）",
                    "Next in ${autoNextRemainingSec}s: $nextName (OK to play / Back to cancel)"
                )
                alertBanner.visibility = View.VISIBLE
                autoNextRemainingSec--
                handler.postDelayed(this, 1000)
            }
        }
    }

    private val subtitleTickRunnable = object : Runnable {
        override fun run() {
            renderSubtitlesNow()
            handler.postDelayed(this, 150)
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val mp = mediaPlayer
            if (isPrepared && mp != null) {
                val pos = try { mp.currentPosition } catch (_: Exception) { -1 }
                val dur = try { mp.duration.coerceAtLeast(1) } catch (_: Exception) { 1 }
                val playing = try { mp.isPlaying } catch (_: Exception) { false }

                if (pos >= 0) {
                    val now = System.currentTimeMillis()
                    if (!playing || pos != lastObservedPosMs) {
                        if (playing && autoRecoverAnchorPosMs >= 0 && kotlin.math.abs(pos - autoRecoverAnchorPosMs) >= 1_500) {
                            autoRecoverAttempts = 0
                            autoRecoverAnchorPosMs = pos
                        } else if (autoRecoverAnchorPosMs < 0 && pos > 0) {
                            autoRecoverAnchorPosMs = pos
                        }
                        lastObservedPosMs = pos
                        lastPosChangeTimeMs = now
                        stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
                    }

                    // 跳转后若仍处于暂停态则自动唤醒；缓冲中等待 BUF_END，超 3 秒仍无 BUF_END 再由 TICK 兜底
                    if (seekAutoPlayPending && !userPaused && !isActivityPaused) {
                        if (playing) {
                            if (now - seekAutoPlayIssuedAtMs >= 500L) {
                                if (seekAutoPlayBasePosMs < 0) {
                                    seekAutoPlayBasePosMs = pos
                                } else if (pos - seekAutoPlayBasePosMs in 200..3_000) {
                                    seekAutoPlayPending = false
                                    seekAutoPlayBasePosMs = -1
                                }
                            }
                        } else {
                            seekAutoPlayBasePosMs = -1
                            val canKickOnTick = !isPlayerBuffering ||
                                (lastBufferingStartMs > 0L && now - lastBufferingStartMs >= SEEK_AUTO_PLAY_BUF_FALLBACK_MS)
                            if (canKickOnTick) {
                                checkSeekAutoPlay(mp, "TICK")
                            }
                        }
                    }

                    handleDelayedResumeTick(mp, pos, playing)
                    checkDecoderStallAutoRecover(mp, pos, dur, playing, now)

                    if (!isSeekPreviewing && !isTouchDraggingSeekBar) {
                        seekBar.progress = pos
                        currentTimeText.text = MediaFormats.formatDuration(pos.toLong())
                    }

                    val stats = AdaptiveCacheProxy.currentStats()
                    if (stats != null && stats.totalLength > 0) {
                        val bufMs = ((stats.bufferedPosition.toDouble() / stats.totalLength) * dur).toInt()
                        seekBar.secondaryProgress = bufMs.coerceIn(pos, dur)
                    }

                    val canSaveProgress = resumeState != ResumeState.WAIT_PLAY_3S &&
                        resumeState != ResumeState.SEEKING
                    if (playing && canSaveProgress && now - lastProgressSaveMs >= 10_000) {
                        saveCurrentProgress(pos.toLong(), dur.toLong())
                        lastProgressSaveMs = now
                    }
                }

                if (PlaybackDebugRecorder.isRecording()) {
                    val canSmooth = resumeState != ResumeState.WAIT_PLAY_3S &&
                        resumeState != ResumeState.SEEKING &&
                        !isSeekPreviewing &&
                        !isTouchDraggingSeekBar
                    PlaybackDebugRecorder.onPlaybackTick(
                        posMs = pos,
                        durMs = dur,
                        playing = playing,
                        canCountSmoothPlay = canSmooth,
                        resumeStateTag = resumeStateSummary(),
                        tracksSummary = cachedTracksSummary,
                        proxySummary = if (isRemoteSource) AdaptiveCacheProxy.debugDiag() else "Local"
                    )
                }

                checkSeekResumeAutoHide(mp, pos)
            }
            updateTelemetryText()
            if (::panels.isInitialized && panels.isDebugOpen) {
                panels.updateDebugStatusText()
            }
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        I18n.init(this)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val id = intent.getStringExtra("shortcut_id")
        val jsonStr = intent.getStringExtra("shortcut_json")
        val resolved = when {
            !id.isNullOrBlank() -> AppStore.findShortcut(this, id)
            !jsonStr.isNullOrBlank() -> try {
                ShortcutItem.fromJson(JSONObject(jsonStr))
            } catch (_: Exception) {
                null
            }
            else -> null
        }

        filePath = intent.getStringExtra("file_path") ?: ""
        fileName = intent.getStringExtra("file_name") ?: I18n.t("视频播放", "Video Playback")
        fileSize = intent.getLongExtra("file_size", 0L)

        if (resolved == null || filePath.isBlank()) {
            finish()
            return
        }
        shortcut = resolved

        val plJson = intent.getStringExtra("playlist_json")
        if (!plJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(plJson)
                for (i in 0 until arr.length()) {
                    playlist.add(PlaylistItem.fromJson(arr.getJSONObject(i)))
                }
            } catch (_: Exception) {
            }
        }
        if (playlist.isEmpty()) {
            playlist.add(PlaylistItem(fileName, filePath, fileSize))
            playlistIndex = 0
        } else {
            playlistIndex = intent.getIntExtra("playlist_index", 0).coerceIn(0, playlist.lastIndex)
        }

        setupUi()
        subtitles = PlayerSubtitleController(
            context = this,
            overlay = subtitleOverlay,
            host = object : PlayerSubtitleController.Host {
                override fun isFinishing(): Boolean = this@PlayerActivity.isFinishing
                override fun currentShortcut(): ShortcutItem = shortcut
                override fun currentFilePath(): String = filePath
                override fun currentFileName(): String = fileName
                override fun currentHeaderInfo(): MediaHeaderInfo = headerInfo
                override fun currentPositionMs(): Long {
                    val mp = mediaPlayer
                    return if (isPrepared && mp != null) {
                        try { mp.currentPosition.toLong() } catch (_: Exception) { 0L }
                    } else 0L
                }
                override fun isRemoteSource(): Boolean = this@PlayerActivity.isRemoteSource
                override fun showAlert(message: String) = showAlertBanner(message)
                override fun onSubtitleTrackButtonText(text: String) {
                    subTrackBtn.text = text
                }
                override fun onSubtitleSyncButtonText(text: String) {
                    subSyncBtn.text = text
                }
                override fun onSubtitleStyleContextChanged() {
                    if (::panels.isInitialized) panels.refreshStyleContext()
                }
                override fun onSubtitleTrackListChanged() {
                    if (::panels.isInitialized && panels.isTrackOpen) panels.rebuild()
                }
                override fun onRenderSubtitlesRequested() = renderSubtitlesNow()
                override fun onTelemetryDirty() = updateTelemetryText()
            }
        )
        panels = PlayerPanelController(
            context = this,
            rootLayout = rootLayout,
            host = object : PlayerPanelController.Host {
                override fun subtitles(): PlayerSubtitleController = subtitles
                override fun audioItems(): List<PlayerPanelController.AudioItem> = audioTracks
                override fun selectedAudioMpIndex(): Int = selectedAudioMpIndex
                override fun rawTrackSummary(): String = rawTrackSummary
                override fun currentAspectMode(): AspectMode = aspectMode
                override fun playlist(): List<PlaylistItem> = playlist
                override fun currentPlaylistIndex(): Int = playlistIndex
                override fun mediaSummary(): String = buildCurrentMediaSummary()

                override fun onBeforePanelOpen() {
                    capsuleMode = false
                    setCapsulesFocusable(false)
                    hudLayout.visibility = View.GONE
                    handler.removeCallbacks(hideHudRunnable)
                    if (topBarSource == TopBarSource.MENU_FOLLOW) {
                        hideTopBarInternal()
                    }
                }
                override fun onRefreshAudioTracks() = refreshAudioTracks()
                override fun onAudioSelected(item: PlayerPanelController.AudioItem) = commitAudioSelection(item)
                override fun onAspectRatioSelected(mode: AspectMode, closeAfter: Boolean) =
                    applyAspectMode(mode, showBanner = closeAfter)
                override fun onEpisodeSelected(index: Int) = switchToEpisode(index)
                override fun onSaveProgress() = saveCurrentProgressIfPrepared()
                override fun onRenderSubtitles() = renderSubtitlesNow()
                override fun showAlert(message: String, durationMs: Long) = showAlertBanner(message, durationMs)
            }
        )
        surfaceView.holder.addCallback(this)
    }

    private fun setupUi() {
        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        surfaceView = SurfaceView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
            )
            setOnClickListener {
                when {
                    panels.isOpen -> panels.close()
                    hasAnyBarVisible() -> hideAllBars()
                    else -> showHudWithTimeout(MANUAL_BAR_TIMEOUT_MS)
                }
            }
        }
        rootLayout.addView(surfaceView)

        subtitleOverlay = SubtitleOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootLayout.addView(subtitleOverlay)

        topTelemetryContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
            visibility = View.VISIBLE
        }

        topTelemetryBar = TextView(this).apply {
            text = I18n.t("正在准备播放...", "Preparing playback...")
            textSize = 13f
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = UiKit.dp(this@PlayerActivity, 16)
            }
        }
        topClockText = TextView(this).apply {
            text = clockFmt.format(Date())
            textSize = 15f
            setTextColor(Color.parseColor("#E3F2FD"))
            isSingleLine = true
        }
        topTelemetryContainer.addView(topTelemetryBar)
        topTelemetryContainer.addView(topClockText)
        topBarSource = TopBarSource.INITIAL
        rootLayout.addView(topTelemetryContainer)

        alertBanner = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#DD1E3A5F"), 6, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 18),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 18),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = UiKit.dp(this@PlayerActivity, 46)
            }
            visibility = View.GONE
        }
        rootLayout.addView(alertBanner)

        seekPreviewBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#D910141C"), 12, UiKit.ACCENT_BLUE, 2)
            setPadding(
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20),
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            visibility = View.GONE
        }
        seekPreviewDelta = TextView(this).apply {
            textSize = 28f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
        }
        seekPreviewTarget = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@PlayerActivity, 6), 0, UiKit.dp(this@PlayerActivity, 4))
        }
        seekPreviewHint = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            gravity = Gravity.CENTER
        }
        seekPreviewBox.addView(seekPreviewDelta)
        seekPreviewBox.addView(seekPreviewTarget)
        seekPreviewBox.addView(seekPreviewHint)
        rootLayout.addView(seekPreviewBox)

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#CC0F1115"))
            setPadding(
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 20)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        titleText = TextView(this).apply {
            text = fileName
            textSize = 19f
            setTextColor(UiKit.TEXT_PRIMARY)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        hudLayout.addView(titleText)

        hintText = TextView(this).apply {
            text = normalHintText()
            textSize = 12f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@PlayerActivity, 4), 0, UiKit.dp(this@PlayerActivity, 10))
        }
        hudLayout.addView(hintText)

        val seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        currentTimeText = TextView(this).apply {
            text = "00:00"
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
        }

        seekBar = SeekBar(this).apply {
            isFocusable = false
            progressDrawable = UiKit.createThreeColorSeekDrawable(this@PlayerActivity)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(UiKit.dp(this@PlayerActivity, 14), 0, UiKit.dp(this@PlayerActivity, 14), 0)
            }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        currentTimeText.text = MediaFormats.formatDuration(progress.toLong())
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isTouchDraggingSeekBar = true
                    cancelPendingAutoResume()
                    handler.removeCallbacks(hideHudRunnable)
                    if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                        awaitingSeekResume = false
                        showTopBar(TopBarSource.SEEK, autoHideMs = 0L)
                    }
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTouchDraggingSeekBar = false
                    val mp = mediaPlayer ?: return
                    if (!isPrepared || sb == null) return
                    val target = sb.progress.coerceIn(0, mp.duration.coerceAtLeast(0))
                    val now = System.currentTimeMillis()
                    userPaused = false
                    autoRecoverAttempts = 0
                    lastPosChangeTimeMs = now
                    stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
                    val targetStr = MediaFormats.formatDuration(target.toLong())
                    PlaybackDebugRecorder.startAutoSession(
                        I18n.t("拖动进度条->$targetStr", "SeekBar->$targetStr"),
                        buildCurrentMediaSummary()
                    )
                    PlaybackDebugRecorder.log("SEEKBAR", "target=$targetStr")
                    seekToPos(target)
                    showHudWithTimeout(BRIEF_HUD_TIMEOUT_MS)
                    if (topBarSource == TopBarSource.SEEK) {
                        handler.removeCallbacks(hideTopBarRunnable)
                        if (!userPaused && !isActivityPaused) {
                            awaitingSeekResume = true
                            seekCommitTimeMs = now
                            seekResumeLastPos = -1
                        } else {
                            awaitingSeekResume = false
                            handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
                        }
                    }
                }
            })
        }

        totalTimeText = TextView(this).apply {
            text = "00:00"
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
        }

        seekRow.addView(currentTimeText)
        seekRow.addView(seekBar)
        seekRow.addView(totalTimeText)
        hudLayout.addView(seekRow)

        capsuleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, UiKit.dp(this@PlayerActivity, 12), 0, 0)
        }

        subTrackBtn = createCapsuleButton(I18n.t("字幕选择", "Subtitles")) { panels.open(PlayerPanelController.Mode.SUB_TRACK) }
        subSyncBtn = createCapsuleButton(I18n.t("字幕同步", "Sub Sync")) { panels.open(PlayerPanelController.Mode.SUB_SYNC) }
        subStyleBtn = createCapsuleButton(I18n.t("字幕样式", "Sub Style")) { panels.open(PlayerPanelController.Mode.SUB_STYLE) }
        audioBtn = createCapsuleButton(I18n.t("音轨", "Audio")) { panels.open(PlayerPanelController.Mode.AUDIO) }
        ratioBtn = createCapsuleButton(I18n.t("比例：${aspectMode.label}", "Aspect: ${aspectMode.label}")) {
            panels.open(PlayerPanelController.Mode.RATIO)
        }
        debugBtn = createCapsuleButton(I18n.t("调试", "Debug")) { panels.open(PlayerPanelController.Mode.DEBUG) }
        episodeBtn = createCapsuleButton(
            I18n.t("选集 (${playlistIndex + 1}/${playlist.size})", "Episodes (${playlistIndex + 1}/${playlist.size})")
        ) { panels.open(PlayerPanelController.Mode.EPISODE) }

        capsuleRow.addView(subTrackBtn)
        capsuleRow.addView(subSyncBtn)
        capsuleRow.addView(subStyleBtn)
        capsuleRow.addView(audioBtn)
        capsuleRow.addView(ratioBtn)
        capsuleRow.addView(debugBtn)
        if (playlist.size > 1) capsuleRow.addView(episodeBtn)
        setCapsulesFocusable(false)

        hudLayout.addView(capsuleRow)
        rootLayout.addView(hudLayout)

        setContentView(rootLayout)
    }

    private fun renderSubtitlesNow() {
        if (!::subtitles.isInitialized) return
        val styleOpen = ::panels.isInitialized && panels.isStyleOpen
        val focusingAss = ::panels.isInitialized && panels.isFocusingAssScale()
        subtitles.renderNow(allowPreview = styleOpen, focusingAssScale = focusingAss)
    }

    // ==================== 诊断摘要辅助 ====================

    private fun buildCurrentMediaSummary(): String {
        val w = if (videoWidth > 0) videoWidth else headerInfo.width
        val h = if (videoHeight > 0) videoHeight else headerInfo.height
        val res = if (w > 0 && h > 0) "${w}x${h}" else "unknown"
        val vCodec = headerInfo.videoCodec.ifBlank { "HW" }
        val audio = audioTracks.firstOrNull { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }?.label
            ?: audioTracks.firstOrNull()?.label
            ?: "default"
        val sz = MediaFormats.formatSize(fileSize)
        return "$fileName ($sz) | ${shortcut.type.name} | $vCodec $res | Audio:$audio"
    }

    private fun resumeStateSummary(): String {
        return when (resumeState) {
            ResumeState.NONE -> "R:NORM"
            ResumeState.WAIT_PLAY_3S -> "R:W3S->${MediaFormats.formatDuration(pendingResumeTargetMs.toLong())}"
            ResumeState.SEEKING -> "R:SEEK->${MediaFormats.formatDuration(pendingResumeTargetMs.toLong())}"
            ResumeState.DONE -> "R:DONE"
        }
    }

    private fun selectedTracksSummary(mp: MediaPlayer?): String {
        if (!isPrepared || mp == null) return "-"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val v = try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO) } catch (_: Throwable) { -2 }
            val a = try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) } catch (_: Throwable) { -2 }
            val s = try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) } catch (_: Throwable) { -2 }
            val t = try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) } catch (_: Throwable) { -2 }
            val subPart = if (t >= 0 && s < 0) "t$t" else "s$s"
            "v$v/a$a/$subPart"
        } else {
            "a$selectedAudioMpIndex(api19)"
        }
    }

    private fun refreshSelectedTracksSummary(mp: MediaPlayer?): String {
        val summary = selectedTracksSummary(mp)
        cachedTracksSummary = summary
        return summary
    }

    // ==================== 跳转后自动唤醒 & 延迟续播 & 按码率分档自救 ====================

    private fun checkSeekAutoPlay(mp: MediaPlayer, reason: String, forceImmediate: Boolean = false) {
        if (!seekAutoPlayPending || !isPrepared || userPaused || isActivityPaused) return
        if (isSeekPreviewing || isTouchDraggingSeekBar) return
        val playing = try { mp.isPlaying } catch (_: Exception) { false }
        if (playing) return
        if (!forceImmediate && seekAutoPlayAttempts >= SEEK_AUTO_PLAY_MAX_ATTEMPTS) {
            seekAutoPlayPending = false
            return
        }
        val now = System.currentTimeMillis()
        if (!forceImmediate && now > seekAutoPlayDeadlineMs) {
            seekAutoPlayPending = false
            return
        }
        if (!forceImmediate && now - seekAutoPlayLastKickMs < SEEK_AUTO_PLAY_COOLDOWN_MS) return

        seekAutoPlayAttempts++
        seekAutoPlayLastKickMs = now
        try {
            mp.start()
            lastPosChangeTimeMs = now
            stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
            PlaybackDebugRecorder.log("AUTO_PLAY", "reason=$reason attempt=$seekAutoPlayAttempts")
            if (hudLayout.visibility == View.VISIBLE) {
                showHudWithTimeout(BRIEF_HUD_TIMEOUT_MS)
            }
            if (topBarSource == TopBarSource.SEEK) {
                awaitingSeekResume = true
                seekCommitTimeMs = now
                seekResumeLastPos = -1
                handler.removeCallbacks(hideTopBarRunnable)
            }
        } catch (e: Exception) {
            PlaybackDebugRecorder.log("AUTO_PLAY_ERR", "reason=$reason err=${e.javaClass.simpleName}:${e.message}")
        }
    }

    private fun handleDelayedResumeTick(mp: MediaPlayer, pos: Int, playing: Boolean) {
        when (resumeState) {
            ResumeState.WAIT_PLAY_3S -> {
                if (!playing || pos <= 0) return
                if (resumeWarmupBasePosMs < 0) {
                    resumeWarmupBasePosMs = pos
                }
                val playedMs = (pos - resumeWarmupBasePosMs).coerceAtLeast(0)
                if (pos >= RESUME_WARMUP_PLAY_MS && playedMs >= 2_400) {
                    val now = System.currentTimeMillis()
                    resumeState = ResumeState.SEEKING
                    resumeSeekIssuedAtMs = now
                    resumeSeekBasePosMs = -1
                    lastPosChangeTimeMs = now
                    stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
                    autoRecoverAttempts = 0
                    AdaptiveCacheProxy.setLowPrefetchMode(false)
                    val target = pendingResumeTargetMs
                    PlaybackDebugRecorder.log("RESUME_SEEK", "target=${MediaFormats.formatDuration(target.toLong())} warmupPos=${pos}ms")
                    seekToPos(target)
                    showAlertBanner(
                        I18n.t(
                            "正在续播至 ${MediaFormats.formatDuration(target.toLong())}...",
                            "Resuming to ${MediaFormats.formatDuration(target.toLong())}..."
                        ),
                        4_000L
                    )
                    if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                        showTopBar(TopBarSource.SEEK, autoHideMs = 0L)
                        awaitingSeekResume = true
                        seekCommitTimeMs = now
                        seekResumeLastPos = -1
                    }
                }
            }

            ResumeState.SEEKING -> {
                if (!playing) return
                if (System.currentTimeMillis() - resumeSeekIssuedAtMs < 400L) return
                val nearTarget = pos >= (pendingResumeTargetMs - 20_000).coerceAtLeast(0)
                if (nearTarget) {
                    if (resumeSeekBasePosMs < 0) {
                        resumeSeekBasePosMs = pos
                    } else if (pos - resumeSeekBasePosMs >= 200) {
                        resumeState = ResumeState.DONE
                        PlaybackDebugRecorder.log("RESUME_DONE", "landedPos=${MediaFormats.formatDuration(pos.toLong())}")
                        val notes = mutableListOf(
                            I18n.t(
                                "已续播至 ${MediaFormats.formatDuration(pendingResumeTargetMs.toLong())}",
                                "Resumed at ${MediaFormats.formatDuration(pendingResumeTargetMs.toLong())}"
                            )
                        )
                        if (pendingResumeDelayNote.isNotBlank()) {
                            notes.add(pendingResumeDelayNote)
                            pendingResumeDelayNote = ""
                        }
                        showAlertBanner(notes.joinToString(" · "), 3_000L)
                        disableSystemSubtitlesOnce(mp)
                    }
                }
            }

            else -> Unit
        }
    }

    /**
     * 按影片平均码率（文件大小 ÷ 时长）分档；未知时长时回退按文件大小（对应 2 小时电影的 3G / 6G / 9G 梯度）。
     */
    private fun resolveStallRecoverProfile(durMs: Int): StallRecoverProfile {
        val mb = 1024L * 1024L
        if (fileSize > 0L && durMs > 10_000) {
            val avgMbPerSec = (fileSize * 1000.0 / durMs.toDouble()) / (1024.0 * 1024.0)
            return when {
                avgMbPerSec < 0.45 -> StallRecoverProfile(7_000L, 8_000L, 10L * mb, 5L * mb, "T1(<0.45M/s)")
                avgMbPerSec < 0.90 -> StallRecoverProfile(9_000L, 10_000L, 16L * mb, 8L * mb, "T2(<0.90M/s)")
                avgMbPerSec < 1.35 -> StallRecoverProfile(11_000L, 12_000L, 22L * mb, 10L * mb, "T3(<1.35M/s)")
                else -> StallRecoverProfile(14_000L, 14_000L, 30L * mb, 12L * mb, "T4(>=1.35M/s)")
            }
        }
        if (fileSize > 0L) {
            val gb = fileSize / (1024.0 * 1024.0 * 1024.0)
            return when {
                gb < 3.0 -> StallRecoverProfile(7_000L, 8_000L, 10L * mb, 5L * mb, "S1(<3G)")
                gb < 6.0 -> StallRecoverProfile(9_000L, 10_000L, 16L * mb, 8L * mb, "S2(3-6G)")
                gb < 9.0 -> StallRecoverProfile(11_000L, 12_000L, 22L * mb, 10L * mb, "S3(6-9G)")
                else -> StallRecoverProfile(14_000L, 14_000L, 30L * mb, 12L * mb, "S4(>=9G)")
            }
        }
        return StallRecoverProfile(9_000L, 10_000L, 16L * mb, 8L * mb, "DEF")
    }

    private fun checkDecoderStallAutoRecover(
        mp: MediaPlayer,
        pos: Int,
        dur: Int,
        playing: Boolean,
        now: Long
    ) {
        if (!playing || isSeekPreviewing || isTouchDraggingSeekBar || dur <= 5_000) return
        if (resumeState == ResumeState.WAIT_PLAY_3S) return
        if (autoRecoverAttempts >= STALL_AUTORECOVER_MAX_RETRIES) return

        val profile = resolveStallRecoverProfile(dur)
        if (lastPosChangeTimeMs <= 0L || now - lastPosChangeTimeMs < profile.timeoutMs) return
        if (now - lastAutoRecoverMs < profile.cooldownMs) return
        if (resumeState == ResumeState.SEEKING && now - resumeSeekIssuedAtMs < profile.timeoutMs) return

        var deliveredSinceStall = 0L
        var bufferedNow = 0L
        if (isRemoteSource) {
            deliveredSinceStall = (AdaptiveCacheProxy.totalDeliveredBytes() - stallStartDeliveredBytes).coerceAtLeast(0L)
            bufferedNow = AdaptiveCacheProxy.currentStats()?.bufferedBytes ?: 0L
            if (deliveredSinceStall < profile.minDeliveredBytes && bufferedNow < profile.minBufferedBytes) {
                return
            }
        }

        autoRecoverAttempts++
        lastAutoRecoverMs = now
        lastPosChangeTimeMs = now
        autoRecoverAnchorPosMs = pos
        stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
        if (resumeState == ResumeState.SEEKING) {
            resumeSeekIssuedAtMs = now
            resumeSeekBasePosMs = -1
        }

        val maxTarget = (dur - 1_000).coerceAtLeast(0)
        val target = if (resumeState == ResumeState.SEEKING && pendingResumeTargetMs > 0) {
            (pendingResumeTargetMs + autoRecoverAttempts * 2_000).coerceIn(0, maxTarget)
        } else {
            val step = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                1_000 * autoRecoverAttempts
            } else {
                4_000 * autoRecoverAttempts
            }
            (pos + step).coerceIn(0, maxTarget)
        }

        PlaybackDebugRecorder.log(
            "NUDGE",
            "attempt=$autoRecoverAttempts tier=${profile.tierTag} deliv=${deliveredSinceStall / (1024L * 1024L)}M buf=${bufferedNow / (1024L * 1024L)}M from=${MediaFormats.formatDuration(pos.toLong())} to=${MediaFormats.formatDuration(target.toLong())}"
        )
        seekToPos(target, preferNextSync = true)
        showAlertBanner(
            I18n.t("检测到解码卡顿，已自动微调恢复...", "Decoder stall detected, auto-recovering..."),
            2_500L
        )
        if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
            showTopBar(TopBarSource.SEEK, autoHideMs = 0L)
            awaitingSeekResume = true
            seekCommitTimeMs = now
            seekResumeLastPos = -1
        }
    }

    private fun cancelPendingAutoResume() {
        if (resumeState == ResumeState.WAIT_PLAY_3S || resumeState == ResumeState.SEEKING) {
            resumeState = ResumeState.DONE
            pendingResumeTargetMs = 0
            pendingResumeDelayNote = ""
            PlaybackDebugRecorder.log("RESUME_CANCEL", "user seek override")
            AdaptiveCacheProxy.setLowPrefetchMode(false)
            mediaPlayer?.let { disableSystemSubtitlesOnce(it) }
        }
    }

    private fun disableSystemSubtitlesOnce(player: MediaPlayer) {
        if (systemSubDisabledForSession) return
        systemSubDisabledForSession = true
        val detail = disableSystemSubtitles(player)
        refreshSelectedTracksSummary(player)
        PlaybackDebugRecorder.log("DISABLE_SYS_SUB", detail)
    }

    // ==================== 顶/底栏统一显隐控制 ====================

    private fun hasAnyBarVisible(): Boolean {
        return capsuleMode ||
            hudLayout.visibility == View.VISIBLE ||
            topTelemetryContainer.visibility == View.VISIBLE
    }

    private fun showTopBar(source: TopBarSource, autoHideMs: Long = 0L) {
        if (source != TopBarSource.SEEK) {
            awaitingSeekResume = false
        }
        topBarSource = source
        topTelemetryContainer.visibility = View.VISIBLE
        updateTelemetryText()
        handler.removeCallbacks(hideTopBarRunnable)
        if (autoHideMs > 0L) {
            handler.postDelayed(hideTopBarRunnable, autoHideMs)
        }
    }

    private fun hideTopBarInternal() {
        handler.removeCallbacks(hideTopBarRunnable)
        awaitingSeekResume = false
        topBarSource = TopBarSource.NONE
        topTelemetryContainer.visibility = View.GONE
    }

    private fun showInitialBars() {
        if (panels.isOpen) return
        capsuleMode = false
        setCapsulesFocusable(false)
        hintText.text = normalHintText()
        hudLayout.visibility = View.VISIBLE
        showTopBar(TopBarSource.INITIAL, INITIAL_BARS_TIMEOUT_MS)
        handler.removeCallbacks(hideHudRunnable)
        if (!isSeekPreviewing && !isTouchDraggingSeekBar) {
            handler.postDelayed(hideHudRunnable, INITIAL_BARS_TIMEOUT_MS)
        }
    }

    private fun showHudWithTimeout(timeoutMs: Long) {
        if (panels.isOpen) return
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        if (!capsuleMode && !isSeekPreviewing && !isTouchDraggingSeekBar && mediaPlayer?.isPlaying == true) {
            handler.postDelayed(hideHudRunnable, timeoutMs)
        }
    }

    private fun hideAllBars() {
        capsuleMode = false
        setCapsulesFocusable(false)
        hintText.text = normalHintText()
        handler.removeCallbacks(hideHudRunnable)
        hudLayout.visibility = View.GONE
        hideTopBarInternal()
    }

    private fun checkSeekResumeAutoHide(mp: MediaPlayer, pos: Int) {
        if (!awaitingSeekResume || topBarSource != TopBarSource.SEEK) return
        val playing = try { mp.isPlaying } catch (_: Exception) { false }
        if (pos < 0 || (!playing && (!seekAutoPlayPending || userPaused || isActivityPaused))) {
            awaitingSeekResume = false
            handler.removeCallbacks(hideTopBarRunnable)
            handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            return
        }
        if (!playing) return
        val now = System.currentTimeMillis()
        if (now - seekCommitTimeMs < 350L) return

        if (resumeState == ResumeState.SEEKING &&
            pos < (pendingResumeTargetMs - 20_000).coerceAtLeast(0)
        ) {
            seekResumeLastPos = -1
            return
        }

        if (seekResumeLastPos < 0) {
            seekResumeLastPos = pos
            return
        }
        val delta = pos - seekResumeLastPos
        if (delta in 150..2500) {
            awaitingSeekResume = false
            handler.removeCallbacks(hideTopBarRunnable)
            handler.postDelayed(hideTopBarRunnable, SEEK_RESUME_STAY_MS)
        } else if (delta < 0 || delta > 2500) {
            seekResumeLastPos = pos
        }
    }

    // ==================== 底部胶囊模式 ====================

    private fun createCapsuleButton(label: String, onClick: () -> Unit): Button {
        return UiKit.tvButton(this, label, onClick = onClick).apply {
            textSize = 14f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = UiKit.dp(this@PlayerActivity, 10)
            }
        }
    }

    private fun setCapsulesFocusable(enabled: Boolean) {
        val all = listOf(subTrackBtn, subSyncBtn, subStyleBtn, audioBtn, ratioBtn, debugBtn, episodeBtn)
        all.forEach { btn ->
            btn.isFocusable = enabled
            btn.isFocusableInTouchMode = false
        }
    }

    private fun enterCapsuleMode(showTopWithMenu: Boolean) {
        if (panels.isOpen) panels.close()
        capsuleMode = true
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
        if (showTopWithMenu) {
            showTopBar(TopBarSource.MENU_FOLLOW, autoHideMs = 0L)
        }
        setCapsulesFocusable(true)
        hintText.text = I18n.t(
            "设置栏：左右选择，确定展开面板，上键取消选中，菜单/返回隐藏",
            "Tools: L/R select, OK open panel, Up unfocus, Menu/Back hide"
        )
        subTrackBtn.requestFocus()
    }

    private fun exitCapsuleModeToHud() {
        capsuleMode = false
        setCapsulesFocusable(false)
        hintText.text = normalHintText()
        showHudWithTimeout(MANUAL_BAR_TIMEOUT_MS)
    }

    // ==================== 播放生命周期 ====================

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceReady = true
        startPlayback(holder)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceReady = false
        releaseAll(saveProgress = true)
    }

    private fun startPlayback(holder: SurfaceHolder) {
        releaseAll(saveProgress = false)
        cancelAutoNext()
        panels.close()
        headerInfo = MediaHeaderInfo()
        audioTracks.clear()
        selectedAudioMpIndex = -1
        rawTrackSummary = ""
        subtitles.resetForNewMedia()

        titleText.text = fileName
        audioBtn.text = I18n.t("音轨：探测中", "Audio: Probing")
        episodeBtn.text = I18n.t("选集 (${playlistIndex + 1}/${playlist.size})", "Episodes (${playlistIndex + 1}/${playlist.size})")

        val savedPreview = AppStore.getProgress(this, AppStore.videoKeyOf(shortcut, filePath))
        val likelyResume = savedPreview != null &&
            savedPreview.positionMs > 5_000L &&
            (savedPreview.durationMs <= 0L || savedPreview.positionMs < savedPreview.durationMs - 15_000L)

        PlaybackDebugRecorder.startAutoSession(
            trigger = if (likelyResume) {
                I18n.t(
                    "续播进入(${MediaFormats.formatDuration(savedPreview!!.positionMs)})",
                    "Resume(${MediaFormats.formatDuration(savedPreview!!.positionMs)})"
                )
            } else {
                I18n.t("起播", "Start")
            },
            mediaInfo = buildCurrentMediaSummary()
        )
        PlaybackDebugRecorder.log("OPEN", "source=${shortcut.type.name} likelyResume=$likelyResume")

        hudLayout.visibility = View.VISIBLE
        showTopBar(TopBarSource.INITIAL, autoHideMs = 0L)

        val curPath = filePath
        val curName = fileName

        // 1. 后台扫描同目录外挂字幕
        Thread {
            try {
                val src = MediaSourceFactory.create(shortcut)
                val parent = MediaPathHelper.parentDir(shortcut.type, curPath)
                val subs = src.listSubtitles(parent)
                if (curPath == filePath) {
                    runOnUiThread {
                        if (curPath == filePath && !isFinishing) {
                            subtitles.onExternalSubtitlesScanned(subs)
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()

        // 2. 后台解析 MKV/MP4 文件头
        Thread {
            try {
                val src = MediaSourceFactory.create(shortcut)
                val parsed = MediaHeaderParser.parse(src, curPath, curName)
                if (curPath == filePath) {
                    headerInfo = parsed
                    val isMkv = MediaFormats.extOf(curName) in setOf("mkv", "webm")
                    if (isRemoteSource && isMkv && parsed.subtitleTracks.any { !it.isGraphic }) {
                        val sniffer = MkvLiveSubtitleSniffer(parsed.timecodeScale, parsed.subtitleTracks)
                        subtitles.liveSniffer = sniffer
                        AdaptiveCacheProxy.setLiveSubtitleSniffer(sniffer, replayCached = true)
                    }
                    runOnUiThread {
                        if (curPath == filePath && !isFinishing) {
                            if (isPrepared) refreshAudioTracks()
                            subtitles.rebuildOptionsAndAutoSelect(fileName, headerInfo, isRemoteSource)
                            if (panels.isAudioOpen) panels.rebuild()
                            PlaybackDebugRecorder.updateMediaInfo(buildCurrentMediaSummary())
                            updateTelemetryText()
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }.start()

        if (!isRemoteSource) {
            prepareMediaPlayer(holder, localFile = File(filePath), httpUrl = null)
            return
        }

        hintText.text = I18n.t(
            "正在连接 ${shortcut.type.displayName} 并启动自适应缓冲代理...",
            "Connecting to ${shortcut.type.displayName} & starting adaptive cache..."
        )
        Thread {
            try {
                val remoteSource = MediaSourceFactory.create(shortcut)
                val exactLen = if (fileSize > 0) fileSize else remoteSource.getFileLength(filePath)
                if (exactLen <= 0) {
                    throw IllegalStateException(I18n.t("无法获取远程视频文件大小", "Failed to get remote file size"))
                }
                fileSize = exactLen
                val proxyUrl = AdaptiveCacheProxy.startSession(
                    context = this,
                    source = remoteSource,
                    filePath = filePath,
                    fileName = fileName,
                    fileLength = exactLen,
                    sniffer = subtitles.liveSniffer,
                    initialLowPrefetch = likelyResume
                ) { alertMsg ->
                    runOnUiThread { showAlertBanner(alertMsg) }
                }
                runOnUiThread {
                    if (!isFinishing && surfaceReady) {
                        PlaybackDebugRecorder.updateMediaInfo(buildCurrentMediaSummary())
                        prepareMediaPlayer(holder, localFile = null, httpUrl = proxyUrl)
                    }
                }
            } catch (e: Throwable) {
                PlaybackDebugRecorder.log("OPEN_ERR", "${e.javaClass.simpleName}:${e.message}")
                runOnUiThread {
                    Toast.makeText(
                        this,
                        I18n.t(
                            "打开 ${shortcut.type.displayName} 视频失败：${e.message}",
                            "Failed to open ${shortcut.type.displayName} video: ${e.message}"
                        ),
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }
        }.start()
    }

    private fun prepareMediaPlayer(holder: SurfaceHolder, localFile: File?, httpUrl: String?) {
        val mp = MediaPlayer()
        mediaPlayer = mp
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                mp.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                mp.setAudioStreamType(AudioManager.STREAM_MUSIC)
            }

            mp.setDisplay(holder)

            if (localFile != null) {
                FileInputStream(localFile).use { fis -> mp.setDataSource(fis.fd) }
            } else if (httpUrl != null) {
                mp.setDataSource(httpUrl)
            }

            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoWidth = w
                videoHeight = h
                applyAspectRatio()
                PlaybackDebugRecorder.updateMediaInfo(buildCurrentMediaSummary())
            }

            mp.setOnSeekCompleteListener { player ->
                val cur = try { player.currentPosition } catch (_: Exception) { -1 }
                val now = System.currentTimeMillis()
                if (cur >= 0) lastObservedPosMs = cur
                lastPosChangeTimeMs = now
                stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
                PlaybackDebugRecorder.log(
                    "SEEK_COMPLETE",
                    "pos=${if (cur >= 0) MediaFormats.formatDuration(cur.toLong()) else "--"}"
                )
                if (!isPlayerBuffering) {
                    checkSeekAutoPlay(player, "SEEK_COMPLETE", forceImmediate = true)
                }
            }

            mp.setOnInfoListener { player, what, extra ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        isPlayerBuffering = false
                        PlaybackDebugRecorder.log("INFO_RENDER_START", "extra=$extra")
                        if (resumeState == ResumeState.NONE || resumeState == ResumeState.DONE) {
                            disableSystemSubtitlesOnce(player)
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        val now = System.currentTimeMillis()
                        isPlayerBuffering = true
                        lastBufferingStartMs = now
                        PlaybackDebugRecorder.log("INFO_BUF_START", "extra=$extra")
                        PlaybackDebugRecorder.resetSmoothTimer()
                        if (seekAutoPlayPending) {
                            seekAutoPlayDeadlineMs = maxOf(
                                seekAutoPlayDeadlineMs,
                                now + SEEK_AUTO_PLAY_WINDOW_MS
                            )
                        }
                        if (isRemoteSource) {
                            AdaptiveCacheProxy.reportPlayerBufferingStall()
                        }
                        if (topBarSource == TopBarSource.SEEK && !isSeekPreviewing && resumeState != ResumeState.WAIT_PLAY_3S) {
                            awaitingSeekResume = true
                            seekCommitTimeMs = now
                            seekResumeLastPos = -1
                            handler.removeCallbacks(hideTopBarRunnable)
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        isPlayerBuffering = false
                        PlaybackDebugRecorder.log("INFO_BUF_END", "extra=$extra")
                        checkSeekAutoPlay(player, "BUF_END", forceImmediate = true)
                    }
                    else -> {
                        PlaybackDebugRecorder.log("INFO", "what=$what extra=$extra")
                    }
                }
                false
            }

            mp.setOnPreparedListener { player ->
                isPrepared = true
                isPlayerBuffering = false
                videoWidth = player.videoWidth
                videoHeight = player.videoHeight
                applyAspectRatio()

                val dur = player.duration.coerceAtLeast(0)
                seekBar.max = dur
                totalTimeText.text = MediaFormats.formatDuration(dur.toLong())
                hintText.text = normalHintText()

                refreshAudioTracks()
                PlaybackDebugRecorder.updateMediaInfo(buildCurrentMediaSummary())
                PlaybackDebugRecorder.log(
                    "PREPARED",
                    "dur=${MediaFormats.formatDuration(dur.toLong())} size=${videoWidth}x${videoHeight} trk=${refreshSelectedTracksSummary(player)}"
                )

                val saved = AppStore.getProgress(this, AppStore.videoKeyOf(shortcut, filePath))
                var resumeTarget = 0
                pendingResumeDelayNote = ""
                if (saved != null) {
                    if (saved.subtitleDelayMs != 0L) {
                        subtitles.restoreDelayMs(saved.subtitleDelayMs)
                        pendingResumeDelayNote = I18n.t(
                            "已沿用${subtitles.formatSyncLabel(subtitles.delayMs)}",
                            "Restored ${subtitles.formatSyncLabel(subtitles.delayMs)}"
                        )
                    }
                    if (saved.positionMs > 5_000L && dur > 20_000 && saved.positionMs < dur - 15_000L) {
                        resumeTarget = saved.positionMs.toInt()
                    }
                }

                if (!isActivityPaused) {
                    player.start()
                    userPaused = false
                } else {
                    userPaused = true
                }
                PlaybackDebugRecorder.log("PLAYER_START", "resumeTarget=${MediaFormats.formatDuration(resumeTarget.toLong())}")
                val now = System.currentTimeMillis()
                lastProgressSaveMs = now
                lastObservedPosMs = 0
                lastPosChangeTimeMs = now
                stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
                handler.post(tickRunnable)
                handler.post(subtitleTickRunnable)

                if (resumeTarget > 0) {
                    resumeState = ResumeState.WAIT_PLAY_3S
                    pendingResumeTargetMs = resumeTarget
                    resumeWarmupBasePosMs = -1
                    hudLayout.visibility = View.VISIBLE
                    showHudWithTimeout(INITIAL_BARS_TIMEOUT_MS)
                    showTopBar(TopBarSource.SEEK, autoHideMs = 0L)
                    showAlertBanner(
                        I18n.t(
                            "即将于 3 秒后自动续播至 ${MediaFormats.formatDuration(resumeTarget.toLong())}",
                            "Auto-resuming to ${MediaFormats.formatDuration(resumeTarget.toLong())} in 3s..."
                        ),
                        4_500L
                    )
                } else {
                    resumeState = ResumeState.NONE
                    AdaptiveCacheProxy.setLowPrefetchMode(false)
                    if (pendingResumeDelayNote.isNotBlank()) {
                        showAlertBanner(pendingResumeDelayNote)
                        pendingResumeDelayNote = ""
                    }
                    showInitialBars()
                    handler.postDelayed({
                        val p = mediaPlayer
                        if (isPrepared && p != null) disableSystemSubtitlesOnce(p)
                    }, 1_500L)
                }
            }

            mp.setOnCompletionListener {
                seekAutoPlayPending = false
                isPlayerBuffering = false
                PlaybackDebugRecorder.log("COMPLETION")
                val dur = mp.duration.coerceAtLeast(0).toLong()
                saveCurrentProgress(0L, dur)
                if (playlistIndex + 1 < playlist.size) {
                    startAutoNextCountdown()
                } else {
                    hudLayout.visibility = View.VISIBLE
                    showAlertBanner(I18n.t("当前目录已全部播放完毕", "Finished playing all videos in folder"))
                }
            }

            mp.setOnErrorListener { _, what, extra ->
                seekAutoPlayPending = false
                isPlayerBuffering = false
                PlaybackDebugRecorder.log("PLAYER_ERR", "what=$what extra=$extra")
                Toast.makeText(
                    this,
                    I18n.t(
                        "电视原生内核无法播放该视频格式 (错误码: $what/$extra)",
                        "Native TV decoder cannot play this format (error: $what/$extra)"
                    ),
                    Toast.LENGTH_LONG
                ).show()
                true
            }

            PlaybackDebugRecorder.log("PREPARE_ASYNC", if (localFile != null) "local" else "proxy")
            mp.prepareAsync()
        } catch (e: Exception) {
            PlaybackDebugRecorder.log("INIT_ERR", "${e.javaClass.simpleName}:${e.message}")
            Toast.makeText(
                this,
                I18n.t("播放器初始化失败：${e.message}", "Player init failed: ${e.message}"),
                Toast.LENGTH_LONG
            ).show()
            finish()
        }
    }

    private fun disableSystemSubtitles(player: MediaPlayer): String {
        val tracks = try { player.trackInfo } catch (_: Throwable) { emptyArray() }
        if (tracks.isEmpty()) return "none"

        val actions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            val vIdx = try { player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO) } catch (_: Throwable) { -1 }
            val aIdx = try { player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) } catch (_: Throwable) { -1 }
            val sIdx = try { player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE) } catch (_: Throwable) { -1 }
            val tIdx = try { player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT) } catch (_: Throwable) { -1 }

            // 小米电视等老固件的 getSelectedTrack() 会返回分类型序号 0（v0/a0/s0 冲突），
            // 校验确认属于真实字幕轨且不与音视频轨冲突后再 deselectTrack，避免内核回退关键帧重播
            fun isRealSubtitleIndex(idx: Int): Boolean {
                if (idx !in tracks.indices) return false
                if (idx == vIdx || idx == aIdx) return false
                val tt = tracks[idx].trackType
                return tt == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE ||
                    tt == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
            }

            if (sIdx >= 0) {
                if (isRealSubtitleIndex(sIdx)) {
                    try {
                        player.deselectTrack(sIdx)
                        actions.add("s$sIdx")
                    } catch (_: Throwable) {
                        actions.add("sErr")
                    }
                } else {
                    actions.add("skipS$sIdx")
                }
            }
            if (tIdx >= 0 && tIdx != sIdx) {
                if (isRealSubtitleIndex(tIdx)) {
                    try {
                        player.deselectTrack(tIdx)
                        actions.add("t$tIdx")
                    } catch (_: Throwable) {
                        actions.add("tErr")
                    }
                } else {
                    actions.add("skipT$tIdx")
                }
            }
        } else {
            for (i in tracks.indices) {
                val tt = tracks[i].trackType
                if (tt == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE ||
                    tt == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT
                ) {
                    try {
                        player.deselectTrack(i)
                        actions.add("k$i")
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        return if (actions.isEmpty()) "none" else actions.joinToString(",")
    }

    // ==================== 音轨识别与画面比例 ====================

    private fun refreshAudioTracks() {
        val mp = mediaPlayer ?: return
        audioTracks.clear()
        val tracks = try { mp.trackInfo } catch (_: Throwable) { emptyArray() }

        val parsedAudios = headerInfo.audioTracks
        val audioMpCandidates = mutableListOf<Pair<Int, Boolean>>()
        val unknownCandidates = mutableListOf<Int>()
        val diagParts = mutableListOf<String>()

        for (i in tracks.indices) {
            val t = tracks[i]
            val mime = try { t.format?.getString(MediaFormat.KEY_MIME) ?: "" } catch (_: Throwable) { "" }
            val typeTag = when (t.trackType) {
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO -> "VID"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO -> "AUD"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT -> "TXT"
                MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE -> "SUB"
                else -> "UNK(${t.trackType})"
            }
            diagParts.add("#$i:$typeTag" + if (mime.isNotBlank()) "($mime)" else "")

            val isStandardAudio = t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO ||
                mime.startsWith("audio/", ignoreCase = true)
            if (isStandardAudio) {
                audioMpCandidates.add(i to (t.trackType != MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO))
            } else if (t.trackType == MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_UNKNOWN &&
                !mime.startsWith("video/", ignoreCase = true) &&
                !mime.startsWith("text/", ignoreCase = true) &&
                !mime.contains("sub", ignoreCase = true)
            ) {
                unknownCandidates.add(i)
            }
        }

        if (parsedAudios.size > audioMpCandidates.size && unknownCandidates.isNotEmpty()) {
            val need = parsedAudios.size - audioMpCandidates.size
            unknownCandidates.take(need).forEach { idx -> audioMpCandidates.add(idx to true) }
        }

        rawTrackSummary = I18n.t(
            "内核上报(${tracks.size}): ${diagParts.joinToString(" ")} | 文件头音轨: ${parsedAudios.size}条",
            "System(${tracks.size}): ${diagParts.joinToString(" ")} | Header audio: ${parsedAudios.size}"
        )

        val validIndices = audioMpCandidates.map { it.first }
        val sysSelected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try { mp.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO) } catch (_: Throwable) { -1 }
        } else -1

        if (sysSelected >= 0 && sysSelected in validIndices) {
            selectedAudioMpIndex = sysSelected
        } else if (selectedAudioMpIndex !in validIndices) {
            selectedAudioMpIndex = validIndices.firstOrNull() ?: -1
        }

        val totalSlots = maxOf(audioMpCandidates.size, parsedAudios.size)
        for (ordinal in 0 until totalSlots) {
            val cand = audioMpCandidates.getOrNull(ordinal)
            val mpIdx = cand?.first ?: -1
            val isFallback = cand?.second ?: false
            val parsed = parsedAudios.getOrNull(ordinal)

            val baseLabel: String
            val shortFmt: String
            if (parsed != null) {
                baseLabel = parsed.displayLabel(ordinal + 1)
                shortFmt = listOf(parsed.codec, MediaHeaderParser.friendlyChannels(parsed.channels))
                    .filter { it.isNotBlank() }
                    .joinToString(" ")
                    .ifBlank { baseLabel }
            } else {
                val sysLang = if (mpIdx >= 0) {
                    try { tracks[mpIdx].language } catch (_: Throwable) { "" }
                } else ""
                val friendly = MediaHeaderParser.friendlyLanguage(sysLang)
                val defaultName = I18n.t("音轨 ${ordinal + 1}", "Audio ${ordinal + 1}")
                baseLabel = if (friendly.isNotBlank()) "$defaultName · $friendly" else defaultName
                shortFmt = baseLabel
            }

            val finalLabel = when {
                mpIdx < 0 -> "$baseLabel " + I18n.t("[当前内核未暴露]", "[Unavailable]")
                isFallback -> "$baseLabel " + I18n.t("[兼容轨]", "[Compat]")
                else -> baseLabel
            }
            audioTracks.add(PlayerPanelController.AudioItem(mpIdx, finalLabel, shortFmt, isFallback))
        }

        val currentOpt = audioTracks.firstOrNull { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }
            ?: audioTracks.firstOrNull()
        val selectableCount = audioTracks.count { it.mediaPlayerIndex >= 0 }
        val totalCount = audioTracks.size
        val curOrder = audioTracks.indexOfFirst { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }

        val badge = when {
            totalCount == 0 -> ""
            selectableCount == totalCount -> "(${curOrder.coerceAtLeast(0) + 1}/$totalCount)"
            else -> I18n.t("(可选$selectableCount/共$totalCount)", "($selectableCount/$totalCount)")
        }

        audioBtn.text = if (currentOpt != null) {
            I18n.t("音轨$badge:${currentOpt.shortFormat}", "Audio$badge:${currentOpt.shortFormat}")
        } else {
            I18n.t("音轨", "Audio")
        }
        updateTelemetryText()
    }

    private fun commitAudioSelection(chosen: PlayerPanelController.AudioItem) {
        if (chosen.mediaPlayerIndex < 0) {
            Toast.makeText(
                this,
                I18n.t("当前设备内核未暴露该音轨", "System player did not expose this audio track"),
                Toast.LENGTH_LONG
            ).show()
            return
        }
        try {
            mediaPlayer?.selectTrack(chosen.mediaPlayerIndex)
            selectedAudioMpIndex = chosen.mediaPlayerIndex
            refreshSelectedTracksSummary(mediaPlayer)
            PlaybackDebugRecorder.log("AUDIO_SWITCH", "idx=${chosen.mediaPlayerIndex} label=${chosen.label}")
            refreshAudioTracks()
            showAlertBanner(I18n.t("已切换音轨：${chosen.label}", "Audio switched: ${chosen.label}"))
            panels.close()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                I18n.t("切换音轨失败：${e.message}", "Failed to switch audio: ${e.message}"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun applyAspectMode(mode: AspectMode, showBanner: Boolean) {
        aspectMode = mode
        ratioBtn.text = I18n.t("比例：${aspectMode.label}", "Aspect: ${aspectMode.label}")
        applyAspectRatio()
        if (showBanner) {
            showAlertBanner(I18n.t("画面比例：${aspectMode.label}", "Aspect ratio: ${aspectMode.label}"))
        }
    }

    private fun applyAspectRatio() {
        val screenW = rootLayout.width
        val screenH = rootLayout.height
        if (screenW <= 0 || screenH <= 0) return

        val screenRatio = screenW.toFloat() / screenH
        val targetW: Int
        val targetH: Int

        when (aspectMode) {
            AspectMode.FILL -> {
                targetW = screenW; targetH = screenH
            }
            AspectMode.RATIO_16_9 -> {
                val r = 16f / 9f
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
            AspectMode.RATIO_4_3 -> {
                val r = 4f / 3f
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
            AspectMode.ORIGINAL -> {
                if (videoWidth <= 0 || videoHeight <= 0) return
                val r = videoWidth.toFloat() / videoHeight
                if (r > screenRatio) {
                    targetW = screenW; targetH = (screenW / r).toInt()
                } else {
                    targetH = screenH; targetW = (screenH * r).toInt()
                }
            }
        }
        surfaceView.layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
    }

    private fun startAutoNextCountdown() {
        autoNextActive = true
        autoNextRemainingSec = 3
        handler.removeCallbacks(hideAlertRunnable)
        handler.removeCallbacks(autoNextTickRunnable)
        handler.post(autoNextTickRunnable)
    }

    private fun cancelAutoNext() {
        autoNextActive = false
        handler.removeCallbacks(autoNextTickRunnable)
        alertBanner.visibility = View.GONE
    }

    private fun switchToEpisode(index: Int) {
        if (index !in playlist.indices) return
        saveCurrentProgressIfPrepared()
        val next = playlist[index]
        playlistIndex = index
        filePath = next.path
        fileName = next.name
        fileSize = next.size
        if (surfaceReady) startPlayback(surfaceView.holder)
    }

    // ==================== 遥控器按键分发 ====================

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::panels.isInitialized && panels.handleKeyDown(keyCode, event)) return true

        if (autoNextActive) {
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                cancelAutoNext()
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
                cancelAutoNext()
                switchToEpisode(playlistIndex + 1)
                return true
            }
        }

        if (capsuleMode) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    hideAllBars()
                    lastBackPressMs = 0L
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    exitCapsuleModeToHud()
                    true
                }
                else -> super.onKeyDown(keyCode, event)
            }
        }

        return when (keyCode) {
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_SPACE -> {
                togglePlayPause()
                true
            }
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND -> {
                handleSeekKeyStep(-1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                handleSeekKeyStep(+1, event?.repeatCount ?: 0)
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (topTelemetryContainer.visibility == View.VISIBLE) {
                    hideTopBarInternal()
                } else {
                    showTopBar(TopBarSource.UP_KEY, MANUAL_BAR_TIMEOUT_MS)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (hudLayout.visibility != View.VISIBLE) {
                    showHudWithTimeout(MANUAL_BAR_TIMEOUT_MS)
                } else {
                    enterCapsuleMode(showTopWithMenu = false)
                }
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                enterCapsuleMode(showTopWithMenu = true)
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                when {
                    isSeekPreviewing -> cancelSeekPreview()
                    hasAnyBarVisible() -> {
                        hideAllBars()
                        lastBackPressMs = 0L
                    }
                    else -> {
                        val now = System.currentTimeMillis()
                        if (now - lastBackPressMs <= DOUBLE_BACK_INTERVAL_MS) {
                            finish()
                        } else {
                            lastBackPressMs = now
                            showAlertBanner(
                                I18n.t("再按一次返回键退出播放", "Press Back again to exit playback"),
                                DOUBLE_BACK_INTERVAL_MS
                            )
                        }
                    }
                }
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (::panels.isInitialized && panels.handleKeyUp(keyCode)) return true
        if ((!::panels.isInitialized || !panels.isOpen) && !capsuleMode && isSeekPreviewing && (
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
                keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD
            )
        ) {
            commitSeekPreview()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun handleSeekKeyStep(direction: Int, repeatCount: Int) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val dur = mp.duration.coerceAtLeast(0)
        if (dur <= 0) return

        cancelPendingAutoResume()

        val now = System.currentTimeMillis()
        if (!isSeekPreviewing) {
            isSeekPreviewing = true
            seekBasePosMs = mp.currentPosition
            seekAccumDeltaMs = 0
            seekHoldStartMs = now
            seekLastStepTickMs = 0L
        }

        if (repeatCount > 0 && now - seekLastStepTickMs < 150) return
        seekLastStepTickMs = now

        val heldMs = now - seekHoldStartMs
        val stepMs = when {
            heldMs >= 3000L -> 60_000
            heldMs >= 1200L -> 30_000
            else -> 10_000
        }

        val proposedTarget = (seekBasePosMs + seekAccumDeltaMs + direction * stepMs).coerceIn(0, dur)
        seekAccumDeltaMs = proposedTarget - seekBasePosMs

        val absDelta = kotlin.math.abs(seekAccumDeltaMs)
        val signLabel = if (seekAccumDeltaMs >= 0) I18n.t("快进 +", "FF +") else I18n.t("快退 -", "RW -")
        seekPreviewDelta.text = "$signLabel${MediaFormats.formatDuration(absDelta.toLong())}"
        seekPreviewTarget.text = "${MediaFormats.formatDuration(proposedTarget.toLong())} / ${MediaFormats.formatDuration(dur.toLong())}"
        seekPreviewHint.text = I18n.t(
            "松手立即跳转 · 当前步进 ${stepMs / 1000}秒（按返回取消）",
            "Release to seek · Step ${stepMs / 1000}s (Back to cancel)"
        )
        seekPreviewBox.visibility = View.VISIBLE

        if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
            awaitingSeekResume = false
            showTopBar(TopBarSource.SEEK, autoHideMs = 0L)
        }
        if (hudLayout.visibility == View.VISIBLE) {
            handler.removeCallbacks(hideHudRunnable)
        }
        seekBar.progress = proposedTarget
        currentTimeText.text = MediaFormats.formatDuration(proposedTarget.toLong())

        handler.removeCallbacks(commitSeekFallbackRunnable)
        handler.postDelayed(commitSeekFallbackRunnable, 1500)
    }

    private fun commitSeekPreview() {
        handler.removeCallbacks(commitSeekFallbackRunnable)
        val mp = mediaPlayer
        val dur = mp?.duration?.coerceAtLeast(0) ?: 0
        val target = (seekBasePosMs + seekAccumDeltaMs).coerceIn(0, dur)
        val now = System.currentTimeMillis()
        isSeekPreviewing = false
        seekPreviewBox.visibility = View.GONE
        if (isPrepared && mp != null) {
            userPaused = false
            autoRecoverAttempts = 0
            lastPosChangeTimeMs = now
            stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
            val dirTag = if (seekAccumDeltaMs >= 0) I18n.t("快进", "FF") else I18n.t("快退", "RW")
            val targetStr = MediaFormats.formatDuration(target.toLong())
            PlaybackDebugRecorder.startAutoSession("$dirTag->$targetStr", buildCurrentMediaSummary())
            PlaybackDebugRecorder.log(
                "MANUAL_SEEK",
                "from=${MediaFormats.formatDuration(seekBasePosMs.toLong())} to=$targetStr"
            )
            seekToPos(target)
        }
        if (hudLayout.visibility == View.VISIBLE) {
            showHudWithTimeout(BRIEF_HUD_TIMEOUT_MS)
        }
        if (topBarSource == TopBarSource.SEEK) {
            handler.removeCallbacks(hideTopBarRunnable)
            if (!userPaused && !isActivityPaused) {
                awaitingSeekResume = true
                seekCommitTimeMs = now
                seekResumeLastPos = -1
            } else {
                awaitingSeekResume = false
                handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
        }
    }

    private fun cancelSeekPreview() {
        handler.removeCallbacks(commitSeekFallbackRunnable)
        isSeekPreviewing = false
        seekPreviewBox.visibility = View.GONE
        if (hudLayout.visibility == View.VISIBLE) {
            showHudWithTimeout(BRIEF_HUD_TIMEOUT_MS)
        }
        if (topBarSource == TopBarSource.SEEK) {
            awaitingSeekResume = false
            handler.removeCallbacks(hideTopBarRunnable)
            handler.postDelayed(hideTopBarRunnable, SEEK_RESUME_STAY_MS)
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        if (mp.isPlaying) {
            mp.pause()
            userPaused = true
            seekAutoPlayPending = false
            PlaybackDebugRecorder.log("PAUSE")
            saveCurrentProgressIfPrepared()
            handler.removeCallbacks(hideHudRunnable)
            hudLayout.visibility = View.VISIBLE
            if (topBarSource == TopBarSource.SEEK && awaitingSeekResume) {
                awaitingSeekResume = false
                handler.removeCallbacks(hideTopBarRunnable)
                handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
            showAlertBanner(I18n.t("已暂停", "Paused"), 3_000L)
        } else {
            mp.start()
            userPaused = false
            seekAutoPlayPending = false
            PlaybackDebugRecorder.log("RESUME")
            lastPosChangeTimeMs = System.currentTimeMillis()
            stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()
            showAlertBanner(I18n.t("继续播放", "Resumed"), 1_500L)
            showHudWithTimeout(BRIEF_HUD_TIMEOUT_MS)
        }
    }

    private fun seekToPos(targetMs: Int, preferNextSync: Boolean = false) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val now = System.currentTimeMillis()
        isPlayerBuffering = false
        lastBufferingStartMs = 0L
        if (!userPaused && !isActivityPaused) {
            seekAutoPlayPending = true
            seekAutoPlayIssuedAtMs = now
            seekAutoPlayDeadlineMs = now + SEEK_AUTO_PLAY_WINDOW_MS
            seekAutoPlayLastKickMs = 0L
            seekAutoPlayBasePosMs = -1
            seekAutoPlayAttempts = 0
        }
        val modeLabel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mode = if (preferNextSync) {
                MediaPlayer.SEEK_NEXT_SYNC
            } else {
                MediaPlayer.SEEK_PREVIOUS_SYNC
            }
            mp.seekTo(targetMs.toLong(), mode)
            if (preferNextSync) "NEXT_SYNC" else "PREV_SYNC"
        } else {
            mp.seekTo(targetMs)
            "API19"
        }
        PlaybackDebugRecorder.log("SEEK_CALL", "target=${MediaFormats.formatDuration(targetMs.toLong())} mode=$modeLabel")
        PlaybackDebugRecorder.resetSmoothTimer()
        seekBar.progress = targetMs
        currentTimeText.text = MediaFormats.formatDuration(targetMs.toLong())
    }

    private fun updateTelemetryText() {
        if (topTelemetryContainer.visibility != View.VISIBLE) return
        topClockText.text = clockFmt.format(Date())
        val w = if (videoWidth > 0) videoWidth else headerInfo.width
        val h = if (videoHeight > 0) videoHeight else headerInfo.height
        val resPart = if (w > 0 && h > 0) "${w}×${h}" else I18n.t("探测中", "Probing")
        val vCodec = headerInfo.videoCodec.ifBlank { I18n.t("硬解", "HW") }

        val audioLabel = audioTracks.firstOrNull { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }?.label
            ?: audioTracks.firstOrNull()?.label
            ?: I18n.t("系统直通", "Passthrough")

        val subSyncTag = if (::subtitles.isInitialized && subtitles.activeOption.kind != SubtitleSourceKind.OFF && subtitles.delayMs != 0L) {
            " | ${subtitles.formatSyncLabel(subtitles.delayMs)}"
        } else ""

        if (!isRemoteSource) {
            topTelemetryBar.text = I18n.t(
                "本地直读 | $vCodec $resPart | 音轨: $audioLabel$subSyncTag",
                "Local | $vCodec $resPart | Audio: $audioLabel$subSyncTag"
            )
            return
        }

        val protoTag = shortcut.type.displayName
        val stats = AdaptiveCacheProxy.currentStats()
        if (stats == null) {
            topTelemetryBar.text = I18n.t(
                "$protoTag 代理连接中... | $vCodec $resPart | 音轨: $audioLabel$subSyncTag",
                "$protoTag Connecting... | $vCodec $resPart | Audio: $audioLabel$subSyncTag"
            )
        } else {
            val bufMb = stats.bufferedBytes / (1024.0 * 1024.0)
            val maxMb = stats.maxBytes / (1024.0 * 1024.0)
            val speedStr = MediaFormats.formatSpeed(stats.speedBytesPerSec)
            topTelemetryBar.text = String.format(
                Locale.US,
                I18n.t(
                    "%s | %s %s | 音轨: %s | 网速: %s | 缓存: %.1f/%.0fMB (%s)%s",
                    "%s | %s %s | Audio: %s | Speed: %s | Cache: %.1f/%.0fMB (%s)%s"
                ),
                protoTag, vCodec, resPart, audioLabel, speedStr, bufMb, maxMb, stats.tierLabel, subSyncTag
            )
        }
    }

    private fun saveCurrentProgressIfPrepared() {
        if (resumeState == ResumeState.WAIT_PLAY_3S || resumeState == ResumeState.SEEKING) return
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        try {
            val pos = mp.currentPosition.toLong()
            val dur = mp.duration.coerceAtLeast(0).toLong()
            if (dur > 0L) {
                val savePos = if (pos >= dur - 10_000L) 0L else pos
                saveCurrentProgress(savePos, dur)
            }
        } catch (_: Exception) {
        }
    }

    private fun saveCurrentProgress(positionMs: Long, durationMs: Long) {
        val delay = if (::subtitles.isInitialized) subtitles.delayMs else 0L
        if (durationMs <= 0L && delay == 0L) return
        AppStore.saveProgress(
            this,
            PlaybackRecord(
                videoKey = AppStore.videoKeyOf(shortcut, filePath),
                fileName = fileName,
                filePath = filePath,
                fileSize = fileSize,
                positionMs = positionMs,
                durationMs = durationMs,
                updatedAt = System.currentTimeMillis(),
                shortcutJson = shortcut.toJson().toString(),
                subtitleDelayMs = delay
            )
        )
    }

    private fun showAlertBanner(msg: String, durationMs: Long = 4500L) {
        if (autoNextActive) return
        alertBanner.text = msg
        alertBanner.visibility = View.VISIBLE
        handler.removeCallbacks(hideAlertRunnable)
        handler.postDelayed(hideAlertRunnable, durationMs)
    }

    private fun releaseAll(saveProgress: Boolean) {
        if (saveProgress) saveCurrentProgressIfPrepared()
        if (PlaybackDebugRecorder.isRecording()) {
            PlaybackDebugRecorder.stopActiveSession(
                reasonZh = if (saveProgress) "退出播放" else "切换播放",
                reasonEn = if (saveProgress) "Playback exited" else "Switched media"
            )
        }
        if (::subtitles.isInitialized) {
            subtitles.cancelPendingLoads()
        }
        isPrepared = false
        isSeekPreviewing = false
        autoNextActive = false
        topBarSource = TopBarSource.NONE
        awaitingSeekResume = false
        seekResumeLastPos = -1
        lastBackPressMs = 0L
        userPaused = false
        isPlayerBuffering = false
        lastBufferingStartMs = 0L
        seekAutoPlayPending = false
        seekAutoPlayIssuedAtMs = 0L
        seekAutoPlayDeadlineMs = 0L
        seekAutoPlayLastKickMs = 0L
        seekAutoPlayBasePosMs = -1
        seekAutoPlayAttempts = 0
        resumeState = ResumeState.NONE
        pendingResumeTargetMs = 0
        pendingResumeDelayNote = ""
        resumeWarmupBasePosMs = -1
        resumeSeekIssuedAtMs = 0L
        resumeSeekBasePosMs = -1
        systemSubDisabledForSession = false
        lastObservedPosMs = -1
        lastPosChangeTimeMs = 0L
        stallStartDeliveredBytes = 0L
        lastAutoRecoverMs = 0L
        autoRecoverAttempts = 0
        autoRecoverAnchorPosMs = -1
        cachedTracksSummary = "-"
        isTouchDraggingSeekBar = false
        handler.removeCallbacksAndMessages(null)
        mediaPlayer?.apply {
            try { stop() } catch (_: Exception) {}
            release()
        }
        mediaPlayer = null
        AdaptiveCacheProxy.stopCurrentSession()
    }

    override fun onResume() {
        super.onResume()
        isActivityPaused = false
    }

    override fun onPause() {
        super.onPause()
        isActivityPaused = true
        userPaused = true
        seekAutoPlayPending = false
        saveCurrentProgressIfPrepared()
        if (isPrepared && mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        PlaybackDebugRecorder.stopWebServer()
        releaseAll(saveProgress = true)
    }
}
