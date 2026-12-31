package com.mytv.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale

class PlayerPanelController(
    private val context: Context,
    rootLayout: FrameLayout,
    private val host: Host
) {
    enum class Mode {
        NONE,
        SUB_TRACK,
        SUB_SYNC,
        SUB_STYLE_ASS,
        SUB_STYLE_SRT,
        AUDIO,
        RATIO,
        DEBUG,
        EPISODE
    }

    private enum class SrtTab {
        PRIMARY,
        SECONDARY
    }

    private enum class RowIcon {
        NONE,
        CHECK,
        PLAY,
        CROSS
    }

    data class AudioItem(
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

    private class MaxHeightScrollView(
        context: Context,
        private val maxHeightPx: Int
    ) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val capped = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, capped)
        }
    }

    interface Host {
        fun subtitles(): PlayerSubtitleController
        fun audioItems(): List<AudioItem>
        fun selectedAudioMpIndex(): Int
        fun rawTrackSummary(): String
        fun currentAspectMode(): AspectMode
        fun playlist(): List<PlaylistItem>
        fun currentPlaylistIndex(): Int
        fun mediaSummary(): String
        fun isPlayingNow(): Boolean

        fun onBeforePanelOpen()
        fun onRefreshAudioTracks()
        fun onAudioSelected(item: AudioItem)
        fun onAspectRatioSelected(mode: AspectMode, closeAfter: Boolean)
        fun onEpisodeSelected(index: Int)
        fun onSyncTogglePlayPause(): Boolean
        fun onSyncQuickJump(deltaMs: Long)
        fun onSaveProgress()
        fun onRenderSubtitles()
        fun showAlert(message: String, durationMs: Long = 2_000L)
    }

    private companion object {
        val SECONDARY_SCALES = listOf(
            SubtitleLangStyle.FOLLOW_PRIMARY,
            60, 70, 80, 90, 100, 110, 120, 130, 140, 150, 160, 170, 180, 190, 200
        )
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val iconArrowLeftBlue: Drawable = UiKit.createArrowLeftIcon(context, 12, UiKit.ACCENT_BLUE)
    private val iconArrowRightBlue: Drawable = UiKit.createArrowRightIcon(context, 12, UiKit.ACCENT_BLUE)
    private val iconArrowLeftWhite: Drawable = UiKit.createArrowLeftIcon(context, 12, UiKit.TEXT_PRIMARY)
    private val iconArrowRightWhite: Drawable = UiKit.createArrowRightIcon(context, 12, UiKit.TEXT_PRIMARY)
    private val iconCheck: Drawable = UiKit.createCheckIcon(context, 14)
    private val iconPlay: Drawable = UiKit.createPlayIcon(context, 13)
    private val iconCross: Drawable = UiKit.createCrossIcon(context, 13)

    private lateinit var card: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var srtTabBar: LinearLayout
    private lateinit var srtPrimaryTab: LinearLayout
    private lateinit var srtSecondaryTab: LinearLayout
    private lateinit var srtPrimaryTabText: TextView
    private lateinit var srtSecondaryTabText: TextView
    private lateinit var subTitleView: TextView
    private lateinit var scrollView: MaxHeightScrollView
    private lateinit var contentBox: LinearLayout
    private lateinit var footerView: TextView

    var activeMode: Mode = Mode.NONE
        private set
    private var activeSrtTab: SrtTab = SrtTab.PRIMARY
    // selectedIndex == -1 表示焦点位于 SRT 面板顶部的「主字幕/次字幕」标签栏
    private var selectedIndex: Int = 0
    private val rows = mutableListOf<LinearLayout>()
    private val styleRowHolders = mutableListOf<StyleRowHolder>()

    // 五轴字幕同步视图与限频状态
    private var syncStatusTextView: TextView? = null
    private var syncUpBtn: LinearLayout? = null
    private var syncDownBtn: LinearLayout? = null
    private var syncLeftBtn: LinearLayout? = null
    private var syncRightBtn: LinearLayout? = null
    private var syncCenterBtn: LinearLayout? = null
    private var syncCenterTextView: TextView? = null
    private val syncFlashTimers = mutableMapOf<View, Runnable>()
    private var syncLastStepMs: Long = 0L
    private var syncLastJumpKeyMs: Long = 0L

    private var debugAccessUrl: String? = null

    val isOpen: Boolean get() = activeMode != Mode.NONE
    val isSyncOpen: Boolean get() = activeMode == Mode.SUB_SYNC
    val isStyleOpen: Boolean get() = activeMode == Mode.SUB_STYLE_ASS || activeMode == Mode.SUB_STYLE_SRT
    val isDebugOpen: Boolean get() = activeMode == Mode.DEBUG
    val isTrackOpen: Boolean get() = activeMode == Mode.SUB_TRACK
    val isAudioOpen: Boolean get() = activeMode == Mode.AUDIO

    init {
        setupCard(rootLayout)
    }

    private fun setupCard(rootLayout: FrameLayout) {
        val screenH = context.resources.displayMetrics.heightPixels
        val maxListHeight = (screenH * 0.62f).toInt().coerceAtLeast(UiKit.dp(context, 230))

        card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = UiKit.roundedBg(context, Color.parseColor("#E8141821"), 12, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(context, 16),
                UiKit.dp(context, 14),
                UiKit.dp(context, 16),
                UiKit.dp(context, 12)
            )
            layoutParams = FrameLayout.LayoutParams(
                UiKit.dp(context, 340),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = UiKit.dp(context, 46)
                rightMargin = UiKit.dp(context, 24)
            }
            visibility = View.GONE
        }

        titleView = TextView(context).apply {
            textSize = 18f
            setTextColor(UiKit.TEXT_PRIMARY)
            setPadding(0, 0, 0, UiKit.dp(context, 6))
        }
        card.addView(titleView)

        // SRT 面板顶部「主字幕(中文) / 次字幕(英文)」分段标签栏
        srtTabBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(UiKit.dp(context, 4), UiKit.dp(context, 4), UiKit.dp(context, 4), UiKit.dp(context, 4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 8) }
            visibility = View.GONE
        }

        fun createSrtTabView(tab: SrtTab, label: String, leftMarginDp: Int): Pair<LinearLayout, TextView> {
            val tv = TextView(context).apply {
                text = label
                textSize = 13f
                isSingleLine = true
                gravity = Gravity.CENTER
            }
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(UiKit.dp(context, 8), UiKit.dp(context, 7), UiKit.dp(context, 8), UiKit.dp(context, 7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (leftMarginDp > 0) leftMargin = UiKit.dp(context, leftMarginDp)
                }
                addView(tv)
                setOnClickListener {
                    if (activeSrtTab != tab) {
                        activeSrtTab = tab
                        selectedIndex = -1
                        rebuild()
                        host.onRenderSubtitles()
                    } else {
                        selectedIndex = -1
                        updateHighlight()
                    }
                }
            }
            return box to tv
        }

        val (pBox, pTv) = createSrtTabView(SrtTab.PRIMARY, I18n.t("主字幕(中文)", "Primary (CN)"), 0)
        val (sBox, sTv) = createSrtTabView(SrtTab.SECONDARY, I18n.t("次字幕(英文)", "Secondary (EN)"), 6)
        srtPrimaryTab = pBox
        srtPrimaryTabText = pTv
        srtSecondaryTab = sBox
        srtSecondaryTabText = sTv
        srtTabBar.addView(srtPrimaryTab)
        srtTabBar.addView(srtSecondaryTab)
        card.addView(srtTabBar)

        subTitleView = TextView(context).apply {
            textSize = 12f
            setTextColor(UiKit.ACCENT_GREEN)
            setPadding(0, 0, 0, UiKit.dp(context, 8))
            setLineSpacing(UiKit.dp(context, 2).toFloat(), 1f)
            maxLines = 4
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        card.addView(subTitleView)

        scrollView = MaxHeightScrollView(context, maxListHeight).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        contentBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        scrollView.addView(contentBox)
        card.addView(scrollView)

        footerView = TextView(context).apply {
            textSize = 11f
            setTextColor(UiKit.TEXT_SECONDARY)
            setPadding(0, UiKit.dp(context, 8), 0, 0)
        }
        card.addView(footerView)
        rootLayout.addView(card)
    }

    fun activeStylePreviewMode(): PlayerSubtitleController.StylePreviewMode {
        return when (activeMode) {
            Mode.SUB_STYLE_ASS -> PlayerSubtitleController.StylePreviewMode.ASS
            Mode.SUB_STYLE_SRT -> PlayerSubtitleController.StylePreviewMode.SRT
            else -> PlayerSubtitleController.StylePreviewMode.NONE
        }
    }

    fun open(mode: Mode) {
        host.onBeforePanelOpen()
        if (activeMode == Mode.DEBUG && mode != Mode.DEBUG) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }

        activeMode = mode
        when (mode) {
            Mode.SUB_STYLE_ASS, Mode.DEBUG -> selectedIndex = 0
            Mode.SUB_STYLE_SRT -> selectedIndex = -1
            else -> Unit
        }
        if (mode == Mode.DEBUG) {
            debugAccessUrl = PlaybackDebugRecorder.startWebServer()
        }
        syncLastStepMs = 0L
        syncLastJumpKeyMs = 0L

        val screenW = context.resources.displayMetrics.widthPixels
        val targetWidth = when (mode) {
            Mode.SUB_SYNC ->
                (screenW * 0.23f).toInt().coerceIn(UiKit.dp(context, 212), UiKit.dp(context, 248))
            Mode.RATIO ->
                (screenW * 0.25f).toInt().coerceIn(UiKit.dp(context, 250), UiKit.dp(context, 350))
            Mode.DEBUG ->
                (screenW * 0.34f).toInt().coerceIn(UiKit.dp(context, 320), UiKit.dp(context, 420))
            Mode.SUB_STYLE_ASS, Mode.SUB_STYLE_SRT ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(context, 350), UiKit.dp(context, 480))
            else ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(context, 340), UiKit.dp(context, 500))
        }
        val lp = card.layoutParams as FrameLayout.LayoutParams
        lp.width = targetWidth
        card.layoutParams = lp

        if (mode == Mode.SUB_SYNC) {
            card.setPadding(
                UiKit.dp(context, 12),
                UiKit.dp(context, 10),
                UiKit.dp(context, 12),
                UiKit.dp(context, 10)
            )
        } else {
            card.setPadding(
                UiKit.dp(context, 16),
                UiKit.dp(context, 14),
                UiKit.dp(context, 16),
                UiKit.dp(context, 12)
            )
        }

        rebuild()
        card.visibility = View.VISIBLE
        host.onRenderSubtitles()
    }

    fun close() {
        if (activeMode == Mode.NONE) return
        val wasSync = activeMode == Mode.SUB_SYNC
        val wasDebug = activeMode == Mode.DEBUG
        clearSyncFlashTimers()
        activeMode = Mode.NONE
        syncLastStepMs = 0L
        syncLastJumpKeyMs = 0L
        card.visibility = View.GONE
        if (wasDebug) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }
        if (wasSync) {
            host.onSaveProgress()
        }
        host.onRenderSubtitles()
    }

    fun rebuild() {
        clearSyncFlashTimers()
        contentBox.removeAllViews()
        rows.clear()
        styleRowHolders.clear()
        syncStatusTextView = null
        syncUpBtn = null
        syncDownBtn = null
        syncLeftBtn = null
        syncRightBtn = null
        syncCenterBtn = null
        syncCenterTextView = null
        srtTabBar.visibility = View.GONE
        subTitleView.visibility = View.GONE
        footerView.visibility = View.VISIBLE

        when (activeMode) {
            Mode.SUB_TRACK -> buildSubtitleTrackPanel()
            Mode.SUB_SYNC -> buildSubtitleSyncPanel()
            Mode.SUB_STYLE_ASS -> buildAssStylePanel()
            Mode.SUB_STYLE_SRT -> buildSrtStylePanel()
            Mode.AUDIO -> buildAudioPanel()
            Mode.RATIO -> buildRatioPanel()
            Mode.DEBUG -> buildDebugPanel()
            Mode.EPISODE -> buildEpisodePanel()
            Mode.NONE -> Unit
        }
        if (activeMode == Mode.SUB_STYLE_SRT) {
            selectedIndex = selectedIndex.coerceIn(-1, rows.lastIndex)
            updateHighlight()
        } else if (rows.isNotEmpty()) {
            selectedIndex = selectedIndex.coerceIn(0, rows.lastIndex)
            updateHighlight()
        }
    }

    fun refreshStyleContext() {
        when (activeMode) {
            Mode.SUB_STYLE_ASS -> {
                updateAssStyleTip()
                refreshAssStyleValues()
            }
            Mode.SUB_STYLE_SRT -> {
                updateSrtStyleTip()
                refreshSrtStyleValues()
            }
            else -> Unit
        }
    }

    fun updateSyncPlayState(isPlaying: Boolean) {
        if (activeMode != Mode.SUB_SYNC) return
        syncCenterTextView?.text = if (isPlaying) {
            I18n.t("暂停", "Pause")
        } else {
            I18n.t("播放", "Play")
        }
    }

    fun updateDebugStatusText() {
        if (activeMode != Mode.DEBUG) return
        val snap = PlaybackDebugRecorder.statusSnapshot()
        subTitleView.visibility = View.VISIBLE
        if (snap.isRecording) {
            subTitleView.setTextColor(if (snap.isManual) UiKit.ACCENT_ORANGE else UiKit.ACCENT_GREEN)
            subTitleView.text = I18n.t(
                "● 录制中：${snap.activeTrigger} (${snap.activeElapsedSec}s · ${snap.activeLines}条) | 共 ${snap.totalSessions} 段",
                "● Recording: ${snap.activeTrigger} (${snap.activeElapsedSec}s · ${snap.activeLines} lines) | ${snap.totalSessions} saved"
            )
        } else {
            subTitleView.setTextColor(UiKit.TEXT_SECONDARY)
            subTitleView.text = I18n.t(
                "待机中 · 已保存 ${snap.totalSessions} 段诊断记录（含自动与手动）",
                "Idle · ${snap.totalSessions} diagnostic session(s) saved"
            )
        }
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (activeMode == Mode.NONE) return false
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_MENU) {
            close()
            return true
        }
        return when (activeMode) {
            Mode.SUB_SYNC -> {
                val rep = event?.repeatCount ?: 0
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> handleSyncKeyStep(+1, rep)
                    KeyEvent.KEYCODE_DPAD_DOWN -> handleSyncKeyStep(-1, rep)
                    KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND ->
                        handleSyncJumpKey(-10_000L, rep)
                    KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ->
                        handleSyncJumpKey(+10_000L, rep)
                    KeyEvent.KEYCODE_DPAD_CENTER,
                    KeyEvent.KEYCODE_ENTER,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                    KeyEvent.KEYCODE_SPACE -> {
                        if (rep == 0) triggerSyncTogglePlayPause()
                    }
                }
                true
            }
            Mode.SUB_STYLE_ASS -> {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (rows.isNotEmpty()) {
                            selectedIndex = (selectedIndex - 1 + rows.size) % rows.size
                            updateHighlight()
                            host.onRenderSubtitles()
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (rows.isNotEmpty()) {
                            selectedIndex = (selectedIndex + 1) % rows.size
                            updateHighlight()
                            host.onRenderSubtitles()
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> adjustAssStyleRow(selectedIndex, -1, fromConfirm = false)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> adjustAssStyleRow(selectedIndex, +1, fromConfirm = false)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                        adjustAssStyleRow(selectedIndex, +1, fromConfirm = true)
                }
                true
            }
            Mode.SUB_STYLE_SRT -> {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        selectedIndex = if (selectedIndex <= -1) rows.lastIndex else selectedIndex - 1
                        updateHighlight()
                        host.onRenderSubtitles()
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        selectedIndex = if (selectedIndex >= rows.lastIndex) -1 else selectedIndex + 1
                        updateHighlight()
                        host.onRenderSubtitles()
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        if (selectedIndex == -1) {
                            toggleSrtTab()
                        } else {
                            adjustSrtStyleRow(selectedIndex, -1, fromConfirm = false)
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (selectedIndex == -1) {
                            toggleSrtTab()
                        } else {
                            adjustSrtStyleRow(selectedIndex, +1, fromConfirm = false)
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (selectedIndex == -1) {
                            toggleSrtTab()
                        } else {
                            adjustSrtStyleRow(selectedIndex, +1, fromConfirm = true)
                        }
                    }
                }
                true
            }
            Mode.SUB_TRACK, Mode.AUDIO, Mode.RATIO, Mode.DEBUG, Mode.EPISODE -> {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (rows.isNotEmpty()) {
                            selectedIndex = (selectedIndex - 1 + rows.size) % rows.size
                            updateHighlight()
                            if (activeMode == Mode.RATIO) {
                                val mode = AspectMode.values()[selectedIndex]
                                host.onAspectRatioSelected(mode, closeAfter = false)
                                refreshRatioCheckmarks(mode)
                            }
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (rows.isNotEmpty()) {
                            selectedIndex = (selectedIndex + 1) % rows.size
                            updateHighlight()
                            if (activeMode == Mode.RATIO) {
                                val mode = AspectMode.values()[selectedIndex]
                                host.onAspectRatioSelected(mode, closeAfter = false)
                                refreshRatioCheckmarks(mode)
                            }
                        }
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        when (activeMode) {
                            Mode.SUB_TRACK -> {
                                host.subtitles().options.getOrNull(selectedIndex)?.let {
                                    host.subtitles().selectOption(it, manual = true)
                                    close()
                                }
                            }
                            Mode.AUDIO -> {
                                host.audioItems().getOrNull(selectedIndex)?.let { host.onAudioSelected(it) }
                            }
                            Mode.RATIO -> {
                                val mode = AspectMode.values()[selectedIndex]
                                host.onAspectRatioSelected(mode, closeAfter = true)
                                close()
                            }
                            Mode.DEBUG -> {
                                when (selectedIndex) {
                                    0 -> toggleManualDebugRecording()
                                    1 -> {
                                        PlaybackDebugRecorder.clearAll()
                                        host.showAlert(I18n.t("已清空全部诊断记录", "All debug logs cleared"), 2_000L)
                                        rebuild()
                                    }
                                }
                            }
                            Mode.EPISODE -> {
                                val targetIdx = selectedIndex
                                val curIdx = host.currentPlaylistIndex()
                                close()
                                if (targetIdx != curIdx) host.onEpisodeSelected(targetIdx)
                            }
                            else -> Unit
                        }
                    }
                }
                true
            }
            Mode.NONE -> false
        }
    }

    fun handleKeyUp(keyCode: Int): Boolean {
        if (activeMode == Mode.SUB_SYNC) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    syncLastStepMs = 0L
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_MEDIA_REWIND,
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    syncLastJumpKeyMs = 0L
                    return true
                }
            }
        }
        return false
    }

    private fun buildDebugPanel() {
        titleView.text = I18n.t("调试与诊断日志", "Debug & Diagnostics")
        updateDebugStatusText()

        val isManual = PlaybackDebugRecorder.isManualRecording()
        val toggleLabel = if (isManual) {
            I18n.t("结束手动录制", "Stop Manual Recording")
        } else {
            I18n.t("开始手动录制", "Start Manual Recording")
        }
        val toggleRow = createSimpleRow(
            label = toggleLabel,
            icon = if (isManual) RowIcon.CROSS else RowIcon.PLAY,
            isActive = isManual
        ) {
            selectedIndex = 0
            toggleManualDebugRecording()
        }
        rows.add(toggleRow)
        contentBox.addView(toggleRow)

        val clearRow = createSimpleRow(
            label = I18n.t("清空历史记录", "Clear Saved Logs"),
            icon = RowIcon.NONE,
            isActive = false
        ) {
            selectedIndex = 1
            PlaybackDebugRecorder.clearAll()
            host.showAlert(I18n.t("已清空全部诊断记录", "All debug logs cleared"), 2_000L)
            rebuild()
        }
        rows.add(clearRow)
        contentBox.addView(clearRow)

        val qrBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(context, UiKit.BG_CARD, 8, UiKit.BORDER_NORMAL, 1)
            setPadding(
                UiKit.dp(context, 12),
                UiKit.dp(context, 10),
                UiKit.dp(context, 12),
                UiKit.dp(context, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(context, 4) }
        }

        val url = debugAccessUrl
        if (url != null) {
            val qrPx = UiKit.dp(context, 152)
            qrBox.addView(ImageView(context).apply {
                setImageBitmap(WebConfigServer.generateQrBitmap(url, qrPx))
                scaleType = ImageView.ScaleType.FIT_XY
                layoutParams = LinearLayout.LayoutParams(qrPx, qrPx)
            })
            qrBox.addView(TextView(context).apply {
                text = url
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#80D8FF"))
                setPadding(0, UiKit.dp(context, 8), 0, UiKit.dp(context, 2))
            })
            qrBox.addView(TextView(context).apply {
                text = I18n.t(
                    "手机连同一 Wi-Fi 扫码查看或一键复制日志",
                    "Scan with phone on same Wi-Fi to view & copy logs"
                )
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(UiKit.TEXT_SECONDARY)
            })
        } else {
            qrBox.addView(TextView(context).apply {
                text = I18n.t(
                    "启动局域网日志服务失败，请检查网络连接",
                    "Failed to start LAN log server. Check network."
                )
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(UiKit.ACCENT_WARN)
            })
        }
        contentBox.addView(qrBox)

        footerView.text = I18n.t(
            "起播/快进自动录至正常播放满5秒 · 返回关闭",
            "Auto-records startup/seek until 5s smooth play · Back close"
        )
    }

    private fun toggleManualDebugRecording() {
        if (PlaybackDebugRecorder.isManualRecording()) {
            PlaybackDebugRecorder.stopManualSession()
            host.showAlert(
                I18n.t("已结束手动录制，可立即扫码获取日志", "Manual recording stopped. Scan QR to view."),
                2_000L
            )
        } else {
            PlaybackDebugRecorder.startManualSession(host.mediaSummary())
            host.showAlert(
                I18n.t("已开始手动录制，复现问题后回来点结束即可", "Manual recording started."),
                2_000L
            )
        }
        rebuild()
    }

    private fun buildSubtitleTrackPanel() {
        val subs = host.subtitles()
        titleView.text = I18n.t("字幕选择", "Subtitles")
        subTitleView.visibility = View.GONE
        selectedIndex = subs.options.indexOfFirst { it.id == subs.activeOption.id }.coerceAtLeast(0)

        subs.options.forEachIndexed { idx, opt ->
            val isActive = opt.id == subs.activeOption.id
            val row = createSimpleRow(
                label = opt.label,
                icon = if (isActive) RowIcon.CHECK else RowIcon.NONE,
                isActive = isActive,
                singleLineMiddle = true
            ) {
                selectedIndex = idx
                subs.selectOption(opt, manual = true)
                close()
            }
            rows.add(row)
            contentBox.addView(row)
        }
        footerView.text = I18n.t("上下选择 · 确定生效 · 返回关闭", "Up/Down select · OK apply · Back close")
    }

    // ==================== 五轴瘦身字幕同步面板 ====================

    private fun normalSyncPillBg(isCenter: Boolean): Drawable {
        return if (isCenter) {
            UiKit.roundedBg(context, Color.parseColor("#26354D"), 6, Color.parseColor("#3B5578"), 1)
        } else {
            UiKit.roundedBg(context, Color.parseColor("#222B3B"), 6, UiKit.BORDER_NORMAL, 1)
        }
    }

    private fun flashSyncButton(view: View?, isCenter: Boolean = false) {
        if (view == null) return
        syncFlashTimers.remove(view)?.let { uiHandler.removeCallbacks(it) }
        view.background = UiKit.roundedBg(context, Color.parseColor("#1D4E89"), 6, UiKit.ACCENT_BLUE, 2)
        val revert = Runnable {
            syncFlashTimers.remove(view)
            view.background = normalSyncPillBg(isCenter)
        }
        syncFlashTimers[view] = revert
        uiHandler.postDelayed(revert, 180L)
    }

    private fun clearSyncFlashTimers() {
        syncFlashTimers.values.forEach { uiHandler.removeCallbacks(it) }
        syncFlashTimers.clear()
    }

    private fun buildSubtitleSyncPanel() {
        val subs = host.subtitles()
        titleView.text = I18n.t("字幕同步", "Subtitle Sync")
        subTitleView.visibility = View.GONE
        footerView.visibility = View.GONE

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(context, UiKit.BG_CARD, 8, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(context, 8),
                UiKit.dp(context, 10),
                UiKit.dp(context, 8),
                UiKit.dp(context, 10)
            )
        }

        val statusTv = TextView(context).apply {
            text = subs.formatSyncLabel(subs.delayMs)
            textSize = 18f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(0, 0, 0, UiKit.dp(context, 8))
        }
        syncStatusTextView = statusTv
        box.addView(statusTv)

        val arrowPx = UiKit.dp(context, 10)

        fun createVerticalAxisBtn(
            label: String,
            arrowRotation: Float,
            action: () -> Unit
        ): LinearLayout {
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = false
                isClickable = true
                background = normalSyncPillBg(isCenter = false)
                setPadding(
                    UiKit.dp(context, 8),
                    UiKit.dp(context, 7),
                    UiKit.dp(context, 8),
                    UiKit.dp(context, 7)
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                addView(ImageView(context).apply {
                    setImageDrawable(iconArrowRightWhite)
                    rotation = arrowRotation
                    layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                        rightMargin = UiKit.dp(context, 5)
                    }
                })
                addView(TextView(context).apply {
                    text = label
                    textSize = 12f
                    isSingleLine = true
                    setTextColor(UiKit.TEXT_PRIMARY)
                })
                setOnClickListener { action() }
            }
        }

        // 上轴：推迟字幕（字快了，+0.1s）
        val upBtn = createVerticalAxisBtn(
            label = I18n.t("上键推迟(字快了)", "Up · Later (+0.1s)"),
            arrowRotation = -90f
        ) {
            stepSyncBy(+100L)
            flashSyncButton(syncUpBtn)
        }
        syncUpBtn = upBtn
        box.addView(upBtn)

        // 中轴：左 -10s ｜ 中 暂停/播放 ｜ 右 +10s
        val midRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = UiKit.dp(context, 6)
                bottomMargin = UiKit.dp(context, 6)
            }
        }

        val leftBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = false
            isClickable = true
            background = normalSyncPillBg(isCenter = false)
            setPadding(UiKit.dp(context, 4), UiKit.dp(context, 8), UiKit.dp(context, 4), UiKit.dp(context, 8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = UiKit.dp(context, 4)
            }
            addView(ImageView(context).apply {
                setImageDrawable(iconArrowLeftWhite)
                layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                    rightMargin = UiKit.dp(context, 3)
                }
            })
            addView(TextView(context).apply {
                text = "10s"
                textSize = 12f
                isSingleLine = true
                setTextColor(UiKit.TEXT_PRIMARY)
            })
            setOnClickListener { triggerSyncJump(-10_000L) }
        }
        syncLeftBtn = leftBtn

        val centerTv = TextView(context).apply {
            text = if (host.isPlayingNow()) I18n.t("暂停", "Pause") else I18n.t("播放", "Play")
            textSize = 12f
            isSingleLine = true
            setTextColor(Color.parseColor("#E3F2FD"))
        }
        syncCenterTextView = centerTv

        val centerBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = false
            isClickable = true
            background = normalSyncPillBg(isCenter = true)
            setPadding(UiKit.dp(context, 6), UiKit.dp(context, 8), UiKit.dp(context, 6), UiKit.dp(context, 8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f)
            addView(centerTv)
            setOnClickListener { triggerSyncTogglePlayPause() }
        }
        syncCenterBtn = centerBtn

        val rightBtn = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            isFocusable = false
            isClickable = true
            background = normalSyncPillBg(isCenter = false)
            setPadding(UiKit.dp(context, 4), UiKit.dp(context, 8), UiKit.dp(context, 4), UiKit.dp(context, 8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = UiKit.dp(context, 4)
            }
            addView(TextView(context).apply {
                text = "10s"
                textSize = 12f
                isSingleLine = true
                setTextColor(UiKit.TEXT_PRIMARY)
            })
            addView(ImageView(context).apply {
                setImageDrawable(iconArrowRightWhite)
                layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                    leftMargin = UiKit.dp(context, 3)
                }
            })
            setOnClickListener { triggerSyncJump(+10_000L) }
        }
        syncRightBtn = rightBtn

        midRow.addView(leftBtn)
        midRow.addView(centerBtn)
        midRow.addView(rightBtn)
        box.addView(midRow)

        // 下轴：提前字幕（字慢了，-0.1s）
        val downBtn = createVerticalAxisBtn(
            label = I18n.t("下键提前(字慢了)", "Down · Earlier (-0.1s)"),
            arrowRotation = 90f
        ) {
            stepSyncBy(-100L)
            flashSyncButton(syncDownBtn)
        }
        syncDownBtn = downBtn
        box.addView(downBtn)

        contentBox.addView(box)
    }

    private fun handleSyncKeyStep(direction: Int, repeatCount: Int) {
        val now = System.currentTimeMillis()
        if (repeatCount > 0 && now - syncLastStepMs < 150L) return
        syncLastStepMs = now
        stepSyncBy(direction * 100L)
        flashSyncButton(if (direction > 0) syncUpBtn else syncDownBtn)
    }

    private fun handleSyncJumpKey(deltaMs: Long, repeatCount: Int) {
        val now = System.currentTimeMillis()
        if (repeatCount > 0 && now - syncLastJumpKeyMs < 320L) return
        syncLastJumpKeyMs = now
        triggerSyncJump(deltaMs)
    }

    private fun triggerSyncJump(deltaMs: Long) {
        flashSyncButton(if (deltaMs < 0L) syncLeftBtn else syncRightBtn)
        host.onSyncQuickJump(deltaMs)
        updateSyncPlayState(true)
    }

    private fun triggerSyncTogglePlayPause() {
        flashSyncButton(syncCenterBtn, isCenter = true)
        val nowPlaying = host.onSyncTogglePlayPause()
        updateSyncPlayState(nowPlaying)
    }

    private fun stepSyncBy(deltaMs: Long) {
        val subs = host.subtitles()
        subs.stepSyncBy(deltaMs)
        syncStatusTextView?.text = subs.formatSyncLabel(subs.delayMs)
    }

    // ==================== 共用样式行构建 ====================

    private fun createStyleOptionRow(
        idx: Int,
        label: String,
        onClickRow: (Int) -> Unit
    ): StyleRowHolder {
        val arrowPx = UiKit.dp(context, 10)
        val swatchPx = UiKit.dp(context, 15)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(context, 12),
                UiKit.dp(context, 8),
                UiKit.dp(context, 12),
                UiKit.dp(context, 8)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 5) }
            setOnClickListener {
                selectedIndex = idx
                updateHighlight()
                onClickRow(idx)
            }
        }
        val labelTv = TextView(context).apply {
            text = label
            textSize = 14f
            setTextColor(UiKit.TEXT_PRIMARY)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        row.addView(labelTv)

        val valBox = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val swatchView = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(swatchPx, swatchPx).apply {
                rightMargin = UiKit.dp(context, 7)
            }
            visibility = View.GONE
        }
        val leftIv = ImageView(context).apply {
            setImageDrawable(iconArrowLeftBlue)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                rightMargin = UiKit.dp(context, 6)
            }
        }
        val valTv = TextView(context).apply {
            textSize = 14f
            isSingleLine = true
            maxWidth = UiKit.dp(context, 165)
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(UiKit.ACCENT_BLUE)
        }
        val rightIv = ImageView(context).apply {
            setImageDrawable(iconArrowRightBlue)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                leftMargin = UiKit.dp(context, 6)
            }
        }
        valBox.addView(swatchView)
        valBox.addView(leftIv)
        valBox.addView(valTv)
        valBox.addView(rightIv)
        row.addView(valBox)

        return StyleRowHolder(row, labelTv, swatchView, leftIv, valTv, rightIv)
    }

    // ==================== ASS 独立样式面板 ====================

    private fun buildAssStylePanel() {
        titleView.text = I18n.t("ASS 样式", "ASS Style")
        updateAssStyleTip()

        val labels = listOf(
            I18n.t("垂直位置", "Position"),
            I18n.t("ASS 放大比率", "ASS Scale"),
            I18n.t("ASS 样式", "ASS Mode"),
            I18n.t("双语显示", "Bilingual"),
            I18n.t("恢复默认样式", "Reset Defaults")
        )

        labels.forEachIndexed { idx, label ->
            val holder = createStyleOptionRow(idx, label) { clickedIdx ->
                adjustAssStyleRow(clickedIdx, +1, fromConfirm = true)
            }
            rows.add(holder.row)
            styleRowHolders.add(holder)
            contentBox.addView(holder.row)
        }
        refreshAssStyleValues()
        footerView.text = I18n.t(
            "上下选择 · 左右调节 · 实时生效并按影片记住",
            "Up/Down select · L/R adjust · Live & saved per movie"
        )
    }

    private fun updateAssStyleTip() {
        val subs = host.subtitles()
        val fmt = subs.activeSubtitleFormat()
        subTitleView.visibility = View.VISIBLE
        when (fmt) {
            PlayerSubtitleController.ActiveSubtitleFormat.ASS -> {
                when (subs.settings.assOverrideMode) {
                    AssOverrideMode.PRESERVE_ALL -> {
                        subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                        subTitleView.text = I18n.t(
                            "当前为 ASS 字幕（保留原样式）：按脚本原色彩与比例渲染，可调节位置、缩放与双语。",
                            "ASS (Original): keeps original colors & proportions; adjust position, scale & bilingual."
                        )
                    }
                    AssOverrideMode.OVERRIDE_BOTTOM -> {
                        subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                        subTitleView.text = I18n.t(
                            "当前为 ASS 字幕（底部SRT样式）：底部对白套用 SRT 字体配色，顶部注释保留原样式。",
                            "ASS (Bottom SRT): bottom dialogue uses SRT style; top signs keep original ASS style."
                        )
                    }
                    AssOverrideMode.OVERRIDE_ALL -> {
                        subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                        subTitleView.text = I18n.t(
                            "当前为 ASS 字幕（全部SRT样式）：所有对白均套用 SRT 样式，位置与双语仍由本页控制。",
                            "ASS (All SRT): all lines use SRT font/color; position & bilingual stay here."
                        )
                    }
                }
            }
            PlayerSubtitleController.ActiveSubtitleFormat.SRT -> {
                subTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                subTitleView.text = I18n.t(
                    "当前不是 ASS 字幕，预览仅供参考；参数仍可预先修改并自动保存。",
                    "Current track is not ASS (preview for reference only); settings can still be edited & saved."
                )
            }
            PlayerSubtitleController.ActiveSubtitleFormat.NONE -> {
                subTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                subTitleView.text = I18n.t(
                    "当前已关闭字幕，预览仅供参考；参数仍可修改并自动保存。",
                    "Subtitles are off (preview for reference only); settings can still be edited & saved."
                )
            }
        }
    }

    private fun refreshAssStyleValues() {
        val s = host.subtitles().settings
        val values = listOf(
            I18n.t("距底 ${s.assBottomMarginPercent}%", "Bottom ${s.assBottomMarginPercent}%"),
            "${s.assScalePercent}%",
            s.assOverrideMode.label,
            s.assBilingualMode.label,
            I18n.t("按确定重置", "Press OK")
        )
        styleRowHolders.forEachIndexed { i, holder ->
            val isResetRow = i == 4
            holder.valueView.text = values.getOrElse(i) { "" }
            holder.row.alpha = 1.0f
            holder.labelView.setTextColor(UiKit.TEXT_PRIMARY)
            holder.valueView.setTextColor(if (isResetRow) UiKit.ACCENT_ORANGE else UiKit.ACCENT_BLUE)
            val arrowVis = if (isResetRow) View.INVISIBLE else View.VISIBLE
            holder.leftArrow.visibility = arrowVis
            holder.rightArrow.visibility = arrowVis
            holder.colorSwatch.visibility = View.GONE
        }
    }

    private fun adjustAssStyleRow(rowIdx: Int, delta: Int, fromConfirm: Boolean) {
        val subs = host.subtitles()
        val s = subs.settings
        when (rowIdx) {
            0 -> subs.updateSettings(
                s.copy(assBottomMarginPercent = (s.assBottomMarginPercent + delta * 2).coerceIn(2, 45))
            )
            1 -> subs.updateSettings(
                s.copy(assScalePercent = (s.assScalePercent + delta * 10).coerceIn(60, 200))
            )
            2 -> {
                val all = AssOverrideMode.values()
                val next = all[(s.assOverrideMode.ordinal + delta + all.size) % all.size]
                subs.updateSettings(s.copy(assOverrideMode = next))
            }
            3 -> {
                val all = BilingualDisplayMode.values()
                val next = all[(s.assBilingualMode.ordinal + delta + all.size) % all.size]
                subs.updateSettings(s.copy(assBilingualMode = next))
            }
            4 -> {
                if (fromConfirm) {
                    subs.resetAssDefaults()
                    host.showAlert(I18n.t("已恢复 ASS 默认样式", "ASS style reset to defaults"), 2_000L)
                } else {
                    return
                }
            }
        }
        refreshAssStyleValues()
        updateAssStyleTip()
        host.onRenderSubtitles()
    }

    // ==================== SRT 独立样式面板（主字幕/次字幕顶部标签） ====================

    private fun toggleSrtTab() {
        activeSrtTab = if (activeSrtTab == SrtTab.PRIMARY) SrtTab.SECONDARY else SrtTab.PRIMARY
        selectedIndex = -1
        rebuild()
        host.onRenderSubtitles()
    }

    private fun buildSrtStylePanel() {
        titleView.text = I18n.t("SRT 样式", "SRT Style")
        srtTabBar.visibility = View.VISIBLE
        updateSrtStyleTip()

        val labels = when (activeSrtTab) {
            SrtTab.PRIMARY -> listOf(
                I18n.t("字体选择", "Font"),
                I18n.t("文字大小", "Font Size"),
                I18n.t("字重粗细", "Weight"),
                I18n.t("文字颜色", "Color"),
                I18n.t("文字深浅", "Brightness"),
                I18n.t("边框粗细", "Border"),
                I18n.t("边框深浅", "Border Depth"),
                I18n.t("文字背景", "Background"),
                I18n.t("垂直位置", "Position"),
                I18n.t("双语显示", "Bilingual"),
                I18n.t("恢复默认样式", "Reset Defaults")
            )
            SrtTab.SECONDARY -> listOf(
                I18n.t("字体选择", "Font"),
                I18n.t("文字大小", "Font Size"),
                I18n.t("字重粗细", "Weight"),
                I18n.t("文字颜色", "Color"),
                I18n.t("文字深浅", "Brightness"),
                I18n.t("边框粗细", "Border"),
                I18n.t("边框深浅", "Border Depth"),
                I18n.t("恢复默认样式", "Reset Defaults")
            )
        }

        labels.forEachIndexed { idx, label ->
            val holder = createStyleOptionRow(idx, label) { clickedIdx ->
                adjustSrtStyleRow(clickedIdx, +1, fromConfirm = true)
            }
            rows.add(holder.row)
            styleRowHolders.add(holder)
            contentBox.addView(holder.row)
        }
        refreshSrtStyleValues()
        footerView.text = I18n.t(
            "顶部标签左右切主/次字幕 · 下键调参数 · 按影片记住",
            "Top tabs L/R switch Primary/Secondary · Down to edit"
        )
    }

    private fun updateSrtStyleTip() {
        val subs = host.subtitles()
        val fmt = subs.activeSubtitleFormat()
        subTitleView.visibility = View.VISIBLE
        when {
            fmt == PlayerSubtitleController.ActiveSubtitleFormat.ASS &&
                subs.settings.assOverrideMode == AssOverrideMode.PRESERVE_ALL -> {
                subTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                subTitleView.text = I18n.t(
                    "当前为 ASS 原样式，预览仅供参考；在「ASS样式」切为底部/全部SRT样式后生效。",
                    "Current ASS uses original style (preview only). Switch ASS Mode to SRT to apply."
                )
            }
            fmt == PlayerSubtitleController.ActiveSubtitleFormat.NONE -> {
                subTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                subTitleView.text = I18n.t(
                    "当前已关闭字幕，预览仅供参考；参数仍可修改并自动保存。",
                    "Subtitles are off (preview for reference only); settings can still be edited & saved."
                )
            }
            activeSrtTab == SrtTab.PRIMARY -> {
                subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                subTitleView.text = I18n.t(
                    "主字幕（单语字幕也采用此样式），导入新字体请到首页【设置】或【扫码配置】。",
                    "Primary style (also used for single-language subs). Import fonts via Home [Settings] or [QR Config]."
                )
            }
            else -> {
                subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                subTitleView.text = I18n.t(
                    "次字幕（双语英文行生效），各项均支持独立微调或设为「跟随主字幕」。",
                    "Secondary style (bilingual English line); customize or set any item to \"Follow Primary\"."
                )
            }
        }
    }

    private fun isSrtRowDisabled(rowIdx: Int): Boolean {
        val s = host.subtitles().settings
        return when (activeSrtTab) {
            SrtTab.PRIMARY -> rowIdx == 6 && s.cnStyle.strokeMode == 0
            SrtTab.SECONDARY -> rowIdx == 6 && s.enStyle.resolveWithPrimary(s.cnStyle).strokeMode == 0
        }
    }

    private fun refreshSrtStyleValues() {
        val s = host.subtitles().settings
        val resolvedEn = s.enStyle.resolveWithPrimary(s.cnStyle)
        val values: List<String> = when (activeSrtTab) {
            SrtTab.PRIMARY -> {
                val ls = s.cnStyle
                listOf(
                    SubtitleFontManager.labelForSelection(context, isEnglish = false),
                    ls.scaleLabel(),
                    ls.weightLabel(),
                    ls.colorLabel(),
                    ls.brightnessLabel(),
                    ls.strokeLabel(),
                    if (ls.strokeMode == 0) I18n.t("未启用", "Off") else ls.borderAlphaLabel(),
                    s.bgLabel(),
                    I18n.t("距底 ${s.srtBottomMarginPercent}%", "Bottom ${s.srtBottomMarginPercent}%"),
                    s.srtBilingualMode.label,
                    I18n.t("按确定重置", "Press OK")
                )
            }
            SrtTab.SECONDARY -> {
                val ls = s.enStyle
                listOf(
                    SubtitleFontManager.labelForSelection(context, isEnglish = true),
                    ls.scaleLabel(),
                    ls.weightLabel(),
                    ls.colorLabel(),
                    ls.brightnessLabel(),
                    ls.strokeLabel(),
                    if (resolvedEn.strokeMode == 0) I18n.t("未启用", "Off") else ls.borderAlphaLabel(),
                    I18n.t("按确定重置", "Press OK")
                )
            }
        }

        val resetIdx = if (activeSrtTab == SrtTab.PRIMARY) 10 else 7
        val swatchStyle = if (activeSrtTab == SrtTab.PRIMARY) s.cnStyle else resolvedEn

        styleRowHolders.forEachIndexed { i, holder ->
            val disabled = isSrtRowDisabled(i)
            val isResetRow = i == resetIdx
            holder.valueView.text = values.getOrElse(i) { "" }
            holder.row.alpha = if (disabled) 0.45f else 1.0f
            holder.labelView.setTextColor(if (disabled) UiKit.TEXT_MUTED else UiKit.TEXT_PRIMARY)
            holder.valueView.setTextColor(
                when {
                    disabled -> UiKit.TEXT_MUTED
                    isResetRow -> UiKit.ACCENT_ORANGE
                    else -> UiKit.ACCENT_BLUE
                }
            )
            val arrowVis = if (disabled || isResetRow) View.INVISIBLE else View.VISIBLE
            holder.leftArrow.visibility = arrowVis
            holder.rightArrow.visibility = arrowVis

            if (i == 3 || i == 4) {
                holder.colorSwatch.visibility = View.VISIBLE
                holder.colorSwatch.background = UiKit.roundedBg(
                    context,
                    swatchStyle.effectiveTextColor(),
                    4,
                    if (swatchStyle.strokeMode > 0) swatchStyle.effectiveBorderColor() else UiKit.BORDER_NORMAL,
                    2
                )
            } else {
                holder.colorSwatch.visibility = View.GONE
            }
        }
    }

    private fun cycleWithFollow(current: Int, maxIndex: Int, delta: Int): Int {
        val options = (-1..maxIndex).toList()
        val curIdx = options.indexOf(current).coerceAtLeast(0)
        return options[(curIdx + delta + options.size) % options.size]
    }

    private fun cycleSecondaryScale(current: Int, delta: Int): Int {
        val curIdx = SECONDARY_SCALES.indexOf(current).coerceAtLeast(0)
        return SECONDARY_SCALES[(curIdx + delta + SECONDARY_SCALES.size) % SECONDARY_SCALES.size]
    }

    private fun cycleSubtitleFont(isEnglish: Boolean, delta: Int) {
        val choices = if (isEnglish) {
            SubtitleFontManager.getEnFontChoices(context)
        } else {
            SubtitleFontManager.getCnFontChoices(context)
        }
        if (choices.isEmpty()) return

        val cur = if (isEnglish) {
            SubtitleFontManager.getSelectedEnFontId(context)
        } else {
            SubtitleFontManager.getSelectedCnFontId(context)
        }
        val curIdx = choices.indexOfFirst { it.id == cur }.coerceAtLeast(0)
        val next = choices[(curIdx + delta + choices.size) % choices.size]
        if (isEnglish) {
            SubtitleFontManager.setSelectedEnFontId(context, next.id)
        } else {
            SubtitleFontManager.setSelectedCnFontId(context, next.id)
        }
        host.subtitles().refreshFonts()
    }

    private fun adjustSrtStyleRow(rowIdx: Int, delta: Int, fromConfirm: Boolean) {
        if (isSrtRowDisabled(rowIdx)) return
        val subs = host.subtitles()
        val s = subs.settings

        when (activeSrtTab) {
            SrtTab.PRIMARY -> {
                val cur = s.cnStyle
                when (rowIdx) {
                    0 -> cycleSubtitleFont(isEnglish = false, delta = delta)
                    1 -> subs.updateSettings(s.copy(cnStyle = cur.copy(scalePercent = (cur.scalePercent + delta * 10).coerceIn(60, 200))))
                    2 -> {
                        val len = SubtitleLangStyle.WEIGHT_LABELS_ZH.size
                        subs.updateSettings(s.copy(cnStyle = cur.copy(weightIndex = (cur.weightIndex + delta + len) % len)))
                    }
                    3 -> {
                        val len = SubtitleLangStyle.COLOR_VALUES.size
                        subs.updateSettings(s.copy(cnStyle = cur.copy(colorIndex = (cur.colorIndex + delta + len) % len)))
                    }
                    4 -> {
                        val len = SubtitleLangStyle.BRIGHTNESS_FACTORS.size
                        subs.updateSettings(s.copy(cnStyle = cur.copy(brightnessIndex = (cur.brightnessIndex + delta + len) % len)))
                    }
                    5 -> {
                        val len = SubtitleLangStyle.STROKE_LABELS_ZH.size
                        subs.updateSettings(s.copy(cnStyle = cur.copy(strokeMode = (cur.strokeMode + delta + len) % len)))
                    }
                    6 -> {
                        val len = SubtitleLangStyle.BORDER_ALPHA_VALUES.size
                        subs.updateSettings(s.copy(cnStyle = cur.copy(borderAlphaIndex = (cur.borderAlphaIndex + delta + len) % len)))
                    }
                    7 -> {
                        val len = SubtitleSettings.BG_LABELS_ZH.size
                        subs.updateSettings(s.copy(bgMode = (s.bgMode + delta + len) % len))
                    }
                    8 -> subs.updateSettings(s.copy(srtBottomMarginPercent = (s.srtBottomMarginPercent + delta * 2).coerceIn(2, 45)))
                    9 -> {
                        val all = BilingualDisplayMode.values()
                        val next = all[(s.srtBilingualMode.ordinal + delta + all.size) % all.size]
                        subs.updateSettings(s.copy(srtBilingualMode = next))
                    }
                    10 -> {
                        if (fromConfirm) {
                            subs.resetSrtPrimaryDefaults()
                            host.showAlert(I18n.t("已恢复主字幕默认样式", "Primary SRT style reset"), 2_000L)
                        } else {
                            return
                        }
                    }
                }
            }
            SrtTab.SECONDARY -> {
                val cur = s.enStyle
                when (rowIdx) {
                    0 -> cycleSubtitleFont(isEnglish = true, delta = delta)
                    1 -> subs.updateSettings(s.copy(enStyle = cur.copy(scalePercent = cycleSecondaryScale(cur.scalePercent, delta))))
                    2 -> subs.updateSettings(s.copy(enStyle = cur.copy(weightIndex = cycleWithFollow(cur.weightIndex, SubtitleLangStyle.WEIGHT_LABELS_ZH.lastIndex, delta))))
                    3 -> subs.updateSettings(s.copy(enStyle = cur.copy(colorIndex = cycleWithFollow(cur.colorIndex, SubtitleLangStyle.COLOR_VALUES.lastIndex, delta))))
                    4 -> subs.updateSettings(s.copy(enStyle = cur.copy(brightnessIndex = cycleWithFollow(cur.brightnessIndex, SubtitleLangStyle.BRIGHTNESS_FACTORS.lastIndex, delta))))
                    5 -> subs.updateSettings(s.copy(enStyle = cur.copy(strokeMode = cycleWithFollow(cur.strokeMode, SubtitleLangStyle.STROKE_LABELS_ZH.lastIndex, delta))))
                    6 -> subs.updateSettings(s.copy(enStyle = cur.copy(borderAlphaIndex = cycleWithFollow(cur.borderAlphaIndex, SubtitleLangStyle.BORDER_ALPHA_VALUES.lastIndex, delta))))
                    7 -> {
                        if (fromConfirm) {
                            subs.resetSrtSecondaryDefaults()
                            host.showAlert(I18n.t("已恢复次字幕默认样式", "Secondary SRT style reset"), 2_000L)
                        } else {
                            return
                        }
                    }
                }
            }
        }

        refreshSrtStyleValues()
        updateSrtStyleTip()
        host.onRenderSubtitles()
    }

    private fun updateSrtTabBarVisual() {
        if (srtTabBar.visibility != View.VISIBLE) return
        val barFocused = selectedIndex == -1
        srtTabBar.background = if (barFocused) {
            UiKit.roundedBg(context, Color.parseColor("#182334"), 8, UiKit.ACCENT_BLUE, 2)
        } else {
            UiKit.roundedBg(context, Color.parseColor("#121620"), 8, UiKit.BORDER_NORMAL, 1)
        }

        val isPrimary = activeSrtTab == SrtTab.PRIMARY
        srtPrimaryTab.background = if (isPrimary) {
            UiKit.roundedBg(context, Color.parseColor("#2979FF"), 6, Color.parseColor("#448AFF"), 1)
        } else {
            UiKit.roundedBg(context, Color.TRANSPARENT, 6)
        }
        srtPrimaryTabText.setTextColor(if (isPrimary) Color.WHITE else UiKit.TEXT_SECONDARY)

        srtSecondaryTab.background = if (!isPrimary) {
            UiKit.roundedBg(context, Color.parseColor("#2979FF"), 6, Color.parseColor("#448AFF"), 1)
        } else {
            UiKit.roundedBg(context, Color.TRANSPARENT, 6)
        }
        srtSecondaryTabText.setTextColor(if (!isPrimary) Color.WHITE else UiKit.TEXT_SECONDARY)
    }

    private fun buildAudioPanel() {
        host.onRefreshAudioTracks()
        titleView.text = I18n.t("选择音轨（音频直通）", "Audio Track (Passthrough)")

        val items = host.audioItems()
        if (items.isEmpty()) {
            subTitleView.visibility = View.VISIBLE
            subTitleView.setTextColor(UiKit.TEXT_SECONDARY)
            subTitleView.text = I18n.t("当前视频仅检测到默认音轨", "Only default audio track detected")
            footerView.text = I18n.t("按返回键关闭", "Press Back to close")
            return
        }

        val curMpIdx = host.selectedAudioMpIndex()
        selectedIndex = items
            .indexOfFirst { it.mediaPlayerIndex == curMpIdx && it.mediaPlayerIndex >= 0 }
            .coerceAtLeast(0)

        items.forEachIndexed { idx, opt ->
            val isSel = opt.mediaPlayerIndex >= 0 && opt.mediaPlayerIndex == curMpIdx
            val icon = when {
                opt.mediaPlayerIndex < 0 -> RowIcon.CROSS
                isSel -> RowIcon.CHECK
                else -> RowIcon.NONE
            }
            val row = createSimpleRow(
                label = opt.label,
                icon = icon,
                isActive = isSel,
                isDisabled = opt.mediaPlayerIndex < 0
            ) {
                selectedIndex = idx
                host.onAudioSelected(opt)
            }
            rows.add(row)
            contentBox.addView(row)
        }

        val hasMissing = items.any { it.mediaPlayerIndex < 0 }
        footerView.text = if (hasMissing) {
            I18n.t("上下选择 · 确定切换 | ${host.rawTrackSummary()}", "Up/Down · OK | ${host.rawTrackSummary()}")
        } else {
            I18n.t("上下选择 · 确定切换并保持音频直通 · 返回关闭", "Up/Down select · OK switch (passthrough) · Back close")
        }
    }

    private fun buildRatioPanel() {
        titleView.text = I18n.t("画面比例", "Aspect Ratio")
        val all = AspectMode.values()
        val cur = host.currentAspectMode()
        selectedIndex = cur.ordinal

        all.forEachIndexed { idx, mode ->
            val isSel = mode == cur
            val row = createSimpleRow(
                label = mode.label,
                icon = if (isSel) RowIcon.CHECK else RowIcon.NONE,
                isActive = isSel
            ) {
                selectedIndex = idx
                host.onAspectRatioSelected(mode, closeAfter = true)
                close()
            }
            rows.add(row)
            contentBox.addView(row)
        }
        footerView.text = I18n.t("上下实时切换对比 · 确定/返回关闭", "Up/Down live preview · OK/Back close")
    }

    private fun refreshRatioCheckmarks(activeMode: AspectMode) {
        val all = AspectMode.values()
        rows.forEachIndexed { idx, row ->
            val iv = row.getChildAt(0) as? ImageView
            val tv = row.getChildAt(1) as? TextView
            val isSel = all.getOrNull(idx) == activeMode
            iv?.visibility = if (isSel) View.VISIBLE else View.INVISIBLE
            tv?.setTextColor(if (isSel) Color.parseColor("#80D8FF") else UiKit.TEXT_PRIMARY)
        }
    }

    private fun buildEpisodePanel() {
        val list = host.playlist()
        val curIdx = host.currentPlaylistIndex()
        titleView.text = I18n.t("选集（共 ${list.size} 集）", "Episodes (${list.size})")
        selectedIndex = curIdx

        list.forEachIndexed { idx, item ->
            val isCur = idx == curIdx
            val row = createSimpleRow(
                label = "${idx + 1}. ${item.name}",
                icon = if (isCur) RowIcon.PLAY else RowIcon.NONE,
                isActive = isCur,
                singleLineMiddle = true
            ) {
                selectedIndex = idx
                close()
                if (idx != curIdx) host.onEpisodeSelected(idx)
            }
            rows.add(row)
            contentBox.addView(row)
        }
        footerView.text = I18n.t("上下选集 · 确定播放 · 返回关闭", "Up/Down select · OK play · Back close")
    }

    private fun createSimpleRow(
        label: String,
        icon: RowIcon = RowIcon.NONE,
        isActive: Boolean = false,
        isDisabled: Boolean = false,
        singleLineMiddle: Boolean = false,
        onClick: () -> Unit
    ): LinearLayout {
        val iconPx = UiKit.dp(context, 14)
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                UiKit.dp(context, 12),
                UiKit.dp(context, 10),
                UiKit.dp(context, 12),
                UiKit.dp(context, 10)
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = UiKit.dp(context, 6) }

            addView(ImageView(context).apply {
                layoutParams = LinearLayout.LayoutParams(iconPx, iconPx).apply {
                    rightMargin = UiKit.dp(context, 8)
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
            })

            addView(TextView(context).apply {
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

    private fun updateHighlight() {
        updateSrtTabBarVisual()
        rows.forEachIndexed { idx, row ->
            val selected = idx == selectedIndex
            row.background = if (selected) {
                UiKit.roundedBg(context, Color.parseColor("#26354D"), 6, UiKit.ACCENT_BLUE, 2)
            } else {
                UiKit.roundedBg(context, UiKit.BG_CARD, 6, UiKit.BORDER_NORMAL, 1)
            }
        }
        if (selectedIndex < 0) {
            scrollView.post { scrollView.smoothScrollTo(0, 0) }
            return
        }
        val targetRow = rows.getOrNull(selectedIndex) ?: return
        scrollView.post {
            val top = targetRow.top
            val bottom = targetRow.bottom
            val scrollY = scrollView.scrollY
            val visH = scrollView.height
            if (visH <= 0) return@post
            if (top < scrollY) {
                scrollView.smoothScrollTo(0, top)
            } else if (bottom > scrollY + visH) {
                scrollView.smoothScrollTo(0, bottom - visH)
            }
        }
    }
}
