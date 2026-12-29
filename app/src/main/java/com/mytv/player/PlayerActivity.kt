package com.mytv.player

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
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
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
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
import java.util.concurrent.atomic.AtomicInteger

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

    private enum class PanelMode {
        NONE,
        SUB_TRACK,
        SUB_SYNC,
        SUB_STYLE,
        AUDIO,
        RATIO,
        DEBUG,
        EPISODE
    }

    private enum class StyleGroup {
        GENERAL,
        CN,
        EN
    }

    private enum class RowIcon {
        NONE,
        CHECK,
        PLAY,
        CROSS
    }

    private data class AudioTrackOption(
        val mediaPlayerIndex: Int,
        val label: String,
        val shortFormat: String,
        val isUnknownFallback: Boolean = false
    )

    private data class StyleRowHolder(
        val row: LinearLayout,
        val labelView: TextView,
        val colorSwatch: View,
        val leftArrow: ImageView,
        val valueView: TextView,
        val rightArrow: ImageView
    )

    private data class StallRecoverProfile(
        val timeoutMs: Long,
        val cooldownMs: Long,
        val minDeliveredBytes: Long,
        val minBufferedBytes: Long,
        val tierTag: String
    )

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    private lateinit var shortcut: ShortcutItem
    private val isRemoteSource: Boolean
        get() = shortcut.type != SourceType.LOCAL

    private lateinit var filePath: String
    private lateinit var fileName: String
    private var fileSize: Long = 0L

    private val playlist = mutableListOf<PlaylistItem>()
    private var playlistIndex = 0

    // 主视图
    private lateinit var rootLayout: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var subtitleOverlay: SubtitleOverlayView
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

    // 统一右上角自适应悬浮卡片
    private lateinit var rightPanelCard: LinearLayout
    private lateinit var panelTitleView: TextView
    private lateinit var panelSubTitleView: TextView
    private lateinit var panelScrollView: MaxHeightScrollView
    private lateinit var panelContentBox: LinearLayout
    private lateinit var panelFooterView: TextView

    // 自绘矢量图标（零字库依赖）
    private lateinit var iconArrowLeftBlue: Drawable
    private lateinit var iconArrowRightBlue: Drawable
    private lateinit var iconArrowLeftWhite: Drawable
    private lateinit var iconArrowRightWhite: Drawable
    private lateinit var iconCheck: Drawable
    private lateinit var iconPlay: Drawable
    private lateinit var iconCross: Drawable

    private var activePanel: PanelMode = PanelMode.NONE
    private var activeStyleGroup: StyleGroup = StyleGroup.GENERAL
    private var panelSelectedIndex: Int = 0
    private val panelRows = mutableListOf<LinearLayout>()
    private val styleRowHolders = mutableListOf<StyleRowHolder>()
    private var syncStatusTextView: TextView? = null
    private var syncAccelTextView: TextView? = null
    private var debugAccessUrl: String? = null

    // 顶/底栏显隐、延迟续播状态机与解码卡死自救
    private var topBarSource: TopBarSource = TopBarSource.NONE
    private var awaitingSeekResume: Boolean = false
    private var seekCommitTimeMs: Long = 0L
    private var seekResumeLastPos: Int = -1
    private var lastBackPressMs: Long = 0L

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
    private val audioTracks = mutableListOf<AudioTrackOption>()
    private var selectedAudioMpIndex: Int = -1
    private var rawTrackSummary: String = ""

    // 字幕引擎状态
    private var subtitleSettings: SubtitleSettings = SubtitleSettings()
    private val subtitleOptions = mutableListOf<SubtitleTrackOption>()
    private var activeSubtitleOption: SubtitleTrackOption =
        SubtitleTrackOption("off", "Off", SubtitleSourceKind.OFF)
    private var userManuallyPickedSubtitle = false
    private var externalSubEntries: List<MediaEntry> = emptyList()
    @Volatile private var staticSubtitleCues: List<SubtitleCue> = emptyList()
    @Volatile private var staticCuesIsBilingual: Boolean = false
    @Volatile private var liveSniffer: MkvLiveSubtitleSniffer? = null

    private var subtitleDelayMs: Long = 0L
    private var subtitleLoadingNote: String = ""
    private val subtitleLoadGen = AtomicInteger(0)

    private var syncHoldStartMs: Long = 0L
    private var syncLastStepMs: Long = 0L

    private fun buildPreviewCues(): List<SubtitleCue> {
        val focusingAssScale = activePanel == PanelMode.SUB_STYLE &&
            activeStyleGroup == StyleGroup.GENERAL &&
            panelSelectedIndex == 5 &&
            subtitleSettings.assOverrideMode != AssOverrideMode.OVERRIDE_ALL
        val previewAsAss = isCurrentSubtitleAss() || focusingAssScale

        val cues = mutableListOf<SubtitleCue>()
        cues.add(
            SubtitleCue(
                startMs = 0L,
                endMs = Long.MAX_VALUE,
                lines = listOf(
                    SubtitleLine(
                        listOf(SubtitleSpan(I18n.t("♪ 实时字幕预览（中文样式）", "♪ Real-time Chinese Preview"), null, 1.0f)),
                        SubtitleLineRole.CN
                    ),
                    SubtitleLine(
                        listOf(SubtitleSpan("Real-time Bilingual Subtitle Preview", 0xFFFFE082.toInt(), 0.72f)),
                        SubtitleLineRole.EN
                    )
                ),
                alignTop = false,
                isAss = previewAsAss
            )
        )

        if (focusingAssScale && subtitleSettings.assOverrideMode == AssOverrideMode.OVERRIDE_BOTTOM) {
            cues.add(
                SubtitleCue(
                    startMs = 0L,
                    endMs = Long.MAX_VALUE,
                    lines = listOf(
                        SubtitleLine(
                            listOf(SubtitleSpan(I18n.t("顶部 ASS 注释 / 特效预览", "Top ASS Sign / Note Preview"), 0xFF80DEEA.toInt(), 0.85f)),
                            SubtitleLineRole.CN
                        )
                    ),
                    alignTop = true,
                    isAss = true
                )
            )
        }
        return cues
    }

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
            if (activePanel == PanelMode.DEBUG) {
                updateDebugPanelStatusText()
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
        subtitleSettings = AppStore.getSubtitleSettings(this)
        activeSubtitleOption = SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF)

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

        iconArrowLeftBlue = UiKit.createArrowLeftIcon(this, 12, UiKit.ACCENT_BLUE)
        iconArrowRightBlue = UiKit.createArrowRightIcon(this, 12, UiKit.ACCENT_BLUE)
        iconArrowLeftWhite = UiKit.createArrowLeftIcon(this, 12, UiKit.TEXT_PRIMARY)
        iconArrowRightWhite = UiKit.createArrowRightIcon(this, 12, UiKit.TEXT_PRIMARY)
        iconCheck = UiKit.createCheckIcon(this, 14)
        iconPlay = UiKit.createPlayIcon(this, 13)
        iconCross = UiKit.createCrossIcon(this, 13)

        setupUi()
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
                    activePanel != PanelMode.NONE -> closeRightPanel()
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
            updateSettings(subtitleSettings)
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
                        val playing = try { mp.isPlaying } catch (_: Exception) { false }
                        handler.removeCallbacks(hideTopBarRunnable)
                        if (playing) {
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

        subTrackBtn = createCapsuleButton(I18n.t("字幕选择", "Subtitles")) { openRightPanel(PanelMode.SUB_TRACK) }
        subSyncBtn = createCapsuleButton(I18n.t("字幕同步", "Sub Sync")) { openRightPanel(PanelMode.SUB_SYNC) }
        subStyleBtn = createCapsuleButton(I18n.t("字幕样式", "Sub Style")) { openRightPanel(PanelMode.SUB_STYLE) }
        audioBtn = createCapsuleButton(I18n.t("音轨", "Audio")) { openRightPanel(PanelMode.AUDIO) }
        ratioBtn = createCapsuleButton(I18n.t("比例：${aspectMode.label}", "Aspect: ${aspectMode.label}")) {
            openRightPanel(PanelMode.RATIO)
        }
        debugBtn = createCapsuleButton(I18n.t("调试", "Debug")) { openRightPanel(PanelMode.DEBUG) }
        episodeBtn = createCapsuleButton(
            I18n.t("选集 (${playlistIndex + 1}/${playlist.size})", "Episodes (${playlistIndex + 1}/${playlist.size})")
        ) { openRightPanel(PanelMode.EPISODE) }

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

        setupRightPanelCard()
        rootLayout.addView(rightPanelCard)

        setContentView(rootLayout)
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

    // ==================== 延迟 3 秒安全续播 & 按码率分档解码卡死自救 ====================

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
                    // 跳转瞬间恢复全速自适应缓冲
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

    /**
     * 解码器缓冲水位死锁自救（按平均码率分档）：
     * 若播放态下进度停滞超过分档超时，且停滞期间代理层仍在持续狂吞流或缓存已充裕，
     * 说明并非断网而是系统解码管道死锁，自动用 SEEK_NEXT_SYNC 向前微调跳过故障关键帧。
     */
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
        if (activePanel != PanelMode.NONE) return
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
        if (activePanel != PanelMode.NONE) return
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

    /**
     * 快进/快退或自动续播后感知真实恢复播放：确认播放进度向前推进后多停留 2 秒自动隐藏顶部状态条；
     * 若处于暂停状态或无法读取进度，则 6 秒兜底隐藏。
     */
    private fun checkSeekResumeAutoHide(mp: MediaPlayer, pos: Int) {
        if (!awaitingSeekResume || topBarSource != TopBarSource.SEEK) return
        val playing = try { mp.isPlaying } catch (_: Exception) { false }
        if (!playing || pos < 0) {
            awaitingSeekResume = false
            handler.removeCallbacks(hideTopBarRunnable)
            handler.postDelayed(hideTopBarRunnable, SEEK_FALLBACK_TIMEOUT_MS)
            return
        }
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

    // ==================== 统一右上角自适应悬浮卡片 ====================

    private fun setupRightPanelCard() {
        val screenH = resources.displayMetrics.heightPixels
        val maxListHeight = (screenH * 0.64f).toInt().coerceAtLeast(UiKit.dp(this, 240))

        rightPanelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#E8141821"), 12, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 16),
                UiKit.dp(this@PlayerActivity, 12)
            )
            layoutParams = FrameLayout.LayoutParams(
                UiKit.dp(this@PlayerActivity, 340),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = UiKit.dp(this@PlayerActivity, 46)
                rightMargin = UiKit.dp(this@PlayerActivity, 24)
            }
            visibility = View.GONE
        }

        panelTitleView = TextView(this).apply {
            textSize = 18f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(this@PlayerActivity, 6))
        }
        rightPanelCard.addView(panelTitleView)

        panelSubTitleView = TextView(this).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_GREEN)
            setPadding(0, 0, 0, UiKit.dp(this@PlayerActivity, 8))
            setLineSpacing(UiKit.dp(this@PlayerActivity, 2).toFloat(), 1f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        rightPanelCard.addView(panelSubTitleView)

        panelScrollView = MaxHeightScrollView(this, maxListHeight).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        panelContentBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        panelScrollView.addView(panelContentBox)
        rightPanelCard.addView(panelScrollView)

        panelFooterView = TextView(this).apply {
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(this@PlayerActivity, 8), 0, 0)
        }
        rightPanelCard.addView(panelFooterView)
    }

    private fun openRightPanel(mode: PanelMode) {
        capsuleMode = false
        setCapsulesFocusable(false)
        hudLayout.visibility = View.GONE
        handler.removeCallbacks(hideHudRunnable)
        if (topBarSource == TopBarSource.MENU_FOLLOW) {
            hideTopBarInternal()
        }

        if (activePanel == PanelMode.DEBUG && mode != PanelMode.DEBUG) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }

        activePanel = mode
        if (mode == PanelMode.SUB_STYLE || mode == PanelMode.DEBUG) {
            panelSelectedIndex = 0
        }
        if (mode == PanelMode.DEBUG) {
            debugAccessUrl = PlaybackDebugRecorder.startWebServer()
        }
        syncHoldStartMs = 0L

        val screenW = resources.displayMetrics.widthPixels
        val targetWidth = when (mode) {
            PanelMode.RATIO ->
                (screenW * 0.25f).toInt().coerceIn(UiKit.dp(this, 250), UiKit.dp(this, 350))
            PanelMode.SUB_SYNC ->
                (screenW * 0.32f).toInt().coerceIn(UiKit.dp(this, 330), UiKit.dp(this, 440))
            PanelMode.DEBUG ->
                (screenW * 0.34f).toInt().coerceIn(UiKit.dp(this, 320), UiKit.dp(this, 420))
            PanelMode.SUB_STYLE ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(this, 350), UiKit.dp(this, 480))
            else ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(this, 340), UiKit.dp(this, 500))
        }
        val lp = rightPanelCard.layoutParams as FrameLayout.LayoutParams
        lp.width = targetWidth
        rightPanelCard.layoutParams = lp

        rebuildRightPanelContent()
        rightPanelCard.visibility = View.VISIBLE
        renderSubtitlesNow()
    }

    private fun closeRightPanel() {
        val wasSync = activePanel == PanelMode.SUB_SYNC
        val wasDebug = activePanel == PanelMode.DEBUG
        activePanel = PanelMode.NONE
        syncHoldStartMs = 0L
        rightPanelCard.visibility = View.GONE
        if (wasDebug) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }
        if (wasSync) {
            saveCurrentProgressIfPrepared()
        }
        renderSubtitlesNow()
    }

    private fun rebuildRightPanelContent() {
        panelContentBox.removeAllViews()
        panelRows.clear()
        styleRowHolders.clear()
        syncStatusTextView = null
        syncAccelTextView = null
        panelSubTitleView.visibility = View.GONE

        when (activePanel) {
            PanelMode.SUB_TRACK -> buildSubtitleTrackPanel()
            PanelMode.SUB_SYNC -> buildSubtitleSyncPanel()
            PanelMode.SUB_STYLE -> buildSubtitleStylePanel()
            PanelMode.AUDIO -> buildAudioPanel()
            PanelMode.RATIO -> buildRatioPanel()
            PanelMode.DEBUG -> buildDebugPanel()
            PanelMode.EPISODE -> buildEpisodePanel()
            PanelMode.NONE -> Unit
        }
        if (panelRows.isNotEmpty()) {
            panelSelectedIndex = panelSelectedIndex.coerceIn(0, panelRows.lastIndex)
            updatePanelHighlight()
        }
    }

    // ==================== 调试诊断卡片（手动启停 + 扫码取完整日志） ====================

    private fun buildDebugPanel() {
        panelTitleView.text = I18n.t("调试与诊断日志", "Debug & Diagnostics")
        updateDebugPanelStatusText()

        val isManual = PlaybackDebugRecorder.isManualRecording()
        val toggleLabel = if (isManual) {
            I18n.t("结束手动录制", "Stop Manual Recording")
        } else {
            I18n.t("开始手动录制", "Start Manual Recording")
        }
        val toggleRow = createSimplePanelRow(
            label = toggleLabel,
            icon = if (isManual) RowIcon.CROSS else RowIcon.PLAY,
            isActive = isManual
        ) {
            panelSelectedIndex = 0
            toggleManualDebugRecording()
        }
        panelRows.add(toggleRow)
        panelContentBox.addView(toggleRow)

        val clearRow = createSimplePanelRow(
            label = I18n.t("清空历史记录", "Clear Saved Logs"),
            icon = RowIcon.NONE,
            isActive = false
        ) {
            panelSelectedIndex = 1
            PlaybackDebugRecorder.clearAll()
            showAlertBanner(I18n.t("已清空全部诊断记录", "All debug logs cleared"), 2_000L)
            rebuildRightPanelContent()
        }
        panelRows.add(clearRow)
        panelContentBox.addView(clearRow)

        val qrBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(this@PlayerActivity, UiKit.BG_CARD, 8, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(this@PlayerActivity, 4) }
        }

        val url = debugAccessUrl
        if (url != null) {
            val qrPx = UiKit.dp(this, 146)
            val qrView = ImageView(this).apply {
                setImageBitmap(WebConfigServer.generateQrBitmap(url, qrPx))
                setBackgroundColor(Color.WHITE)
                setPadding(
                    UiKit.dp(this@PlayerActivity, 6),
                    UiKit.dp(this@PlayerActivity, 6),
                    UiKit.dp(this@PlayerActivity, 6),
                    UiKit.dp(this@PlayerActivity, 6)
                )
                layoutParams = LinearLayout.LayoutParams(qrPx, qrPx)
            }
            qrBox.addView(qrView)

            qrBox.addView(TextView(this).apply {
                text = url
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#80D8FF"))
                setPadding(0, UiKit.dp(this@PlayerActivity, 8), 0, UiKit.dp(this@PlayerActivity, 2))
            })
            qrBox.addView(TextView(this).apply {
                text = I18n.t(
                    "手机连同一 Wi-Fi 扫码查看或一键复制日志",
                    "Scan with phone on same Wi-Fi to view & copy logs"
                )
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(UiKit.TEXT_SECONDARY)
            })
        } else {
            qrBox.addView(TextView(this).apply {
                text = I18n.t(
                    "启动局域网日志服务失败，请检查网络连接",
                    "Failed to start LAN log server. Check network."
                )
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(UiKit.ACCENT_WARN)
            })
        }
        panelContentBox.addView(qrBox)

        panelFooterView.text = I18n.t(
            "起播/快进自动录至正常播放满5秒 · 返回关闭",
            "Auto-records startup/seek until 5s smooth play · Back close"
        )
    }

    private fun updateDebugPanelStatusText() {
        if (activePanel != PanelMode.DEBUG) return
        val snap = PlaybackDebugRecorder.statusSnapshot()
        panelSubTitleView.visibility = View.VISIBLE
        if (snap.isRecording) {
            panelSubTitleView.setTextColor(if (snap.isManual) UiKit.ACCENT_ORANGE else UiKit.ACCENT_GREEN)
            panelSubTitleView.text = I18n.t(
                "● 录制中：${snap.activeTrigger} (${snap.activeElapsedSec}s · ${snap.activeLines}条) | 共 ${snap.totalSessions} 段",
                "● Recording: ${snap.activeTrigger} (${snap.activeElapsedSec}s · ${snap.activeLines} lines) | ${snap.totalSessions} saved"
            )
        } else {
            panelSubTitleView.setTextColor(UiKit.TEXT_SECONDARY)
            panelSubTitleView.text = I18n.t(
                "待机中 · 已保存 ${snap.totalSessions} 段诊断记录（含自动与手动）",
                "Idle · ${snap.totalSessions} diagnostic session(s) saved"
            )
        }
    }

    private fun toggleManualDebugRecording() {
        if (PlaybackDebugRecorder.isManualRecording()) {
            PlaybackDebugRecorder.stopManualSession()
            showAlertBanner(I18n.t("已结束手动录制，可立即扫码获取日志", "Manual recording stopped. Scan QR to view."), 2_500L)
        } else {
            PlaybackDebugRecorder.startManualSession(buildCurrentMediaSummary())
            showAlertBanner(I18n.t("已开始手动录制，复现问题后回来点结束即可", "Manual recording started."), 2_500L)
        }
        rebuildRightPanelContent()
    }

    private fun buildSubtitleTrackPanel() {
        panelTitleView.text = I18n.t("字幕选择", "Subtitles")
        panelSubTitleView.visibility = View.GONE
        panelSelectedIndex = subtitleOptions.indexOfFirst { it.id == activeSubtitleOption.id }.coerceAtLeast(0)

        subtitleOptions.forEachIndexed { idx, opt ->
            val isActive = opt.id == activeSubtitleOption.id
            val row = createSimplePanelRow(
                label = opt.label,
                icon = if (isActive) RowIcon.CHECK else RowIcon.NONE,
                isActive = isActive,
                singleLineMiddle = true
            ) {
                panelSelectedIndex = idx
                selectSubtitleOption(opt, manual = true)
                closeRightPanel()
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = I18n.t("上下选择 · 确定生效 · 返回关闭", "Up/Down select · OK apply · Back close")
    }

    private fun buildSubtitleSyncPanel() {
        panelTitleView.text = I18n.t("字幕同步", "Subtitle Sync")
        panelSubTitleView.visibility = View.GONE

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(this@PlayerActivity, UiKit.BG_CARD, 8, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 14),
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 14)
            )
        }

        val statusTv = TextView(this).apply {
            text = formatSyncLabel(subtitleDelayMs)
            textSize = 21f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
            isSingleLine = true
        }
        syncStatusTextView = statusTv
        box.addView(statusTv)

        val arrowPx = UiKit.dp(this, 11)
        val hintRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(this@PlayerActivity, 8), 0, UiKit.dp(this@PlayerActivity, 6))
        }
        hintRow.addView(ImageView(this).apply {
            setImageDrawable(iconArrowLeftWhite)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                rightMargin = UiKit.dp(this@PlayerActivity, 4)
            }
        })
        hintRow.addView(TextView(this).apply {
            text = I18n.t("左键提前(字慢了)", "Earlier (Left)")
            textSize = 12f
            isSingleLine = true
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        hintRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(this@PlayerActivity, 12), 1)
        })
        hintRow.addView(TextView(this).apply {
            text = I18n.t("右键推迟(字快了)", "Later (Right)")
            textSize = 12f
            isSingleLine = true
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        hintRow.addView(ImageView(this).apply {
            setImageDrawable(iconArrowRightWhite)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                leftMargin = UiKit.dp(this@PlayerActivity, 4)
            }
        })
        box.addView(hintRow)

        val accelTv = TextView(this).apply {
            textSize = 11f
            setTextColor(UiKit.ACCENT_GREEN)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(0, 0, 0, UiKit.dp(this@PlayerActivity, 6))
            visibility = View.GONE
        }
        syncAccelTextView = accelTv
        box.addView(accelTv)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(this@PlayerActivity, 4) }
        }

        fun syncPill(
            txt: String,
            leftIcon: Drawable? = null,
            rightIcon: Drawable? = null,
            weight: Float = 1f,
            action: () -> Unit
        ): LinearLayout {
            val pillArrowPx = UiKit.dp(this, 10)
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = false
                isClickable = true
                background = UiKit.roundedBg(this@PlayerActivity, Color.parseColor("#26354D"), 6, UiKit.BORDER_NORMAL, 1)
                setPadding(
                    UiKit.dp(this@PlayerActivity, 6),
                    UiKit.dp(this@PlayerActivity, 8),
                    UiKit.dp(this@PlayerActivity, 6),
                    UiKit.dp(this@PlayerActivity, 8)
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                    leftMargin = UiKit.dp(this@PlayerActivity, 3)
                    rightMargin = UiKit.dp(this@PlayerActivity, 3)
                }
                if (leftIcon != null) {
                    addView(ImageView(this@PlayerActivity).apply {
                        setImageDrawable(leftIcon)
                        layoutParams = LinearLayout.LayoutParams(pillArrowPx, pillArrowPx).apply {
                            rightMargin = UiKit.dp(this@PlayerActivity, 4)
                        }
                    })
                }
                addView(TextView(this@PlayerActivity).apply {
                    text = txt
                    textSize = 12f
                    isSingleLine = true
                    setTextColor(UiKit.TEXT_PRIMARY)
                })
                if (rightIcon != null) {
                    addView(ImageView(this@PlayerActivity).apply {
                        setImageDrawable(rightIcon)
                        layoutParams = LinearLayout.LayoutParams(pillArrowPx, pillArrowPx).apply {
                            leftMargin = UiKit.dp(this@PlayerActivity, 4)
                        }
                    })
                }
                setOnClickListener { action() }
            }
        }

        btnRow.addView(syncPill(I18n.t("提前0.1s", "-0.1s"), leftIcon = iconArrowLeftWhite, weight = 1.15f) { stepSyncBy(-100L) })
        btnRow.addView(syncPill(I18n.t("归零", "Reset"), weight = 0.7f) { resetSyncOffset() })
        btnRow.addView(syncPill(I18n.t("推迟0.1s", "+0.1s"), rightIcon = iconArrowRightWhite, weight = 1.15f) { stepSyncBy(+100L) })
        box.addView(btnRow)

        panelContentBox.addView(box)
        panelFooterView.text = I18n.t("短按0.1s · 长按加速 · 确定归零 · 关闭自动记住", "Tap 0.1s · Hold fast · OK reset · Auto-saved")
    }

    // ==================== 分组式字幕样式面板（通用 / 中文 / 英文） ====================

    private fun buildSubtitleStylePanel() {
        panelTitleView.text = I18n.t("字幕样式", "Subtitle Style")
        updateStylePanelSubtitleTip()

        val arrowPx = UiKit.dp(this, 10)
        val swatchPx = UiKit.dp(this, 15)
        val labels = when (activeStyleGroup) {
            StyleGroup.GENERAL -> listOf(
                I18n.t("样式分组", "Group"),
                I18n.t("双语显示", "Bilingual"),
                I18n.t("垂直位置", "Position"),
                I18n.t("文字背景", "Background"),
                I18n.t("ASS 样式", "ASS Mode"),
                I18n.t("ASS 放大比率", "ASS Scale"),
                I18n.t("恢复默认样式", "Reset Defaults")
            )
            StyleGroup.CN, StyleGroup.EN -> listOf(
                I18n.t("样式分组", "Group"),
                I18n.t("文字大小", "Font Size"),
                I18n.t("字重粗细", "Weight"),
                I18n.t("文字颜色", "Color"),
                I18n.t("文字深浅", "Brightness"),
                I18n.t("边框粗细", "Border"),
                I18n.t("边框深浅", "Border Depth")
            )
        }

        labels.forEachIndexed { idx, label ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(
                    UiKit.dp(this@PlayerActivity, 12),
                    UiKit.dp(this@PlayerActivity, 9),
                    UiKit.dp(this@PlayerActivity, 12),
                    UiKit.dp(this@PlayerActivity, 9)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = UiKit.dp(this@PlayerActivity, 6) }
                setOnClickListener {
                    panelSelectedIndex = idx
                    updatePanelHighlight()
                    adjustStyleRow(idx, +1, fromConfirm = true)
                }
            }
            val labelTv = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(UiKit.TEXT_PRIMARY)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(labelTv)

            val valBox = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val swatchView = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(swatchPx, swatchPx).apply {
                    rightMargin = UiKit.dp(this@PlayerActivity, 7)
                }
                visibility = View.GONE
            }
            val leftIv = ImageView(this).apply {
                setImageDrawable(iconArrowLeftBlue)
                layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                    rightMargin = UiKit.dp(this@PlayerActivity, 6)
                }
            }
            val valTv = TextView(this).apply {
                textSize = 14f
                isSingleLine = true
                setTextColor(UiKit.ACCENT_BLUE)
            }
            val rightIv = ImageView(this).apply {
                setImageDrawable(iconArrowRightBlue)
                layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                    leftMargin = UiKit.dp(this@PlayerActivity, 6)
                }
            }
            valBox.addView(swatchView)
            valBox.addView(leftIv)
            valBox.addView(valTv)
            valBox.addView(rightIv)
            row.addView(valBox)

            panelRows.add(row)
            styleRowHolders.add(StyleRowHolder(row, labelTv, swatchView, leftIv, valTv, rightIv))
            panelContentBox.addView(row)
        }
        refreshStyleRowValues()
        panelFooterView.text = I18n.t(
            "第1行左右切分组(通用/中文/英文) · 实时生效全局保存",
            "Row 1 L/R switches Group · Live preview & auto-saved"
        )
    }

    private fun isCurrentSubtitleAss(): Boolean {
        return when (activeSubtitleOption.kind) {
            SubtitleSourceKind.EXTERNAL -> {
                val ext = MediaFormats.extOf(activeSubtitleOption.externalName)
                ext == "ass" || ext == "ssa"
            }
            SubtitleSourceKind.EMBEDDED_LOCAL, SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val codec = activeSubtitleOption.embeddedTrack?.codec ?: ""
                codec.equals("ASS", ignoreCase = true) || codec.equals("SSA", ignoreCase = true)
            }
            else -> false
        }
    }

    private fun currentEditingLangStyle(): SubtitleLangStyle {
        return if (activeStyleGroup == StyleGroup.EN) subtitleSettings.enStyle else subtitleSettings.cnStyle
    }

    private fun isStyleRowDisabled(rowIdx: Int): Boolean {
        if (rowIdx == 0) return false
        return when (activeStyleGroup) {
            StyleGroup.GENERAL -> {
                rowIdx == 5 && subtitleSettings.assOverrideMode == AssOverrideMode.OVERRIDE_ALL
            }
            StyleGroup.CN, StyleGroup.EN -> {
                val assPreserveAll = isCurrentSubtitleAss() &&
                    subtitleSettings.assOverrideMode == AssOverrideMode.PRESERVE_ALL
                when (rowIdx) {
                    1, 3, 4 -> assPreserveAll
                    6 -> currentEditingLangStyle().strokeMode == 0
                    else -> false
                }
            }
        }
    }

    private fun updateStylePanelSubtitleTip() {
        panelSubTitleView.visibility = View.VISIBLE
        if (isCurrentSubtitleAss()) {
            when (subtitleSettings.assOverrideMode) {
                AssOverrideMode.PRESERVE_ALL -> {
                    panelSubTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                    panelSubTitleView.text = I18n.t(
                        "当前为 ASS 字幕（保留全部）：字号与颜色由脚本控制，可在通用里调「ASS 放大比率」，或切换为「仅覆盖底部」。",
                        "ASS (Preserve All): script controls size/color. Use \"ASS Scale\" or switch to \"Bottom Only\"."
                    )
                }
                AssOverrideMode.OVERRIDE_BOTTOM -> {
                    panelSubTitleView.setTextColor(UiKit.ACCENT_GREEN)
                    panelSubTitleView.text = I18n.t(
                        "当前为 ASS 字幕（仅覆盖底部）：底部对白套用中/英自定义样式，顶部注释与屏幕字保留原样式。",
                        "ASS (Bottom Only): bottom dialogue uses CN/EN styles; top signs/notes keep original style."
                    )
                }
                AssOverrideMode.OVERRIDE_ALL -> {
                    panelSubTitleView.setTextColor(UiKit.ACCENT_GREEN)
                    panelSubTitleView.text = I18n.t(
                        "当前为 ASS 字幕（全部覆盖）：所有对白均按中/英自定义样式统一渲染。",
                        "ASS (Override All): all lines rendered with custom CN/EN styles."
                    )
                }
            }
        } else {
            panelSubTitleView.setTextColor(UiKit.ACCENT_GREEN)
            panelSubTitleView.text = when (activeStyleGroup) {
                StyleGroup.GENERAL -> I18n.t("支持双语过滤与位置背景调节；切至「中文/英文」可分别调字号颜色。", "Adjust bilingual filter & layout; switch to CN/EN for font styles.")
                StyleGroup.CN -> I18n.t("中文主样式（单语字幕也采用此样式），边框颜色随文字自动配深色。", "Chinese / primary style; border auto-matches a deep shade.")
                StyleGroup.EN -> I18n.t("英文副样式（仅双语字幕生效），边框颜色随文字自动配深色。", "English secondary style (bilingual tracks only); auto-matched border.")
            }
        }
    }

    private fun refreshStyleRowValues() {
        val groupLabel = when (activeStyleGroup) {
            StyleGroup.GENERAL -> I18n.t("通用", "General")
            StyleGroup.CN -> I18n.t("中文", "Chinese")
            StyleGroup.EN -> I18n.t("英文", "English")
        }

        val values: List<String> = when (activeStyleGroup) {
            StyleGroup.GENERAL -> listOf(
                groupLabel,
                subtitleSettings.bilingualMode.label,
                I18n.t("距底 ${subtitleSettings.bottomMarginPercent}%", "Bottom ${subtitleSettings.bottomMarginPercent}%"),
                subtitleSettings.bgLabel(),
                subtitleSettings.assOverrideMode.label,
                if (subtitleSettings.assOverrideMode == AssOverrideMode.OVERRIDE_ALL) {
                    I18n.t("未启用", "Off")
                } else {
                    "${subtitleSettings.assScalePercent}%"
                },
                I18n.t("按确定重置", "Press OK")
            )
            StyleGroup.CN, StyleGroup.EN -> {
                val ls = currentEditingLangStyle()
                listOf(
                    groupLabel,
                    "${ls.scalePercent}%",
                    ls.weightLabel(),
                    ls.colorLabel(),
                    ls.brightnessLabel(),
                    ls.strokeLabel(),
                    if (ls.strokeMode == 0) I18n.t("未启用", "Off") else ls.borderAlphaLabel()
                )
            }
        }

        val isLangTab = activeStyleGroup == StyleGroup.CN || activeStyleGroup == StyleGroup.EN
        val ls = currentEditingLangStyle()

        styleRowHolders.forEachIndexed { i, holder ->
            val disabled = isStyleRowDisabled(i)
            val isResetRow = activeStyleGroup == StyleGroup.GENERAL && i == 6
            holder.valueView.text = values.getOrElse(i) { "" }
            holder.row.alpha = if (disabled) 0.45f else 1.0f
            holder.labelView.setTextColor(if (disabled) UiKit.TEXT_MUTED else UiKit.TEXT_PRIMARY)
            holder.valueView.setTextColor(
                when {
                    disabled -> UiKit.TEXT_MUTED
                    isResetRow -> UiKit.ACCENT_ORANGE
                    i == 0 -> Color.parseColor("#80D8FF")
                    else -> UiKit.ACCENT_BLUE
                }
            )
            val arrowVis = if (disabled || isResetRow) View.INVISIBLE else View.VISIBLE
            holder.leftArrow.visibility = arrowVis
            holder.rightArrow.visibility = arrowVis

            if (isLangTab && (i == 3 || i == 4)) {
                holder.colorSwatch.visibility = View.VISIBLE
                holder.colorSwatch.background = UiKit.roundedBg(
                    this,
                    ls.effectiveTextColor(),
                    4,
                    if (ls.strokeMode > 0) ls.effectiveBorderColor() else UiKit.BORDER_NORMAL,
                    2
                )
            } else {
                holder.colorSwatch.visibility = View.GONE
            }
        }
    }

    private fun adjustStyleRow(rowIdx: Int, delta: Int, fromConfirm: Boolean = false) {
        if (rowIdx == 0) {
            val all = StyleGroup.values()
            activeStyleGroup = all[(activeStyleGroup.ordinal + delta + all.size) % all.size]
            panelSelectedIndex = 0
            rebuildRightPanelContent()
            renderSubtitlesNow()
            return
        }
        if (isStyleRowDisabled(rowIdx)) return

        when (activeStyleGroup) {
            StyleGroup.GENERAL -> {
                when (rowIdx) {
                    1 -> {
                        val all = BilingualDisplayMode.values()
                        val next = all[(subtitleSettings.bilingualMode.ordinal + delta + all.size) % all.size]
                        applySubtitleSettings(subtitleSettings.copy(bilingualMode = next))
                    }
                    2 -> applySubtitleSettings(
                        subtitleSettings.copy(bottomMarginPercent = (subtitleSettings.bottomMarginPercent + delta * 2).coerceIn(2, 45))
                    )
                    3 -> {
                        val len = SubtitleSettings.BG_LABELS_ZH.size
                        applySubtitleSettings(subtitleSettings.copy(bgMode = (subtitleSettings.bgMode + delta + len) % len))
                    }
                    4 -> {
                        val all = AssOverrideMode.values()
                        val next = all[(subtitleSettings.assOverrideMode.ordinal + delta + all.size) % all.size]
                        applySubtitleSettings(subtitleSettings.copy(assOverrideMode = next))
                    }
                    5 -> applySubtitleSettings(
                        subtitleSettings.copy(assScalePercent = (subtitleSettings.assScalePercent + delta * 10).coerceIn(60, 200))
                    )
                    6 -> {
                        if (fromConfirm) {
                            applySubtitleSettings(SubtitleSettings.defaults())
                            showAlertBanner(I18n.t("已恢复默认字幕样式", "Subtitle style reset to defaults"), 2_000L)
                        } else {
                            return
                        }
                    }
                }
            }
            StyleGroup.CN, StyleGroup.EN -> {
                val cur = currentEditingLangStyle()
                val updated = when (rowIdx) {
                    1 -> cur.copy(scalePercent = (cur.scalePercent + delta * 10).coerceIn(60, 200))
                    2 -> {
                        val len = SubtitleLangStyle.WEIGHT_LABELS_ZH.size
                        cur.copy(weightIndex = (cur.weightIndex + delta + len) % len)
                    }
                    3 -> {
                        val len = SubtitleLangStyle.COLOR_VALUES.size
                        cur.copy(colorIndex = (cur.colorIndex + delta + len) % len)
                    }
                    4 -> {
                        val len = SubtitleLangStyle.BRIGHTNESS_FACTORS.size
                        cur.copy(brightnessIndex = (cur.brightnessIndex + delta + len) % len)
                    }
                    5 -> {
                        val len = SubtitleLangStyle.STROKE_LABELS_ZH.size
                        cur.copy(strokeMode = (cur.strokeMode + delta + len) % len)
                    }
                    6 -> {
                        val len = SubtitleLangStyle.BORDER_ALPHA_VALUES.size
                        cur.copy(borderAlphaIndex = (cur.borderAlphaIndex + delta + len) % len)
                    }
                    else -> cur
                }
                if (activeStyleGroup == StyleGroup.CN) {
                    applySubtitleSettings(subtitleSettings.copy(cnStyle = updated))
                } else {
                    applySubtitleSettings(subtitleSettings.copy(enStyle = updated))
                }
            }
        }

        refreshStyleRowValues()
        if (activePanel == PanelMode.SUB_STYLE) {
            updateStylePanelSubtitleTip()
        }
        renderSubtitlesNow()
    }

    private fun buildAudioPanel() {
        refreshAudioTracks()
        panelTitleView.text = I18n.t("选择音轨（音频直通）", "Audio Track (Passthrough)")

        if (audioTracks.isEmpty()) {
            panelSubTitleView.visibility = View.VISIBLE
            panelSubTitleView.setTextColor(UiKit.TEXT_SECONDARY)
            panelSubTitleView.text = I18n.t("当前视频仅检测到默认音轨", "Only default audio track detected")
            panelFooterView.text = I18n.t("按返回键关闭", "Press Back to close")
            return
        }

        panelSelectedIndex = audioTracks
            .indexOfFirst { it.mediaPlayerIndex == selectedAudioMpIndex && it.mediaPlayerIndex >= 0 }
            .coerceAtLeast(0)

        audioTracks.forEachIndexed { idx, opt ->
            val isSel = opt.mediaPlayerIndex >= 0 && opt.mediaPlayerIndex == selectedAudioMpIndex
            val icon = when {
                opt.mediaPlayerIndex < 0 -> RowIcon.CROSS
                isSel -> RowIcon.CHECK
                else -> RowIcon.NONE
            }
            val row = createSimplePanelRow(
                label = opt.label,
                icon = icon,
                isActive = isSel,
                isDisabled = opt.mediaPlayerIndex < 0
            ) {
                panelSelectedIndex = idx
                commitAudioSelection(opt)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }

        val hasMissing = audioTracks.any { it.mediaPlayerIndex < 0 }
        panelFooterView.text = if (hasMissing) {
            I18n.t("上下选择 · 确定切换 | $rawTrackSummary", "Up/Down · OK | $rawTrackSummary")
        } else {
            I18n.t("上下选择 · 确定切换并保持音频直通 · 返回关闭", "Up/Down select · OK switch (passthrough) · Back close")
        }
    }

    private fun buildRatioPanel() {
        panelTitleView.text = I18n.t("画面比例", "Aspect Ratio")
        val all = AspectMode.values()
        panelSelectedIndex = aspectMode.ordinal

        all.forEachIndexed { idx, mode ->
            val isSel = mode == aspectMode
            val row = createSimplePanelRow(
                label = mode.label,
                icon = if (isSel) RowIcon.CHECK else RowIcon.NONE,
                isActive = isSel
            ) {
                panelSelectedIndex = idx
                applyRatioSelection(mode, closeAfter = true)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = I18n.t("上下实时切换对比 · 确定/返回关闭", "Up/Down live preview · OK/Back close")
    }

    private fun buildEpisodePanel() {
        panelTitleView.text = I18n.t("选集（共 ${playlist.size} 集）", "Episodes (${playlist.size})")
        panelSelectedIndex = playlistIndex

        playlist.forEachIndexed { idx, item ->
            val isCur = idx == playlistIndex
            val row = createSimplePanelRow(
                label = "${idx + 1}. ${item.name}",
                icon = if (isCur) RowIcon.PLAY else RowIcon.NONE,
                isActive = isCur,
                singleLineMiddle = true
            ) {
                panelSelectedIndex = idx
                closeRightPanel()
                if (idx != playlistIndex) switchToEpisode(idx)
            }
            panelRows.add(row)
            panelContentBox.addView(row)
        }
        panelFooterView.text = I18n.t("上下选集 · 确定播放 · 返回关闭", "Up/Down select · OK play · Back close")
    }

    private fun createSimplePanelRow(
        label: String,
        icon: RowIcon = RowIcon.NONE,
        isActive: Boolean = false,
        isDisabled: Boolean = false,
        singleLineMiddle: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val iconPx = UiKit.dp(this, 14)
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10),
                UiKit.dp(this@PlayerActivity, 12),
                UiKit.dp(this@PlayerActivity, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(this@PlayerActivity, 6) }

            val iv = ImageView(this@PlayerActivity).apply {
                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                    rightMargin = UiKit.dp(this@PlayerActivity, 8)
                }
                when (icon) {
                    RowIcon.CHECK -> {
                        setImageDrawable(iconCheck)
                        visibility = View.VISIBLE
                    }
                    RowIcon.PLAY -> {
                        setImageDrawable(iconPlay)
                        visibility = View.VISIBLE
                    }
                    RowIcon.CROSS -> {
                        setImageDrawable(iconCross)
                        visibility = View.VISIBLE
                    }
                    RowIcon.NONE -> {
                        setImageDrawable(iconCheck)
                        visibility = View.INVISIBLE
                    }
                }
            }
            addView(iv)

            addView(TextView(this@PlayerActivity).apply {
                text = label
                textSize = 14f
                if (singleLineMiddle) {
                    isSingleLine = true
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.MIDDLE
                } else {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setTextColor(
                    when {
                        isDisabled -> UiKit.TEXT_MUTED
                        isActive -> Color.parseColor("#80D8FF")
                        else -> UiKit.TEXT_PRIMARY
                    }
                )
            })
            setOnClickListener { onClick() }
        }
    }

    private fun updatePanelHighlight() {
        panelRows.forEachIndexed { idx, row ->
            val selected = idx == panelSelectedIndex
            row.background = if (selected) {
                UiKit.roundedBg(this, Color.parseColor("#26354D"), 6, UiKit.ACCENT_BLUE, 2)
            } else {
                UiKit.roundedBg(this, UiKit.BG_CARD, 6, UiKit.BORDER_NORMAL, 1)
            }
        }
        val targetRow = panelRows.getOrNull(panelSelectedIndex) ?: return
        panelScrollView.post {
            val top = targetRow.top
            val bottom = targetRow.bottom
            val scrollY = panelScrollView.scrollY
            val visH = panelScrollView.height
            if (visH <= 0) return@post
            if (top < scrollY) {
                panelScrollView.smoothScrollTo(0, top)
            } else if (bottom > scrollY + visH) {
                panelScrollView.smoothScrollTo(0, bottom - visH)
            }
        }
    }

    private fun handleSyncKeyStep(direction: Int, repeatCount: Int) {
        val now = System.currentTimeMillis()
        if (repeatCount == 0 || syncHoldStartMs == 0L) {
            syncHoldStartMs = now
            syncLastStepMs = 0L
        }
        if (repeatCount > 0 && now - syncLastStepMs < 130L) return
        syncLastStepMs = now

        val held = now - syncHoldStartMs
        val stepMs = when {
            held >= 2000L -> 1000L
            held >= 800L -> 500L
            else -> 100L
        }
        stepSyncBy(direction * stepMs)
        syncAccelTextView?.apply {
            if (stepMs > 100L) {
                text = I18n.t(
                    "加速微调中：当前步进 ${String.format(Locale.US, "%.1fs", stepMs / 1000.0)}",
                    "Fast step: ${String.format(Locale.US, "%.1fs", stepMs / 1000.0)}"
                )
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
    }

    private fun stepSyncBy(deltaMs: Long) {
        subtitleDelayMs = (subtitleDelayMs + deltaMs).coerceIn(-180_000L, 180_000L)
        syncStatusTextView?.text = formatSyncLabel(subtitleDelayMs)
        updateSyncButtonLabel()
        renderSubtitlesNow()
        updateTelemetryText()
    }

    private fun resetSyncOffset() {
        subtitleDelayMs = 0L
        syncStatusTextView?.text = formatSyncLabel(0L)
        syncAccelTextView?.apply {
            text = I18n.t("已归零（正常 0.0s）", "Reset (0.0s)")
            visibility = View.VISIBLE
        }
        updateSyncButtonLabel()
        renderSubtitlesNow()
        updateTelemetryText()
        saveCurrentProgressIfPrepared()
    }

    private fun commitAudioSelection(chosen: AudioTrackOption) {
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
            closeRightPanel()
        } catch (e: Exception) {
            Toast.makeText(
                this,
                I18n.t("切换音轨失败：${e.message}", "Failed to switch audio: ${e.message}"),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun applyRatioSelection(mode: AspectMode, closeAfter: Boolean) {
        aspectMode = mode
        ratioBtn.text = I18n.t("比例：${aspectMode.label}", "Aspect: ${aspectMode.label}")
        applyAspectRatio()
        if (closeAfter) {
            showAlertBanner(I18n.t("画面比例：${aspectMode.label}", "Aspect ratio: ${aspectMode.label}"))
            closeRightPanel()
        } else {
            val all = AspectMode.values()
            panelRows.forEachIndexed { idx, row ->
                val iv = row.getChildAt(0) as? ImageView
                val tv = row.getChildAt(1) as? TextView
                val isSel = all[idx] == aspectMode
                iv?.visibility = if (isSel) View.VISIBLE else View.INVISIBLE
                tv?.setTextColor(if (isSel) Color.parseColor("#80D8FF") else UiKit.TEXT_PRIMARY)
            }
        }
    }

    private fun applySubtitleSettings(updated: SubtitleSettings) {
        subtitleSettings = updated
        subtitleOverlay.updateSettings(updated)
        AppStore.saveSubtitleSettings(this, updated)
    }

    private fun formatSyncLabel(delayMs: Long): String {
        val absSec = kotlin.math.abs(delayMs) / 1000.0
        return when {
            delayMs > 0L -> String.format(Locale.US, I18n.t("字幕推迟 %.1fs", "Delay +%.1fs"), absSec)
            delayMs < 0L -> String.format(Locale.US, I18n.t("字幕提前 %.1fs", "Advance -%.1fs"), absSec)
            else -> I18n.t("正常 0.0s", "Sync 0.0s")
        }
    }

    private fun updateSyncButtonLabel() {
        subSyncBtn.text = if (subtitleDelayMs == 0L) {
            I18n.t("字幕同步", "Sub Sync")
        } else {
            val absSec = kotlin.math.abs(subtitleDelayMs) / 1000.0
            if (subtitleDelayMs < 0L) {
                String.format(Locale.US, I18n.t("同步:提前%.1fs", "Sync:-%.1fs"), absSec)
            } else {
                String.format(Locale.US, I18n.t("同步:推迟%.1fs", "Sync:+%.1fs"), absSec)
            }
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
        if (activePanel != PanelMode.NONE) closeRightPanel()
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
        closeRightPanel()
        headerInfo = MediaHeaderInfo()
        audioTracks.clear()
        selectedAudioMpIndex = -1
        rawTrackSummary = ""

        subtitleLoadGen.incrementAndGet()
        externalSubEntries = emptyList()
        subtitleOptions.clear()
        subtitleOptions.add(SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF))
        activeSubtitleOption = subtitleOptions.first()
        userManuallyPickedSubtitle = false
        staticSubtitleCues = emptyList()
        staticCuesIsBilingual = false
        liveSniffer = null
        subtitleDelayMs = 0L
        subtitleLoadingNote = ""
        subtitleOverlay.updateCues(emptyList(), false)

        titleText.text = fileName
        subTrackBtn.text = I18n.t("字幕选择", "Subtitles")
        updateSyncButtonLabel()
        audioBtn.text = I18n.t("音轨：探测中", "Audio: Probing")
        episodeBtn.text = I18n.t("选集 (${playlistIndex + 1}/${playlist.size})", "Episodes (${playlistIndex + 1}/${playlist.size})")

        val savedPreview = AppStore.getProgress(this, AppStore.videoKeyOf(shortcut, filePath))
        val likelyResume = savedPreview != null &&
            savedPreview.positionMs > 5_000L &&
            (savedPreview.durationMs <= 0L || savedPreview.positionMs < savedPreview.durationMs - 15_000L)

        // 自动开启起播/续播诊断录制（若用户正在手动录制则并入当前手动段）
        PlaybackDebugRecorder.startAutoSession(
            trigger = if (likelyResume) {
                I18n.t("续播进入(${MediaFormats.formatDuration(savedPreview!!.positionMs)})", "Resume(${MediaFormats.formatDuration(savedPreview!!.positionMs)})")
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
                        externalSubEntries = subs
                        rebuildSubtitleOptionsAndAutoSelect()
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
                        liveSniffer = sniffer
                        AdaptiveCacheProxy.setLiveSubtitleSniffer(sniffer, replayCached = true)
                    }
                    runOnUiThread {
                        if (isPrepared) refreshAudioTracks()
                        rebuildSubtitleOptionsAndAutoSelect()
                        if (activePanel == PanelMode.AUDIO) rebuildRightPanelContent()
                        PlaybackDebugRecorder.updateMediaInfo(buildCurrentMediaSummary())
                        updateTelemetryText()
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
                    sniffer = liveSniffer,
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
                        I18n.t("打开 ${shortcut.type.displayName} 视频失败：${e.message}", "Failed to open ${shortcut.type.displayName} video: ${e.message}"),
                        Toast.LENGTH_LONG
                    ).show()
                    finish()
                }
            }
        }.start()
    }

    // ==================== 字幕轨发现、加载与渲染 ====================

    private fun rebuildSubtitleOptionsAndAutoSelect() {
        val list = mutableListOf<SubtitleTrackOption>()
        list.add(SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF))

        val videoBase = MediaFormats.baseNameOf(fileName).lowercase(Locale.ROOT)
        val matchedExternals = externalSubEntries.filter {
            val sb = MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT)
            sb == videoBase || sb.startsWith("$videoBase.")
        }
        val otherExternals = externalSubEntries.filterNot { it in matchedExternals }

        val extPrefix = I18n.t("外挂 · ", "External · ")
        matchedExternals.forEach { e ->
            list.add(
                SubtitleTrackOption(
                    id = "ext:${e.path}",
                    label = "$extPrefix${e.name}",
                    kind = SubtitleSourceKind.EXTERNAL,
                    externalPath = e.path,
                    externalName = e.name
                )
            )
        }

        val isMp4 = MediaFormats.extOf(fileName) in setOf("mp4", "m4v", "mov")
        headerInfo.subtitleTracks.forEachIndexed { idx, t ->
            val kind = when {
                t.isGraphic -> SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
                isMp4 || !isRemoteSource -> SubtitleSourceKind.EMBEDDED_LOCAL
                else -> SubtitleSourceKind.EMBEDDED_SMB_LIVE
            }
            val prefix = when (kind) {
                SubtitleSourceKind.EMBEDDED_SMB_LIVE -> I18n.t("内嵌(流式) · ", "Embedded (Live) · ")
                SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> I18n.t("内嵌(图形暂不支持) · ", "Embedded (Graphic N/A) · ")
                else -> I18n.t("内嵌 · ", "Embedded · ")
            }
            list.add(
                SubtitleTrackOption(
                    id = "emb:${t.trackNumber}:${t.index}",
                    label = prefix + t.displayLabel(idx + 1),
                    kind = kind,
                    embeddedTrack = t
                )
            )
        }

        val folderPrefix = I18n.t("同目录 · ", "Folder · ")
        otherExternals.forEach { e ->
            list.add(
                SubtitleTrackOption(
                    id = "ext:${e.path}",
                    label = "$folderPrefix${e.name}",
                    kind = SubtitleSourceKind.EXTERNAL,
                    externalPath = e.path,
                    externalName = e.name
                )
            )
        }

        subtitleOptions.clear()
        subtitleOptions.addAll(list)

        if (!userManuallyPickedSubtitle) {
            val bestExt = list.firstOrNull { it.kind == SubtitleSourceKind.EXTERNAL && it.label.startsWith(extPrefix) }
            val bestEmb = pickPreferredEmbedded(list)
            val candidate = bestExt ?: bestEmb
            if (candidate != null && candidate.id != activeSubtitleOption.id) {
                val alreadyHasMatchedExt = activeSubtitleOption.kind == SubtitleSourceKind.EXTERNAL &&
                    activeSubtitleOption.label.startsWith(extPrefix)
                if (!alreadyHasMatchedExt) {
                    selectSubtitleOption(candidate, manual = false)
                    if (activePanel == PanelMode.SUB_TRACK) rebuildRightPanelContent()
                    return
                }
            }
        }
        updateSubtitleButtonLabel()
        if (activePanel == PanelMode.SUB_TRACK) rebuildRightPanelContent()
    }

    private fun pickPreferredEmbedded(list: List<SubtitleTrackOption>): SubtitleTrackOption? {
        val textEmbedded = list.filter {
            it.kind == SubtitleSourceKind.EMBEDDED_LOCAL || it.kind == SubtitleSourceKind.EMBEDDED_SMB_LIVE
        }
        if (textEmbedded.isEmpty()) return null
        val preferred = if (I18n.isChinese()) {
            textEmbedded.firstOrNull { opt ->
                val t = opt.embeddedTrack ?: return@firstOrNull false
                val hay = "${t.language} ${t.name}".lowercase(Locale.ROOT)
                hay.contains("chi") || hay.contains("zho") || hay.contains("zh") ||
                    hay.contains("chs") || hay.contains("cht") || hay.contains("中") || hay.contains("简") || hay.contains("繁")
            }
        } else {
            textEmbedded.firstOrNull { opt ->
                val t = opt.embeddedTrack ?: return@firstOrNull false
                val hay = "${t.language} ${t.name}".lowercase(Locale.ROOT)
                hay.contains("eng") || hay.contains("en") || hay.contains("english")
            }
        }
        return preferred ?: textEmbedded.first()
    }

    private fun selectSubtitleOption(option: SubtitleTrackOption, manual: Boolean) {
        if (manual) userManuallyPickedSubtitle = true
        if (option.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED) {
            Toast.makeText(
                this,
                I18n.t(
                    "该轨道为 PGS/VobSub 图形字幕，暂不支持文字自绘，请改选文本或外挂字幕。",
                    "Graphic subtitles (PGS/VobSub) are not supported yet. Please pick a text or external subtitle."
                ),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        activeSubtitleOption = option
        subtitleLoadingNote = ""
        val gen = subtitleLoadGen.incrementAndGet()
        updateSubtitleButtonLabel()
        if (activePanel == PanelMode.SUB_STYLE) {
            updateStylePanelSubtitleTip()
            refreshStyleRowValues()
        }

        when (option.kind) {
            SubtitleSourceKind.OFF -> {
                staticSubtitleCues = emptyList()
                staticCuesIsBilingual = false
                subtitleOverlay.updateCues(emptyList(), false)
            }
            SubtitleSourceKind.EXTERNAL -> {
                staticSubtitleCues = emptyList()
                staticCuesIsBilingual = false
                subtitleLoadingNote = I18n.t("加载外挂字幕...", "Loading subtitle...")
                val path = option.externalPath
                val name = option.externalName
                Thread {
                    try {
                        val src = MediaSourceFactory.create(shortcut)
                        val bytes = src.readSmallFile(path)
                        val text = SmartCharsetDecoder.decode(bytes)
                        val ext = MediaFormats.extOf(name)
                        val cues = if (ext == "ass" || ext == "ssa") {
                            AssParser.parseFullFile(text)
                        } else {
                            SrtParser.parse(text)
                        }
                        val bilingual = SubtitleTextHelper.isBilingualCues(cues)
                        if (subtitleLoadGen.get() == gen) {
                            staticSubtitleCues = cues
                            staticCuesIsBilingual = bilingual
                            runOnUiThread {
                                subtitleLoadingNote = ""
                                updateSubtitleButtonLabel()
                                if (manual) {
                                    showAlertBanner(I18n.t("已加载外挂字幕（${cues.size} 条）", "Loaded external subtitle (${cues.size} cues)"))
                                }
                                renderSubtitlesNow()
                            }
                        }
                    } catch (e: Throwable) {
                        if (subtitleLoadGen.get() == gen) {
                            runOnUiThread {
                                subtitleLoadingNote = I18n.t("加载失败", "Failed")
                                Toast.makeText(
                                    this,
                                    I18n.t("读取外挂字幕失败：${e.message ?: e.javaClass.simpleName}", "Failed to load subtitle: ${e.message ?: e.javaClass.simpleName}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_LOCAL -> {
                val track = option.embeddedTrack ?: return
                staticSubtitleCues = emptyList()
                staticCuesIsBilingual = false
                subtitleLoadingNote = I18n.t("高速提取内嵌字幕...", "Extracting embedded subtitle...")
                val curPath = filePath
                val curName = fileName
                val curHeader = headerInfo
                Thread {
                    try {
                        val isMp4 = MediaFormats.extOf(curName) in setOf("mp4", "m4v", "mov")
                        val cues = if (isMp4) {
                            val src = MediaSourceFactory.create(shortcut)
                            LocalSubtitleExtractor.extractMp4Track(src, curPath, track.trackNumber)
                        } else {
                            LocalSubtitleExtractor.extractLocalMkvTrack(
                                context = applicationContext,
                                filePath = curPath,
                                headerInfo = curHeader,
                                targetTrack = track,
                                isCancelled = { subtitleLoadGen.get() != gen || isFinishing }
                            )
                        }
                        val bilingual = SubtitleTextHelper.isBilingualCues(cues)
                        if (subtitleLoadGen.get() == gen) {
                            staticSubtitleCues = cues
                            staticCuesIsBilingual = bilingual
                            runOnUiThread {
                                subtitleLoadingNote = ""
                                updateSubtitleButtonLabel()
                                if (cues.isNotEmpty()) {
                                    showAlertBanner(I18n.t("内嵌字幕提取完成（${cues.size} 条）", "Extracted embedded subtitle (${cues.size} cues)"))
                                }
                                renderSubtitlesNow()
                            }
                        }
                    } catch (e: Throwable) {
                        if (subtitleLoadGen.get() == gen) {
                            runOnUiThread {
                                subtitleLoadingNote = I18n.t("提取失败", "Failed")
                                Toast.makeText(
                                    this,
                                    I18n.t("提取内嵌字幕失败：${e.message ?: e.javaClass.simpleName}", "Failed to extract subtitle: ${e.message ?: e.javaClass.simpleName}"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                staticSubtitleCues = emptyList()
                staticCuesIsBilingual = false
                if (manual) {
                    showAlertBanner(I18n.t("已切换流式内嵌字幕（随缓冲实时提取）", "Live embedded subtitle enabled"))
                }
                renderSubtitlesNow()
            }
            SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> Unit
        }
    }

    private fun updateSubtitleButtonLabel() {
        val textAvailCount = subtitleOptions.count {
            it.kind != SubtitleSourceKind.OFF && it.kind != SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        val graphicCount = subtitleOptions.count {
            it.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        subTrackBtn.text = when {
            activeSubtitleOption.kind == SubtitleSourceKind.OFF -> when {
                textAvailCount > 0 -> I18n.t("字幕选择(关/$textAvailCount)", "Sub(Off/$textAvailCount)")
                graphicCount > 0 -> I18n.t("字幕(仅图形$graphicCount)", "Sub(Graphic $graphicCount)")
                else -> I18n.t("字幕选择(无)", "Sub(None)")
            }
            subtitleLoadingNote.isNotBlank() -> I18n.t("字幕(提取中)", "Sub(Loading)")
            else -> I18n.t("字幕选择($textAvailCount)", "Sub($textAvailCount)")
        }
    }

    private fun renderSubtitlesNow() {
        val allowPreview = activePanel == PanelMode.SUB_STYLE

        if (activeSubtitleOption.kind == SubtitleSourceKind.OFF) {
            if (allowPreview) {
                subtitleOverlay.updateCues(buildPreviewCues(), isBilingualTrack = true)
            } else {
                subtitleOverlay.updateCues(emptyList(), isBilingualTrack = false)
            }
            return
        }

        val mp = mediaPlayer
        val posMs = if (isPrepared && mp != null) {
            try { mp.currentPosition.toLong() } catch (_: Exception) { 0L }
        } else 0L

        val queryMs = posMs - subtitleDelayMs

        var isBilingual = false
        val active: List<SubtitleCue> = when (activeSubtitleOption.kind) {
            SubtitleSourceKind.EXTERNAL, SubtitleSourceKind.EMBEDDED_LOCAL -> {
                isBilingual = staticCuesIsBilingual
                queryStaticCues(staticSubtitleCues, queryMs)
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val tn = activeSubtitleOption.embeddedTrack?.trackNumber ?: -1
                if (tn > 0) {
                    isBilingual = liveSniffer?.isBilingualTrack(tn) ?: false
                    liveSniffer?.queryActiveCues(tn, queryMs).orEmpty()
                } else emptyList()
            }
            else -> emptyList()
        }

        if (active.isEmpty() && allowPreview) {
            subtitleOverlay.updateCues(buildPreviewCues(), isBilingualTrack = true)
        } else {
            subtitleOverlay.updateCues(active, isBilingualTrack = isBilingual)
        }
    }

    private fun queryStaticCues(cues: List<SubtitleCue>, timeMs: Long): List<SubtitleCue> {
        if (cues.isEmpty()) return emptyList()
        var lo = 0
        var hi = cues.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (cues[mid].startMs <= timeMs) lo = mid + 1 else hi = mid
        }
        val result = mutableListOf<SubtitleCue>()
        var i = lo - 1
        while (i >= 0) {
            val c = cues[i]
            if (timeMs - c.startMs > 30_000L && c.endMs < timeMs) break
            if (timeMs in c.startMs..c.endMs) {
                result.add(c)
            }
            i--
        }
        return if (result.size <= 1) result else result.reversed()
    }

    // ==================== 播放内核初始化 ====================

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
                PlaybackDebugRecorder.log("SEEK_COMPLETE", "pos=${if (cur >= 0) MediaFormats.formatDuration(cur.toLong()) else "--"}")
            }

            mp.setOnInfoListener { player, what, extra ->
                when (what) {
                    MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START -> {
                        PlaybackDebugRecorder.log("INFO_RENDER_START", "extra=$extra")
                        if (resumeState == ResumeState.NONE || resumeState == ResumeState.DONE) {
                            disableSystemSubtitlesOnce(player)
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_START -> {
                        PlaybackDebugRecorder.log("INFO_BUF_START", "extra=$extra")
                        PlaybackDebugRecorder.resetSmoothTimer()
                        if (isRemoteSource) {
                            AdaptiveCacheProxy.reportPlayerBufferingStall()
                        }
                        if (topBarSource == TopBarSource.SEEK && !isSeekPreviewing && resumeState != ResumeState.WAIT_PLAY_3S) {
                            awaitingSeekResume = true
                            seekCommitTimeMs = System.currentTimeMillis()
                            seekResumeLastPos = -1
                            handler.removeCallbacks(hideTopBarRunnable)
                        }
                    }
                    MediaPlayer.MEDIA_INFO_BUFFERING_END -> {
                        PlaybackDebugRecorder.log("INFO_BUF_END", "extra=$extra")
                    }
                    else -> {
                        PlaybackDebugRecorder.log("INFO", "what=$what extra=$extra")
                    }
                }
                false
            }

            mp.setOnPreparedListener { player ->
                isPrepared = true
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
                        subtitleDelayMs = saved.subtitleDelayMs
                        updateSyncButtonLabel()
                        pendingResumeDelayNote = I18n.t("已沿用${formatSyncLabel(subtitleDelayMs)}", "Restored ${formatSyncLabel(subtitleDelayMs)}")
                    }
                    if (saved.positionMs > 5_000L && dur > 20_000 && saved.positionMs < dur - 15_000L) {
                        resumeTarget = saved.positionMs.toInt()
                    }
                }

                // 先干净启动播放，不与 deselectTrack / seekTo 并发撞车
                player.start()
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
        val actions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                val subIdx = player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_SUBTITLE)
                if (subIdx >= 0) {
                    player.deselectTrack(subIdx)
                    actions.add("s$subIdx")
                }
            } catch (_: Throwable) {
                actions.add("sErr")
            }
            try {
                val txtIdx = player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_TIMEDTEXT)
                if (txtIdx >= 0) {
                    player.deselectTrack(txtIdx)
                    actions.add("t$txtIdx")
                }
            } catch (_: Throwable) {
                actions.add("tErr")
            }
        } else {
            try {
                val tracks = player.trackInfo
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
            } catch (_: Throwable) {
                actions.add("err")
            }
        }
        return if (actions.isEmpty()) "none" else actions.joinToString(",")
    }

    // ==================== 音轨识别（兼容 Android 4.4.2） ====================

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
            audioTracks.add(AudioTrackOption(mpIdx, finalLabel, shortFmt, isFallback))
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

    // ==================== 画面比例与连播 ====================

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
        if (activePanel != PanelMode.NONE) {
            if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
                closeRightPanel()
                return true
            }
            return when (activePanel) {
                PanelMode.SUB_SYNC -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            handleSyncKeyStep(-1, event?.repeatCount ?: 0); true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            handleSyncKeyStep(+1, event?.repeatCount ?: 0); true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            resetSyncOffset(); true
                        }
                        else -> true
                    }
                }
                PanelMode.SUB_STYLE -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex - 1 + panelRows.size) % panelRows.size
                                updatePanelHighlight()
                                renderSubtitlesNow()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex + 1) % panelRows.size
                                updatePanelHighlight()
                                renderSubtitlesNow()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            adjustStyleRow(panelSelectedIndex, -1, fromConfirm = false); true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            adjustStyleRow(panelSelectedIndex, +1, fromConfirm = false); true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            adjustStyleRow(panelSelectedIndex, +1, fromConfirm = true); true
                        }
                        else -> true
                    }
                }
                PanelMode.SUB_TRACK, PanelMode.AUDIO, PanelMode.RATIO, PanelMode.DEBUG, PanelMode.EPISODE -> {
                    when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex - 1 + panelRows.size) % panelRows.size
                                updatePanelHighlight()
                                if (activePanel == PanelMode.RATIO) {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = false)
                                }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (panelRows.isNotEmpty()) {
                                panelSelectedIndex = (panelSelectedIndex + 1) % panelRows.size
                                updatePanelHighlight()
                                if (activePanel == PanelMode.RATIO) {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = false)
                                }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                            when (activePanel) {
                                PanelMode.SUB_TRACK -> {
                                    subtitleOptions.getOrNull(panelSelectedIndex)?.let {
                                        selectSubtitleOption(it, manual = true)
                                        closeRightPanel()
                                    }
                                }
                                PanelMode.AUDIO -> {
                                    audioTracks.getOrNull(panelSelectedIndex)?.let { commitAudioSelection(it) }
                                }
                                PanelMode.RATIO -> {
                                    applyRatioSelection(AspectMode.values()[panelSelectedIndex], closeAfter = true)
                                }
                                PanelMode.DEBUG -> {
                                    when (panelSelectedIndex) {
                                        0 -> toggleManualDebugRecording()
                                        1 -> {
                                            PlaybackDebugRecorder.clearAll()
                                            showAlertBanner(I18n.t("已清空全部诊断记录", "All debug logs cleared"), 2_000L)
                                            rebuildRightPanelContent()
                                        }
                                    }
                                }
                                PanelMode.EPISODE -> {
                                    val targetIdx = panelSelectedIndex
                                    closeRightPanel()
                                    if (targetIdx != playlistIndex) switchToEpisode(targetIdx)
                                }
                                else -> Unit
                            }
                            true
                        }
                        else -> true
                    }
                }
                PanelMode.NONE -> false
            }
        }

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
        if (activePanel == PanelMode.SUB_SYNC &&
            (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            syncHoldStartMs = 0L
            syncAccelTextView?.visibility = View.GONE
            return true
        }
        if (activePanel == PanelMode.NONE && !capsuleMode && isSeekPreviewing && (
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

        // 用户手动快进/快退时，立即取消尚未触发的自动续播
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

        // 快进/快退只显示顶部状态条与中间提示，不呼出底部控制栏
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
            val playing = isPrepared && mp != null && try { mp.isPlaying } catch (_: Exception) { false }
            handler.removeCallbacks(hideTopBarRunnable)
            if (playing) {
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

        val subSyncTag = if (activeSubtitleOption.kind != SubtitleSourceKind.OFF && subtitleDelayMs != 0L) {
            " | ${formatSyncLabel(subtitleDelayMs)}"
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
        // 自动续播尚未落地前，禁止用片头 00:01~00:03 覆盖原本保存的进度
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
        if (durationMs <= 0L && subtitleDelayMs == 0L) return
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
                subtitleDelayMs = subtitleDelayMs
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
        subtitleLoadGen.incrementAndGet()
        isPrepared = false
        isSeekPreviewing = false
        autoNextActive = false
        topBarSource = TopBarSource.NONE
        awaitingSeekResume = false
        seekResumeLastPos = -1
        lastBackPressMs = 0L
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
        liveSniffer = null
        handler.removeCallbacksAndMessages(null)
        mediaPlayer?.apply {
            try { stop() } catch (_: Exception) {}
            release()
        }
        mediaPlayer = null
        AdaptiveCacheProxy.stopCurrentSession()
    }

    override fun onPause() {
        super.onPause()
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
