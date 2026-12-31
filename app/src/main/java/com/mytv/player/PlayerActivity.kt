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
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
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
        const val AUTO_HIDE_MS = 2_000L
        const val MANUAL_BAR_TIMEOUT_MS = 60_000L
        const val SEEK_FALLBACK_TIMEOUT_MS = 6_000L
        const val RESUME_WARMUP_PLAY_MS = 2_000L
        const val STALL_AUTORECOVER_MAX_RETRIES = 2
        const val DOUBLE_BACK_INTERVAL_MS = 2_000L
        const val SEEK_AUTO_PLAY_WINDOW_MS = 15_000L
        const val SEEK_AUTO_PLAY_COOLDOWN_MS = 800L
        const val SEEK_AUTO_PLAY_BUF_FALLBACK_MS = 3_000L
        const val SEEK_AUTO_PLAY_MAX_ATTEMPTS = 4
        const val FIVE_MIN_STEP_MIN_DURATION_MS = 30 * 60_000
    }

    private enum class TopBarSource {
        NONE,
        PLAY_AUTO,
        PAUSE_AUTO,
        UP_KEY,
        MENU_FOLLOW,
        SEEK_RESUME
    }

    private enum class BottomFocus {
        NONE,
        SEEKBAR,
        CAPSULES
    }

    private enum class ResumeState {
        NONE,
        WAIT_PLAY_2S,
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

    // 底部控制栏（支持完整态与贴底极简进度条态）
    private lateinit var hudLayout: LinearLayout
    private lateinit var titleText: TextView
    private lateinit var hintText: TextView
    private lateinit var seekBubbleContainer: FrameLayout
    private lateinit var seekBubbleText: TextView
    private lateinit var seekRow: LinearLayout
    private lateinit var currentTimeText: TextView
    private lateinit var totalTimeText: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var capsuleScroll: HorizontalScrollView
    private lateinit var capsuleRow: LinearLayout
    private lateinit var subTrackBtn: Button
    private lateinit var subSyncBtn: Button
    private lateinit var assStyleBtn: Button
    private lateinit var srtStyleBtn: Button
    private lateinit var audioBtn: Button
    private lateinit var ratioBtn: Button
    private lateinit var debugBtn: Button
    private lateinit var episodeBtn: Button

    // 顶/底栏显隐、焦点分层、延迟续播状态机、跳转后自动起播与解码卡死自救
    private var topBarSource: TopBarSource = TopBarSource.NONE
    private var bottomFocus: BottomFocus = BottomFocus.NONE
    private var hudCompactSeekMode: Boolean = false
    private var hudFollowSeekResume: Boolean = false
    private var awaitingPlaybackHide: Boolean = false
    private var playbackHideCommitMs: Long = 0L
    private var playbackHideLastPos: Int = -1
    private var lastBackPressMs: Long = 0L
    private var playlistEnded: Boolean = false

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

    // 快进/快退预览与跟随气泡状态
    private var isSeekPreviewing = false
    private var seekOpenedCompactHud = false
    private var seekBasePosMs = 0
    private var seekAccumDeltaMs = 0
    private var seekHoldStartMs = 0L
    private var seekLastStepTickMs = 0L
    private var lastBubbleTargetMs = 0
    private var lastBubbleDurMs = 1

    // 字幕同步模式下连按 ±10s 累加锚点
    private var syncJumpLastTargetMs = -1
    private var syncJumpLastAtMs = 0L

    private var autoNextRemainingSec = 0
    private var autoNextActive = false

    private var lastProgressSaveMs = 0L
    private val handler = Handler(Looper.getMainLooper())

    private fun normalHintText(): String = I18n.t(
        "确定:暂停  左右:快进退  上键:状态条  下键:选进度/设置  菜单:全展开  返回:隐藏/退出",
        "OK:Pause  L/R:Seek  Up:Stats  Down:Bar/Tools  Menu:All  Back:Hide/Exit"
    )

    private fun seekBarFocusHintText(): String = I18n.t(
        "进度条已选中：左右快进退  确定暂停  下键选设置栏  上键状态条  返回隐藏",
        "Seekbar selected: L/R Seek  OK Pause  Down Tools  Up Stats  Back Hide"
    )

    private fun capsuleFocusHintText(): String = I18n.t(
        "设置栏：左右选择  确定展开面板  上键退回进度条  菜单/返回隐藏",
        "Tools: L/R select  OK open panel  Up Seekbar  Menu/Back hide"
    )

    private val hideHudRunnable = Runnable {
        if (bottomFocus != BottomFocus.CAPSULES &&
            !isSeekPreviewing &&
            !isTouchDraggingSeekBar &&
            !autoNextActive &&
            !playlistEnded
        ) {
            hideHudInternal()
            if (topBarSource == TopBarSource.MENU_FOLLOW) {
                hideTopBarInternal()
            }
        }
    }

    private val hideTopBarRunnable = Runnable {
        if (topBarSource == TopBarSource.UP_KEY ||
            topBarSource == TopBarSource.PLAY_AUTO ||
            topBarSource == TopBarSource.PAUSE_AUTO ||
            topBarSource == TopBarSource.SEEK_RESUME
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
                    "${autoNextRemainingSec}秒后连播下一集：$nextName（确定播 / 返回取消）",
                    "Next in ${autoNextRemainingSec}s: $nextName (OK / Back)"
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

                    val canSaveProgress = resumeState != ResumeState.WAIT_PLAY_2S &&
                        resumeState != ResumeState.SEEKING
                    if (playing && canSaveProgress && now - lastProgressSaveMs >= 10_000) {
                        saveCurrentProgress(pos.toLong(), dur.toLong())
                        lastProgressSaveMs = now
                    }
                }

                if (PlaybackDebugRecorder.isRecording()) {
                    val canSmooth = resumeState != ResumeState.WAIT_PLAY_2S &&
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

                checkPlaybackResumeAutoHide(mp, pos)
                if (::panels.isInitialized && panels.isSyncOpen) {
                    panels.updateSyncPlayState(playing || seekAutoPlayPending)
                }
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
                    updateStyleButtonBadges()
                    if (::panels.isInitialized) panels.refreshStyleContext()
                }
                override fun onSubtitleTrackListChanged() {
                    if (::panels.isInitialized && panels.isTrackOpen) panels.rebuild()
                }
                override fun onRenderSubtitlesRequested() = renderSubtitlesNow()
                override fun onTelemetryDirty() = updateTelemetryText()
            }
        )
        updateStyleButtonBadges()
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
                override fun isPlayingNow(): Boolean {
                    val mp = mediaPlayer ?: return false
                    return isPrepared && (try { mp.isPlaying } catch (_: Exception) { false })
                }

                override fun onBeforePanelOpen() {
                    hideHudInternal()
                    if (topBarSource == TopBarSource.MENU_FOLLOW) {
                        hideTopBarInternal()
                    }
                }
                override fun onRefreshAudioTracks() = refreshAudioTracks()
                override fun onAudioSelected(item: PlayerPanelController.AudioItem) = commitAudioSelection(item)
                override fun onAspectRatioSelected(mode: AspectMode, closeAfter: Boolean) =
                    applyAspectMode(mode, showBanner = closeAfter)
                override fun onEpisodeSelected(index: Int) = switchToEpisode(index)
                override fun onSyncTogglePlayPause(): Boolean = togglePlayPauseForSubtitleSync()
                override fun onSyncQuickJump(deltaMs: Long) = quickJumpForSubtitleSync(deltaMs)
                override fun onSaveProgress() = saveCurrentProgressIfPrepared()
                override fun onRenderSubtitles() = renderSubtitlesNow()
                override fun showAlert(message: String, durationMs: Long) = showAlertBanner(message)
            }
        )
        surfaceView.holder.addCallback(this)
    }

    private fun setupUi() {
        rootLayout = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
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
                    else -> showFullHud(BottomFocus.SEEKBAR, MANUAL_BAR_TIMEOUT_MS)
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
        topBarSource = TopBarSource.PLAY_AUTO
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

        hudLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setBackgroundColor(Color.parseColor("#CC0F1115"))
            setPadding(
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 32),
                UiKit.dp(this@PlayerActivity, 18)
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
            setPadding(0, UiKit.dp(this@PlayerActivity, 4), 0, UiKit.dp(this@PlayerActivity, 8))
        }
        hudLayout.addView(hintText)

        seekBubbleContainer = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = UiKit.dp(this@PlayerActivity, 4)
            }
            visibility = View.GONE
        }
        seekBubbleText = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.WHITE)
            isSingleLine = true
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#EB152236"), 6, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 4),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 4)
            )
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            )
        }
        seekBubbleContainer.addView(seekBubbleText)
        hudLayout.addView(seekBubbleContainer)

        seekRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(
                UiKit.dp(this@PlayerActivity, 8),
                UiKit.dp(this@PlayerActivity, 4),
                UiKit.dp(this@PlayerActivity, 8),
                UiKit.dp(this@PlayerActivity, 4)
            )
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
                        val timeStr = MediaFormats.formatDuration(progress.toLong())
                        currentTimeText.text = timeStr
                        val dur = sb?.max?.coerceAtLeast(1) ?: 1
                        updateSeekBubble(progress, dur, timeStr)
                    }
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {
                    isTouchDraggingSeekBar = true
                    cancelPendingAutoResume()
                    handler.removeCallbacks(hideHudRunnable)
                    if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                        awaitingPlaybackHide = false
                        showTopBar(TopBarSource.SEEK_RESUME, autoHideMs = 0L)
                    }
                    if (sb != null) {
                        val p = sb.progress
                        updateSeekBubble(p, sb.max.coerceAtLeast(1), MediaFormats.formatDuration(p.toLong()))
                    }
                }

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    isTouchDraggingSeekBar = false
                    hideSeekBubble()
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
                    hudFollowSeekResume = true
                    handler.removeCallbacks(hideHudRunnable)
                    armPlaybackResumeAutoHide(now, withTopBar = true)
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

        capsuleScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        capsuleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, UiKit.dp(this@PlayerActivity, 10), UiKit.dp(this@PlayerActivity, 8), UiKit.dp(this@PlayerActivity, 2))
        }

        subTrackBtn = createCapsuleButton(I18n.t("字幕选择", "Subtitles")) { panels.open(PlayerPanelController.Mode.SUB_TRACK) }
        subSyncBtn = createCapsuleButton(I18n.t("字幕同步", "Sub Sync")) { panels.open(PlayerPanelController.Mode.SUB_SYNC) }
        assStyleBtn = createCapsuleButton(I18n.t("ASS样式", "ASS Style")) { panels.open(PlayerPanelController.Mode.SUB_STYLE_ASS) }
        srtStyleBtn = createCapsuleButton(I18n.t("SRT样式", "SRT Style")) { panels.open(PlayerPanelController.Mode.SUB_STYLE_SRT) }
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
        capsuleRow.addView(assStyleBtn)
        capsuleRow.addView(srtStyleBtn)
        capsuleRow.addView(audioBtn)
        capsuleRow.addView(ratioBtn)
        capsuleRow.addView(debugBtn)
        if (playlist.size > 1) capsuleRow.addView(episodeBtn)
        setCapsulesFocusable(false)

        capsuleScroll.addView(capsuleRow)
        hudLayout.addView(capsuleScroll)
        rootLayout.addView(hudLayout)

        setContentView(rootLayout)
    }

    private fun buildStyleButtonLabel(base: String, active: Boolean): CharSequence {
        if (!active) return base
        val sb = SpannableStringBuilder("$base ●")
        sb.setSpan(
            ForegroundColorSpan(Color.parseColor("#40C4FF")),
            base.length + 1,
            sb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return sb
    }

    private fun updateStyleButtonBadges() {
        if (!::assStyleBtn.isInitialized || !::srtStyleBtn.isInitialized || !::subtitles.isInitialized) return
        val fmt = subtitles.activeSubtitleFormat()
        assStyleBtn.text = buildStyleButtonLabel(
            I18n.t("ASS样式", "ASS Style"),
            fmt == PlayerSubtitleController.ActiveSubtitleFormat.ASS
        )
        srtStyleBtn.text = buildStyleButtonLabel(
            I18n.t("SRT样式", "SRT Style"),
            fmt == PlayerSubtitleController.ActiveSubtitleFormat.SRT
        )
    }

    private fun renderSubtitlesNow() {
        if (!::subtitles.isInitialized) return
        val previewMode = if (::panels.isInitialized) {
            panels.activeStylePreviewMode()
        } else {
            PlayerSubtitleController.StylePreviewMode.NONE
        }
        subtitles.renderNow(previewMode = previewMode)
    }

    // ==================== 字幕同步专属五轴播放控制（绝不弹底栏） ====================

    private fun togglePlayPauseForSubtitleSync(): Boolean {
        val mp = mediaPlayer ?: return false
        if (!isPrepared) return false
        val now = System.currentTimeMillis()
        if (hudLayout.visibility == View.VISIBLE) hideHudInternal()

        val currentlyPlaying = try { mp.isPlaying } catch (_: Exception) { false }
        return if (currentlyPlaying) {
            mp.pause()
            userPaused = true
            seekAutoPlayPending = false
            awaitingPlaybackHide = false
            PlaybackDebugRecorder.log("SYNC_PAUSE")
            saveCurrentProgressIfPrepared()

            if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                showTopBar(TopBarSource.PAUSE_AUTO, AUTO_HIDE_MS)
            }
            showAlertBanner(I18n.t("已暂停", "Paused"))
            renderSubtitlesNow()
            false
        } else {
            mp.start()
            userPaused = false
            seekAutoPlayPending = false
            PlaybackDebugRecorder.log("SYNC_RESUME")
            lastPosChangeTimeMs = now
            stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()

            armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.PLAY_AUTO)
            showAlertBanner(I18n.t("继续播放", "Resumed"))
            true
        }
    }

    private fun quickJumpForSubtitleSync(deltaMs: Long) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val dur = try { mp.duration.coerceAtLeast(0) } catch (_: Exception) { 0 }
        if (dur <= 0) return

        cancelPendingAutoResume()
        if (hudLayout.visibility == View.VISIBLE) hideHudInternal()

        val now = System.currentTimeMillis()
        val curPos = try { mp.currentPosition.coerceIn(0, dur) } catch (_: Exception) { 0 }
        val basePos = if (syncJumpLastTargetMs >= 0 && now - syncJumpLastAtMs <= 1_200L) {
            syncJumpLastTargetMs
        } else {
            curPos
        }
        val target = (basePos + deltaMs.toInt()).coerceIn(0, dur)
        syncJumpLastTargetMs = target
        syncJumpLastAtMs = now

        // 暂停态下按左右 ±10s 也统一恢复播放
        userPaused = false
        autoRecoverAttempts = 0
        lastPosChangeTimeMs = now
        stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()

        val targetStr = MediaFormats.formatDuration(target.toLong())
        val dirTag = if (deltaMs < 0L) I18n.t("字幕同步后退10秒", "SyncBack10s") else I18n.t("字幕同步前进10秒", "SyncFwd10s")
        PlaybackDebugRecorder.startAutoSession("$dirTag->$targetStr", buildCurrentMediaSummary())
        PlaybackDebugRecorder.log(
            "SYNC_JUMP",
            "from=${MediaFormats.formatDuration(curPos.toLong())} to=$targetStr"
        )

        seekToPos(target)
        val playingNow = try { mp.isPlaying } catch (_: Exception) { false }
        if (!playingNow && !isActivityPaused) {
            try { mp.start() } catch (_: Exception) {}
        }

        hudFollowSeekResume = false
        armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.SEEK_RESUME)
        val bannerMsg = if (deltaMs < 0L) {
            I18n.t("后退 10 秒 · $targetStr", "Back 10s · $targetStr")
        } else {
            I18n.t("前进 10 秒 · $targetStr", "Forward 10s · $targetStr")
        }
        showAlertBanner(bannerMsg)
        renderSubtitlesNow()
    }

    // ==================== 跟随进度条的时间气泡 ====================

    private fun updateSeekBubble(targetMs: Int, durMs: Int, text: String) {
        lastBubbleTargetMs = targetMs
        lastBubbleDurMs = durMs.coerceAtLeast(1)
        seekBubbleText.text = text
        seekBubbleContainer.visibility = View.VISIBLE
        positionSeekBubbleNow()
        seekBubbleContainer.post { positionSeekBubbleNow() }
    }

    private fun positionSeekBubbleNow() {
        if (!::seekBubbleContainer.isInitialized || seekBubbleContainer.visibility != View.VISIBLE) return
        val containerW = seekBubbleContainer.width
        val barW = seekBar.width
        if (containerW <= 0 || barW <= 0) return

        val trackW = (barW - seekBar.paddingLeft - seekBar.paddingRight).coerceAtLeast(1)
        val frac = (lastBubbleTargetMs.toFloat() / lastBubbleDurMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        val thumbCenterX = seekBar.left + seekBar.paddingLeft + trackW * frac

        seekBubbleText.measure(
            View.MeasureSpec.makeMeasureSpec(containerW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val bubbleW = seekBubbleText.measuredWidth
        val maxTx = (containerW - bubbleW).coerceAtLeast(0).toFloat()
        seekBubbleText.translationX = (thumbCenterX - bubbleW / 2f).coerceIn(0f, maxTx)
    }

    private fun hideSeekBubble() {
        if (::seekBubbleContainer.isInitialized) {
            seekBubbleContainer.visibility = View.GONE
        }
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
            ResumeState.WAIT_PLAY_2S -> "R:W2S->${MediaFormats.formatDuration(pendingResumeTargetMs.toLong())}"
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
            if (topBarSource == TopBarSource.SEEK_RESUME || hudFollowSeekResume) {
                awaitingPlaybackHide = true
                playbackHideCommitMs = now
                playbackHideLastPos = -1
                handler.removeCallbacks(hideTopBarRunnable)
                if (hudFollowSeekResume) handler.removeCallbacks(hideHudRunnable)
            }
        } catch (e: Exception) {
            PlaybackDebugRecorder.log("AUTO_PLAY_ERR", "reason=$reason err=${e.javaClass.simpleName}:${e.message}")
        }
    }

    private fun handleDelayedResumeTick(mp: MediaPlayer, pos: Int, playing: Boolean) {
        when (resumeState) {
            ResumeState.WAIT_PLAY_2S -> {
                if (!playing || pos <= 0) return
                if (resumeWarmupBasePosMs < 0) {
                    resumeWarmupBasePosMs = pos
                }
                val playedMs = (pos - resumeWarmupBasePosMs).coerceAtLeast(0)
                if (pos >= RESUME_WARMUP_PLAY_MS && playedMs >= 1_500) {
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
                            "正在续播至 ${MediaFormats.formatDuration(target.toLong())}",
                            "Resuming to ${MediaFormats.formatDuration(target.toLong())}"
                        )
                    )
                    armPlaybackResumeAutoHide(now, withTopBar = true)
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
                        showAlertBanner(notes.joinToString(" · "))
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
        if (resumeState == ResumeState.WAIT_PLAY_2S) return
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
        showAlertBanner(I18n.t("解码卡顿，已自动恢复", "Stall detected, recovering..."))
        armPlaybackResumeAutoHide(now, withTopBar = true)
    }

    private fun cancelPendingAutoResume() {
        if (resumeState == ResumeState.WAIT_PLAY_2S || resumeState == ResumeState.SEEKING) {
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

    // ==================== 顶/底栏统一显隐与焦点分层控制 ====================

    private fun hasAnyBarVisible(): Boolean {
        return bottomFocus != BottomFocus.NONE ||
            hudLayout.visibility == View.VISIBLE ||
            topTelemetryContainer.visibility == View.VISIBLE
    }

    private fun applyHudVisualMode(compact: Boolean) {
        hudCompactSeekMode = compact
        if (compact) {
            hudLayout.setBackgroundColor(Color.parseColor("#B80F1115"))
            hudLayout.setPadding(
                UiKit.dp(this, 24),
                UiKit.dp(this, 6),
                UiKit.dp(this, 24),
                UiKit.dp(this, 10)
            )
            titleText.visibility = View.GONE
            hintText.visibility = View.GONE
            capsuleScroll.visibility = View.GONE
        } else {
            hudLayout.setBackgroundColor(Color.parseColor("#CC0F1115"))
            hudLayout.setPadding(
                UiKit.dp(this, 32),
                UiKit.dp(this, 14),
                UiKit.dp(this, 32),
                UiKit.dp(this, 18)
            )
            titleText.visibility = View.VISIBLE
            hintText.visibility = View.VISIBLE
            capsuleScroll.visibility = View.VISIBLE
        }
    }

    private fun applyBottomFocusVisual(focus: BottomFocus) {
        bottomFocus = focus
        when (focus) {
            BottomFocus.NONE -> {
                setCapsulesFocusable(false)
                seekRow.background = null
                hintText.text = normalHintText()
            }
            BottomFocus.SEEKBAR -> {
                setCapsulesFocusable(false)
                seekRow.background = UiKit.roundedBg(this, Color.parseColor("#243B82F6"), 8, UiKit.ACCENT_BLUE, 2)
                hintText.text = seekBarFocusHintText()
            }
            BottomFocus.CAPSULES -> {
                seekRow.background = null
                setCapsulesFocusable(true)
                hintText.text = capsuleFocusHintText()
                subTrackBtn.requestFocus()
            }
        }
    }

    private fun showFullHud(focus: BottomFocus, autoHideMs: Long) {
        if (::panels.isInitialized && panels.isOpen) return
        hudFollowSeekResume = false
        applyHudVisualMode(compact = false)
        hudLayout.visibility = View.VISIBLE
        applyBottomFocusVisual(focus)
        handler.removeCallbacks(hideHudRunnable)
        if (autoHideMs > 0L && focus != BottomFocus.CAPSULES && !isSeekPreviewing && !isTouchDraggingSeekBar) {
            handler.postDelayed(hideHudRunnable, autoHideMs)
        }
    }

    private fun showCompactSeekHud() {
        if (::panels.isInitialized && panels.isOpen) return
        hudFollowSeekResume = false
        applyHudVisualMode(compact = true)
        applyBottomFocusVisual(BottomFocus.NONE)
        hudLayout.visibility = View.VISIBLE
        handler.removeCallbacks(hideHudRunnable)
    }

    private fun hideHudInternal() {
        handler.removeCallbacks(hideHudRunnable)
        hudFollowSeekResume = false
        hudCompactSeekMode = false
        hideSeekBubble()
        applyBottomFocusVisual(BottomFocus.NONE)
        hudLayout.visibility = View.GONE
    }

    private fun showTopBar(source: TopBarSource, autoHideMs: Long = 0L) {
        if (source != TopBarSource.SEEK_RESUME && source != TopBarSource.PLAY_AUTO) {
            if (!hudFollowSeekResume) awaitingPlaybackHide = false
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
        if (!hudFollowSeekResume) awaitingPlaybackHide = false
        topBarSource = TopBarSource.NONE
        topTelemetryContainer.visibility = View.GONE
    }

    private fun hideAllBars() {
        playlistEnded = false
        hideHudInternal()
        hideTopBarInternal()
    }

    /**
     * 启动「正常播放恢复后 2 秒隐藏」检测（用于顶栏，以及快进/拖动时的底栏同步退场）。
     */
    private fun armPlaybackResumeAutoHide(
        now: Long,
        withTopBar: Boolean,
        topSource: TopBarSource = TopBarSource.SEEK_RESUME
    ) {
        if (withTopBar && topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
            showTopBar(topSource, autoHideMs = 0L)
        }
        val manageTop = topBarSource == TopBarSource.SEEK_RESUME || topBarSource == TopBarSource.PLAY_AUTO
        if (!manageTop && !hudFollowSeekResume) return
        if (!userPaused && !isActivityPaused) {
            awaitingPlaybackHide = true
            playbackHideCommitMs = now
            playbackHideLastPos = -1
            if (manageTop) handler.removeCallbacks(hideTopBarRunnable)
            if (hudFollowSeekResume) handler.removeCallbacks(hideHudRunnable)
        } else {
            awaitingPlaybackHide = false
            if (manageTop) {
                handler.removeCallbacks(hideTopBarRunnable)
                handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
            if (hudFollowSeekResume) {
                handler.removeCallbacks(hideHudRunnable)
                handler.postDelayed(hideHudRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
        }
    }

    private fun checkPlaybackResumeAutoHide(mp: MediaPlayer, pos: Int) {
        if (!awaitingPlaybackHide) return
        val manageTop = topBarSource == TopBarSource.SEEK_RESUME || topBarSource == TopBarSource.PLAY_AUTO
        val manageHud = hudFollowSeekResume && hudLayout.visibility == View.VISIBLE
        if (!manageTop && !manageHud) {
            awaitingPlaybackHide = false
            return
        }

        val playing = try { mp.isPlaying } catch (_: Exception) { false }
        if (pos < 0 || (!playing && (!seekAutoPlayPending || userPaused || isActivityPaused))) {
            awaitingPlaybackHide = false
            if (manageTop) {
                handler.removeCallbacks(hideTopBarRunnable)
                handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
            if (manageHud) {
                handler.removeCallbacks(hideHudRunnable)
                handler.postDelayed(hideHudRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            }
            return
        }
        if (!playing) return
        val now = System.currentTimeMillis()
        if (now - playbackHideCommitMs < 350L) return

        // 自动续播预热 2 秒期间与尚未落到目标点之前，保持顶栏显示
        if (resumeState == ResumeState.WAIT_PLAY_2S) {
            playbackHideLastPos = -1
            return
        }
        if (resumeState == ResumeState.SEEKING &&
            pos < (pendingResumeTargetMs - 20_000).coerceAtLeast(0)
        ) {
            playbackHideLastPos = -1
            return
        }

        if (playbackHideLastPos < 0) {
            playbackHideLastPos = pos
            return
        }
        val delta = pos - playbackHideLastPos
        if (delta in 150..2500) {
            awaitingPlaybackHide = false
            if (manageTop) {
                handler.removeCallbacks(hideTopBarRunnable)
                handler.postDelayed(hideTopBarRunnable, AUTO_HIDE_MS)
            }
            if (manageHud) {
                handler.removeCallbacks(hideHudRunnable)
                handler.postDelayed(hideHudRunnable, AUTO_HIDE_MS)
            }
        } else if (delta < 0 || delta > 2500) {
            playbackHideLastPos = pos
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
        val all = listOf(subTrackBtn, subSyncBtn, assStyleBtn, srtStyleBtn, audioBtn, ratioBtn, debugBtn, episodeBtn)
        all.forEach { btn ->
            btn.isFocusable = enabled
            btn.isFocusableInTouchMode = false
        }
    }

    private fun enterCapsuleMode(showTopWithMenu: Boolean) {
        if (::panels.isInitialized && panels.isOpen) panels.close()
        if (showTopWithMenu) {
            showTopBar(TopBarSource.MENU_FOLLOW, autoHideMs = 0L)
        }
        showFullHud(BottomFocus.CAPSULES, autoHideMs = 0L)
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

        showFullHud(BottomFocus.NONE, autoHideMs = 0L)
        showTopBar(TopBarSource.PLAY_AUTO, autoHideMs = 0L)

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
            "正在连接 ${shortcut.type.displayName} 并启动缓冲代理...",
            "Connecting to ${shortcut.type.displayName} & starting cache..."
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
                        if ((topBarSource == TopBarSource.SEEK_RESUME || topBarSource == TopBarSource.PLAY_AUTO || hudFollowSeekResume) &&
                            !isSeekPreviewing &&
                            resumeState != ResumeState.WAIT_PLAY_2S
                        ) {
                            awaitingPlaybackHide = true
                            playbackHideCommitMs = now
                            playbackHideLastPos = -1
                            if (topBarSource == TopBarSource.SEEK_RESUME || topBarSource == TopBarSource.PLAY_AUTO) {
                                handler.removeCallbacks(hideTopBarRunnable)
                            }
                            if (hudFollowSeekResume) {
                                handler.removeCallbacks(hideHudRunnable)
                            }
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
                playlistEnded = false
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
                            "沿用${subtitles.formatSyncLabel(subtitles.delayMs)}",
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

                // 底部统一 2 秒自动隐藏；顶部在正常播放后 2 秒隐藏
                showFullHud(BottomFocus.NONE, AUTO_HIDE_MS)

                if (resumeTarget > 0) {
                    resumeState = ResumeState.WAIT_PLAY_2S
                    pendingResumeTargetMs = resumeTarget
                    resumeWarmupBasePosMs = -1
                    armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.SEEK_RESUME)
                    showAlertBanner(
                        I18n.t(
                            "2秒后自动续播至 ${MediaFormats.formatDuration(resumeTarget.toLong())}",
                            "Auto-resuming to ${MediaFormats.formatDuration(resumeTarget.toLong())} in 2s"
                        )
                    )
                } else {
                    resumeState = ResumeState.NONE
                    AdaptiveCacheProxy.setLowPrefetchMode(false)
                    if (pendingResumeDelayNote.isNotBlank()) {
                        showAlertBanner(pendingResumeDelayNote)
                        pendingResumeDelayNote = ""
                    }
                    armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.PLAY_AUTO)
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
                    playlistEnded = true
                    showFullHud(BottomFocus.NONE, autoHideMs = 0L)
                    showAlertBanner(I18n.t("当前目录已全部播放完毕", "Finished playing all videos"))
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

        if (bottomFocus == BottomFocus.CAPSULES) {
            return when (keyCode) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MENU -> {
                    hideAllBars()
                    lastBackPressMs = 0L
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    showFullHud(BottomFocus.SEEKBAR, MANUAL_BAR_TIMEOUT_MS)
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
                if (isSeekPreviewing) {
                    commitSeekPreview()
                } else {
                    togglePlayPause()
                }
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
                // 独立功能：随时开关顶部状态条（手动查看档 60 秒）
                if (topTelemetryContainer.visibility == View.VISIBLE) {
                    hideTopBarInternal()
                } else {
                    showTopBar(TopBarSource.UP_KEY, MANUAL_BAR_TIMEOUT_MS)
                }
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isSeekPreviewing) {
                    cancelSeekPreview()
                }
                if (hudLayout.visibility != View.VISIBLE || hudCompactSeekMode || bottomFocus == BottomFocus.NONE) {
                    showFullHud(BottomFocus.SEEKBAR, MANUAL_BAR_TIMEOUT_MS)
                } else {
                    enterCapsuleMode(showTopWithMenu = false)
                }
                true
            }
            KeyEvent.KEYCODE_MENU -> {
                if (isSeekPreviewing) {
                    cancelSeekPreview()
                }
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
                                I18n.t("再按一次返回键退出播放", "Press Back again to exit")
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
        if ((!::panels.isInitialized || !panels.isOpen) &&
            bottomFocus != BottomFocus.CAPSULES &&
            isSeekPreviewing && (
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

    // ==================== 4 档阶梯快进/快退 + 贴底极简进度条 ====================

    private fun formatStepLabel(stepMs: Int): String = when (stepMs) {
        300_000 -> I18n.t("5分", "5m")
        60_000 -> I18n.t("1分", "1m")
        30_000 -> I18n.t("30秒", "30s")
        else -> I18n.t("10秒", "10s")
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
            seekBasePosMs = mp.currentPosition.coerceIn(0, dur)
            seekAccumDeltaMs = 0
            seekHoldStartMs = now
            seekLastStepTickMs = 0L

            val alreadyShowingFullHud = hudLayout.visibility == View.VISIBLE && !hudCompactSeekMode
            seekOpenedCompactHud = !alreadyShowingFullHud
            if (seekOpenedCompactHud) {
                showCompactSeekHud()
            } else {
                hudFollowSeekResume = false
                handler.removeCallbacks(hideHudRunnable)
            }
            // 快进/快退同步显示顶部状态条
            if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                awaitingPlaybackHide = false
                showTopBar(TopBarSource.SEEK_RESUME, autoHideMs = 0L)
            }
        }

        val heldMs = now - seekHoldStartMs
        val allow5Min = dur >= FIVE_MIN_STEP_MIN_DURATION_MS
        val stepMs: Int
        val minIntervalMs: Long
        when {
            allow5Min && heldMs >= 4_800L -> {
                stepMs = 300_000
                minIntervalMs = 320L
            }
            heldMs >= 2_800L -> {
                stepMs = 60_000
                minIntervalMs = 150L
            }
            heldMs >= 1_200L -> {
                stepMs = 30_000
                minIntervalMs = 150L
            }
            else -> {
                stepMs = 10_000
                minIntervalMs = 150L
            }
        }

        if (repeatCount > 0 && now - seekLastStepTickMs < minIntervalMs) return
        seekLastStepTickMs = now

        val proposedTarget = (seekBasePosMs + seekAccumDeltaMs + direction * stepMs).coerceIn(0, dur)
        seekAccumDeltaMs = proposedTarget - seekBasePosMs

        val absDelta = kotlin.math.abs(seekAccumDeltaMs)
        val sign = if (seekAccumDeltaMs >= 0) "+" else "-"
        val targetStr = MediaFormats.formatDuration(proposedTarget.toLong())
        val deltaStr = MediaFormats.formatDuration(absDelta.toLong())
        val stepTag = formatStepLabel(stepMs)

        seekBar.progress = proposedTarget
        currentTimeText.text = targetStr
        updateSeekBubble(proposedTarget, dur, "$targetStr ($sign$deltaStr · $stepTag)")

        if (!hudCompactSeekMode) {
            hintText.text = I18n.t(
                "松手立即跳转 · 当前步进 $stepTag（按返回取消）",
                "Release to seek · Step $stepTag (Back to cancel)"
            )
        }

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
        hideSeekBubble()

        if (!hudCompactSeekMode) {
            hintText.text = if (bottomFocus == BottomFocus.SEEKBAR) seekBarFocusHintText() else normalHintText()
        }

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

        // 无论从精简态还是完整底栏发起快进，松手后均在恢复正常播放满 2 秒时顶/底栏同步退场
        hudFollowSeekResume = true
        handler.removeCallbacks(hideHudRunnable)
        armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.SEEK_RESUME)
    }

    private fun cancelSeekPreview() {
        handler.removeCallbacks(commitSeekFallbackRunnable)
        isSeekPreviewing = false
        hideSeekBubble()

        val curPos = mediaPlayer?.let {
            if (isPrepared) try { it.currentPosition } catch (_: Exception) { seekBasePosMs } else seekBasePosMs
        } ?: seekBasePosMs
        seekBar.progress = curPos.coerceAtLeast(0)
        currentTimeText.text = MediaFormats.formatDuration(curPos.coerceAtLeast(0).toLong())

        if (seekOpenedCompactHud) {
            hideHudInternal()
        } else {
            hudFollowSeekResume = false
            applyBottomFocusVisual(if (bottomFocus == BottomFocus.SEEKBAR) BottomFocus.SEEKBAR else BottomFocus.NONE)
            handler.removeCallbacks(hideHudRunnable)
            handler.postDelayed(
                hideHudRunnable,
                if (bottomFocus == BottomFocus.SEEKBAR) MANUAL_BAR_TIMEOUT_MS else AUTO_HIDE_MS
            )
        }
        if (topBarSource == TopBarSource.SEEK_RESUME) {
            hideTopBarInternal()
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (!isPrepared) return
        val now = System.currentTimeMillis()
        if (mp.isPlaying) {
            mp.pause()
            userPaused = true
            seekAutoPlayPending = false
            awaitingPlaybackHide = false
            PlaybackDebugRecorder.log("PAUSE")
            saveCurrentProgressIfPrepared()

            // 暂停：顶栏 + 已暂停提示 + 完整底栏同步显示，2 秒后一起隐藏
            showFullHud(BottomFocus.NONE, AUTO_HIDE_MS)
            if (topBarSource != TopBarSource.UP_KEY && topBarSource != TopBarSource.MENU_FOLLOW) {
                showTopBar(TopBarSource.PAUSE_AUTO, AUTO_HIDE_MS)
            }
            showAlertBanner(I18n.t("已暂停", "Paused"))
        } else {
            mp.start()
            userPaused = false
            seekAutoPlayPending = false
            PlaybackDebugRecorder.log("RESUME")
            lastPosChangeTimeMs = now
            stallStartDeliveredBytes = AdaptiveCacheProxy.totalDeliveredBytes()

            // 从暂停恢复播放：底栏不显示（若正亮着则立即隐藏），顶栏与继续播放提示正常播放后 2 秒隐藏
            if (hudLayout.visibility == View.VISIBLE) {
                hideHudInternal()
                if (topBarSource == TopBarSource.MENU_FOLLOW) {
                    hideTopBarInternal()
                }
            }
            armPlaybackResumeAutoHide(now, withTopBar = true, topSource = TopBarSource.PLAY_AUTO)
            showAlertBanner(I18n.t("继续播放", "Resumed"))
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
        if (resumeState == ResumeState.WAIT_PLAY_2S || resumeState == ResumeState.SEEKING) return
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
        if (::subtitles.isInitialized) {
            subtitles.snapshotCurrentMovieSettings()
        }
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

    private fun showAlertBanner(msg: String) {
        if (autoNextActive) return
        alertBanner.text = msg
        alertBanner.visibility = View.VISIBLE
        handler.removeCallbacks(hideAlertRunnable)
        handler.postDelayed(hideAlertRunnable, AUTO_HIDE_MS)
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
        seekOpenedCompactHud = false
        syncJumpLastTargetMs = -1
        syncJumpLastAtMs = 0L
        autoNextActive = false
        playlistEnded = false
        topBarSource = TopBarSource.NONE
        bottomFocus = BottomFocus.NONE
        hudCompactSeekMode = false
        hudFollowSeekResume = false
        awaitingPlaybackHide = false
        playbackHideLastPos = -1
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
        hideSeekBubble()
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
        if (isSeekPreviewing) {
            handler.removeCallbacks(commitSeekFallbackRunnable)
            isSeekPreviewing = false
            hideSeekBubble()
        }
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
