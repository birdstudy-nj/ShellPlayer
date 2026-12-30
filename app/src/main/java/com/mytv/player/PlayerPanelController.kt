package com.mytv.player

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.Drawable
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
        SUB_STYLE,
        SUB_FONT_UPLOAD,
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

        fun onBeforePanelOpen()
        fun onRefreshAudioTracks()
        fun onAudioSelected(item: AudioItem)
        fun onAspectRatioSelected(mode: AspectMode, closeAfter: Boolean)
        fun onEpisodeSelected(index: Int)
        fun onSaveProgress()
        fun onRenderSubtitles()
        fun showAlert(message: String, durationMs: Long = 2_000L)
    }

    private val iconArrowLeftBlue: Drawable = UiKit.createArrowLeftIcon(context, 12, UiKit.ACCENT_BLUE)
    private val iconArrowRightBlue: Drawable = UiKit.createArrowRightIcon(context, 12, UiKit.ACCENT_BLUE)
    private val iconArrowLeftWhite: Drawable = UiKit.createArrowLeftIcon(context, 12, UiKit.TEXT_PRIMARY)
    private val iconArrowRightWhite: Drawable = UiKit.createArrowRightIcon(context, 12, UiKit.TEXT_PRIMARY)
    private val iconCheck: Drawable = UiKit.createCheckIcon(context, 14)
    private val iconPlay: Drawable = UiKit.createPlayIcon(context, 13)
    private val iconCross: Drawable = UiKit.createCrossIcon(context, 13)

    private lateinit var card: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var subTitleView: TextView
    private lateinit var scrollView: MaxHeightScrollView
    private lateinit var contentBox: LinearLayout
    private lateinit var footerView: TextView

    var activeMode: Mode = Mode.NONE
        private set
    private var activeStyleGroup: StyleGroup = StyleGroup.GENERAL
    private var selectedIndex: Int = 0
    private val rows = mutableListOf<LinearLayout>()
    private val styleRowHolders = mutableListOf<StyleRowHolder>()
    private var syncStatusTextView: TextView? = null
    private var syncAccelTextView: TextView? = null
    private var debugAccessUrl: String? = null
    private var fontUploadUrl: String? = null
    private var syncHoldStartMs: Long = 0L
    private var syncLastStepMs: Long = 0L

    val isOpen: Boolean get() = activeMode != Mode.NONE
    val isStyleOpen: Boolean get() = activeMode == Mode.SUB_STYLE || activeMode == Mode.SUB_FONT_UPLOAD
    val isDebugOpen: Boolean get() = activeMode == Mode.DEBUG
    val isTrackOpen: Boolean get() = activeMode == Mode.SUB_TRACK
    val isAudioOpen: Boolean get() = activeMode == Mode.AUDIO

    init {
        setupCard(rootLayout)
    }

    private fun setupCard(rootLayout: FrameLayout) {
        val screenH = context.resources.displayMetrics.heightPixels
        val maxListHeight = (screenH * 0.64f).toInt().coerceAtLeast(UiKit.dp(context, 240))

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

    fun isFocusingAssScale(): Boolean {
        return activeMode == Mode.SUB_STYLE &&
            activeStyleGroup == StyleGroup.GENERAL &&
            selectedIndex == 5 &&
            host.subtitles().settings.assOverrideMode != AssOverrideMode.OVERRIDE_ALL
    }

    fun open(mode: Mode) {
        host.onBeforePanelOpen()
        if (activeMode == Mode.DEBUG && mode != Mode.DEBUG) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }
        if (activeMode == Mode.SUB_FONT_UPLOAD && mode != Mode.SUB_FONT_UPLOAD) {
            SubtitleFontManager.stopUploadServer()
            fontUploadUrl = null
        }

        activeMode = mode
        if (mode == Mode.SUB_STYLE || mode == Mode.DEBUG || mode == Mode.SUB_FONT_UPLOAD) {
            selectedIndex = 0
        }
        if (mode == Mode.DEBUG) {
            debugAccessUrl = PlaybackDebugRecorder.startWebServer()
        }
        if (mode == Mode.SUB_FONT_UPLOAD) {
            fontUploadUrl = SubtitleFontManager.startUploadServer(context) { event, fontName ->
                host.subtitles().refreshFonts()
                when (event) {
                    "UPLOAD" -> host.showAlert(
                        I18n.t(
                            "已收到字体：${SubtitleFontManager.displayNameOf(fontName)}",
                            "Font uploaded: ${SubtitleFontManager.displayNameOf(fontName)}"
                        )
                    )
                    "APPLY" -> host.showAlert(
                        I18n.t(
                            "已切换字体：${if (fontName.isBlank()) "系统默认" else SubtitleFontManager.displayNameOf(fontName)}",
                            "Font applied: ${if (fontName.isBlank()) "System" else SubtitleFontManager.displayNameOf(fontName)}"
                        )
                    )
                    "DELETE" -> host.showAlert(I18n.t("已删除自定义字体", "Custom font deleted"))
                }
                if (activeMode == Mode.SUB_FONT_UPLOAD) {
                    updateFontUploadStatusText()
                } else if (activeMode == Mode.SUB_STYLE) {
                    refreshStyleRowValues()
                }
            }
        }
        syncHoldStartMs = 0L

        val screenW = context.resources.displayMetrics.widthPixels
        val targetWidth = when (mode) {
            Mode.RATIO ->
                (screenW * 0.25f).toInt().coerceIn(UiKit.dp(context, 250), UiKit.dp(context, 350))
            Mode.SUB_SYNC ->
                (screenW * 0.32f).toInt().coerceIn(UiKit.dp(context, 330), UiKit.dp(context, 440))
            Mode.DEBUG, Mode.SUB_FONT_UPLOAD ->
                (screenW * 0.34f).toInt().coerceIn(UiKit.dp(context, 320), UiKit.dp(context, 420))
            Mode.SUB_STYLE ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(context, 350), UiKit.dp(context, 480))
            else ->
                (screenW * 0.36f).toInt().coerceIn(UiKit.dp(context, 340), UiKit.dp(context, 500))
        }
        val lp = card.layoutParams as FrameLayout.LayoutParams
        lp.width = targetWidth
        card.layoutParams = lp

        rebuild()
        card.visibility = View.VISIBLE
        host.onRenderSubtitles()
    }

    fun close() {
        if (activeMode == Mode.NONE) return
        val wasSync = activeMode == Mode.SUB_SYNC
        val wasDebug = activeMode == Mode.DEBUG
        val wasFontUpload = activeMode == Mode.SUB_FONT_UPLOAD
        activeMode = Mode.NONE
        syncHoldStartMs = 0L
        card.visibility = View.GONE
        if (wasDebug) {
            PlaybackDebugRecorder.stopWebServer()
            debugAccessUrl = null
        }
        if (wasFontUpload) {
            SubtitleFontManager.stopUploadServer()
            fontUploadUrl = null
        }
        if (wasSync) {
            host.onSaveProgress()
        }
        host.onRenderSubtitles()
    }

    fun rebuild() {
        contentBox.removeAllViews()
        rows.clear()
        styleRowHolders.clear()
        syncStatusTextView = null
        syncAccelTextView = null
        subTitleView.visibility = View.GONE

        when (activeMode) {
            Mode.SUB_TRACK -> buildSubtitleTrackPanel()
            Mode.SUB_SYNC -> buildSubtitleSyncPanel()
            Mode.SUB_STYLE -> buildSubtitleStylePanel()
            Mode.SUB_FONT_UPLOAD -> buildFontUploadPanel()
            Mode.AUDIO -> buildAudioPanel()
            Mode.RATIO -> buildRatioPanel()
            Mode.DEBUG -> buildDebugPanel()
            Mode.EPISODE -> buildEpisodePanel()
            Mode.NONE -> Unit
        }
        if (rows.isNotEmpty()) {
            selectedIndex = selectedIndex.coerceIn(0, rows.lastIndex)
            updateHighlight()
        }
    }

    fun refreshStyleContext() {
        if (activeMode == Mode.SUB_STYLE) {
            updateStylePanelSubtitleTip()
            refreshStyleRowValues()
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

    private fun updateFontUploadStatusText() {
        if (activeMode != Mode.SUB_FONT_UPLOAD) return
        val count = SubtitleFontManager.listFonts(context).size
        val curCn = SubtitleFontManager.labelForSelection(context, isEnglish = false)
        subTitleView.visibility = View.VISIBLE
        subTitleView.setTextColor(UiKit.ACCENT_GREEN)
        subTitleView.text = I18n.t(
            "已存 $count 款字体 · 当前中文：$curCn",
            "$count custom font(s) · Active CN: $curCn"
        )
    }

    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (activeMode == Mode.NONE) return false
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (activeMode == Mode.SUB_FONT_UPLOAD) {
                open(Mode.SUB_STYLE)
            } else {
                close()
            }
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            close()
            return true
        }
        return when (activeMode) {
            Mode.SUB_SYNC -> {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> handleSyncKeyStep(-1, event?.repeatCount ?: 0)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> handleSyncKeyStep(+1, event?.repeatCount ?: 0)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> resetSyncOffset()
                }
                true
            }
            Mode.SUB_STYLE -> {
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
                    KeyEvent.KEYCODE_DPAD_LEFT -> adjustStyleRow(selectedIndex, -1, fromConfirm = false)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> adjustStyleRow(selectedIndex, +1, fromConfirm = false)
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER ->
                        adjustStyleRow(selectedIndex, +1, fromConfirm = true)
                }
                true
            }
            Mode.SUB_FONT_UPLOAD -> {
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> open(Mode.SUB_STYLE)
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
        if (activeMode == Mode.SUB_SYNC &&
            (keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
        ) {
            syncHoldStartMs = 0L
            syncAccelTextView?.visibility = View.GONE
            return true
        }
        return false
    }

    private fun buildFontUploadPanel() {
        titleView.text = I18n.t("扫码上传字幕字体", "Upload Subtitle Font")
        updateFontUploadStatusText()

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
            ).apply { bottomMargin = UiKit.dp(context, 8) }
        }

        val url = fontUploadUrl
        if (url != null) {
            val qrPx = UiKit.dp(context, 152)
            qrBox.addView(ImageView(context).apply {
                setImageBitmap(WebConfigServer.generateQrBitmap(url, qrPx))
                setBackgroundColor(Color.WHITE)
                setPadding(
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6)
                )
                layoutParams = LinearLayout.LayoutParams(qrPx, qrPx)
            })
            qrBox.addView(TextView(context).apply {
                text = url
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#80D8FF"))
                setPadding(0, UiKit.dp(context, 8), 0, UiKit.dp(context, 3))
            })
            qrBox.addView(TextView(context).apply {
                text = I18n.t(
                    "手机连同一 Wi-Fi 扫码，选择 .ttf / .otf 字体上传\n上传后电视实时预览，并可在手机端管理删除",
                    "Scan on same Wi-Fi to upload .ttf / .otf fonts.\nUpdates live on TV; manage or delete on phone."
                )
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(UiKit.TEXT_SECONDARY)
            })
        } else {
            qrBox.addView(TextView(context).apply {
                text = I18n.t(
                    "启动局域网上传服务失败，请检查网络连接",
                    "Failed to start LAN upload server. Check network."
                )
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(UiKit.ACCENT_WARN)
            })
        }
        contentBox.addView(qrBox)

        val backRow = createSimpleRow(
            label = I18n.t("完成并返回字幕样式", "Done · Back to Subtitle Style"),
            icon = RowIcon.CHECK,
            isActive = true
        ) {
            open(Mode.SUB_STYLE)
        }
        rows.add(backRow)
        contentBox.addView(backRow)

        footerView.text = I18n.t(
            "确定/返回回到样式面板 · 菜单键关闭",
            "OK/Back returns to Style · Menu closes"
        )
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
            val qrPx = UiKit.dp(context, 146)
            qrBox.addView(ImageView(context).apply {
                setImageBitmap(WebConfigServer.generateQrBitmap(url, qrPx))
                setBackgroundColor(Color.WHITE)
                setPadding(
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 6)
                )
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

    private fun buildSubtitleSyncPanel() {
        val subs = host.subtitles()
        titleView.text = I18n.t("字幕同步", "Subtitle Sync")
        subTitleView.visibility = View.GONE

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = UiKit.roundedBg(context, UiKit.BG_CARD, 8, UiKit.ACCENT_BLUE, 1)
            setPadding(
                UiKit.dp(context, 12),
                UiKit.dp(context, 14),
                UiKit.dp(context, 12),
                UiKit.dp(context, 14)
            )
        }

        val statusTv = TextView(context).apply {
            text = subs.formatSyncLabel(subs.delayMs)
            textSize = 21f
            setTextColor(UiKit.ACCENT_BLUE)
            gravity = Gravity.CENTER
            isSingleLine = true
        }
        syncStatusTextView = statusTv
        box.addView(statusTv)

        val arrowPx = UiKit.dp(context, 11)
        val hintRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, UiKit.dp(context, 8), 0, UiKit.dp(context, 6))
        }
        hintRow.addView(ImageView(context).apply {
            setImageDrawable(iconArrowLeftWhite)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                rightMargin = UiKit.dp(context, 4)
            }
        })
        hintRow.addView(TextView(context).apply {
            text = I18n.t("左键提前(字慢了)", "Earlier (Left)")
            textSize = 12f
            isSingleLine = true
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        hintRow.addView(View(context).apply {
            layoutParams = LinearLayout.LayoutParams(UiKit.dp(context, 12), 1)
        })
        hintRow.addView(TextView(context).apply {
            text = I18n.t("右键推迟(字快了)", "Later (Right)")
            textSize = 12f
            isSingleLine = true
            setTextColor(UiKit.TEXT_PRIMARY)
        })
        hintRow.addView(ImageView(context).apply {
            setImageDrawable(iconArrowRightWhite)
            layoutParams = LinearLayout.LayoutParams(arrowPx, arrowPx).apply {
                leftMargin = UiKit.dp(context, 4)
            }
        })
        box.addView(hintRow)

        val accelTv = TextView(context).apply {
            textSize = 11f
            setTextColor(UiKit.ACCENT_GREEN)
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(0, 0, 0, UiKit.dp(context, 6))
            visibility = View.GONE
        }
        syncAccelTextView = accelTv
        box.addView(accelTv)

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = UiKit.dp(context, 4) }
        }

        fun syncPill(
            txt: String,
            leftIcon: Drawable? = null,
            rightIcon: Drawable? = null,
            weight: Float = 1f,
            action: () -> Unit
        ): LinearLayout {
            val pillArrowPx = UiKit.dp(context, 10)
            return LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                isFocusable = false
                isClickable = true
                background = UiKit.roundedBg(context, Color.parseColor("#26354D"), 6, UiKit.BORDER_NORMAL, 1)
                setPadding(
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 8),
                    UiKit.dp(context, 6),
                    UiKit.dp(context, 8)
                )
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                    leftMargin = UiKit.dp(context, 3)
                    rightMargin = UiKit.dp(context, 3)
                }
                if (leftIcon != null) {
                    addView(ImageView(context).apply {
                        setImageDrawable(leftIcon)
                        layoutParams = LinearLayout.LayoutParams(pillArrowPx, pillArrowPx).apply {
                            rightMargin = UiKit.dp(context, 4)
                        }
                    })
                }
                addView(TextView(context).apply {
                    text = txt
                    textSize = 12f
                    isSingleLine = true
                    setTextColor(UiKit.TEXT_PRIMARY)
                })
                if (rightIcon != null) {
                    addView(ImageView(context).apply {
                        setImageDrawable(rightIcon)
                        layoutParams = LinearLayout.LayoutParams(pillArrowPx, pillArrowPx).apply {
                            leftMargin = UiKit.dp(context, 4)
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

        contentBox.addView(box)
        footerView.text = I18n.t("短按0.1s · 长按加速 · 确定归零 · 关闭自动记住", "Tap 0.1s · Hold fast · OK reset · Auto-saved")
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
        val subs = host.subtitles()
        subs.stepSyncBy(deltaMs)
        syncStatusTextView?.text = subs.formatSyncLabel(subs.delayMs)
    }

    private fun resetSyncOffset() {
        val subs = host.subtitles()
        subs.resetSyncOffset()
        syncStatusTextView?.text = subs.formatSyncLabel(0L)
        syncAccelTextView?.apply {
            text = I18n.t("已归零（正常 0.0s）", "Reset (0.0s)")
            visibility = View.VISIBLE
        }
        host.onSaveProgress()
    }

    private fun buildSubtitleStylePanel() {
        titleView.text = I18n.t("字幕样式", "Subtitle Style")
        updateStylePanelSubtitleTip()

        val arrowPx = UiKit.dp(context, 10)
        val swatchPx = UiKit.dp(context, 15)
        val labels = when (activeStyleGroup) {
            StyleGroup.GENERAL -> listOf(
                I18n.t("样式分组", "Group"),
                I18n.t("双语显示", "Bilingual"),
                I18n.t("垂直位置", "Position"),
                I18n.t("文字背景", "Background"),
                I18n.t("ASS 样式", "ASS Mode"),
                I18n.t("ASS 放大比率", "ASS Scale"),
                I18n.t("扫码上传字体", "Upload Font"),
                I18n.t("恢复默认样式", "Reset Defaults")
            )
            StyleGroup.CN, StyleGroup.EN -> listOf(
                I18n.t("样式分组", "Group"),
                I18n.t("字体选择", "Font"),
                I18n.t("文字大小", "Font Size"),
                I18n.t("字重粗细", "Weight"),
                I18n.t("文字颜色", "Color"),
                I18n.t("文字深浅", "Brightness"),
                I18n.t("边框粗细", "Border"),
                I18n.t("边框深浅", "Border Depth")
            )
        }

        labels.forEachIndexed { idx, label ->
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
                    adjustStyleRow(idx, +1, fromConfirm = true)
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
                maxWidth = UiKit.dp(context, 150)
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

            rows.add(row)
            styleRowHolders.add(StyleRowHolder(row, labelTv, swatchView, leftIv, valTv, rightIv))
            contentBox.addView(row)
        }
        refreshStyleRowValues()
        footerView.text = I18n.t(
            "第1行左右切分组(通用/中文/英文) · 实时生效全局保存",
            "Row 1 L/R switches Group · Live preview & auto-saved"
        )
    }

    private fun currentEditingLangStyle(): SubtitleLangStyle {
        val s = host.subtitles().settings
        return if (activeStyleGroup == StyleGroup.EN) s.enStyle else s.cnStyle
    }

    private fun isStyleRowDisabled(rowIdx: Int): Boolean {
        if (rowIdx == 0) return false
        val subs = host.subtitles()
        return when (activeStyleGroup) {
            StyleGroup.GENERAL -> {
                rowIdx == 5 && subs.settings.assOverrideMode == AssOverrideMode.OVERRIDE_ALL
            }
            StyleGroup.CN, StyleGroup.EN -> {
                val assPreserveAll = subs.isCurrentSubtitleAss() &&
                    subs.settings.assOverrideMode == AssOverrideMode.PRESERVE_ALL
                when (rowIdx) {
                    2, 4, 5 -> assPreserveAll
                    7 -> currentEditingLangStyle().strokeMode == 0
                    else -> false
                }
            }
        }
    }

    private fun updateStylePanelSubtitleTip() {
        val subs = host.subtitles()
        subTitleView.visibility = View.VISIBLE
        if (subs.isCurrentSubtitleAss()) {
            when (subs.settings.assOverrideMode) {
                AssOverrideMode.PRESERVE_ALL -> {
                    subTitleView.setTextColor(UiKit.ACCENT_ORANGE)
                    subTitleView.text = I18n.t(
                        "当前为 ASS 字幕（保留全部）：字号与颜色由脚本控制，可在通用里调「ASS 放大比率」，或切换为「仅覆盖底部」。",
                        "ASS (Preserve All): script controls size/color. Use \"ASS Scale\" or switch to \"Bottom Only\"."
                    )
                }
                AssOverrideMode.OVERRIDE_BOTTOM -> {
                    subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                    subTitleView.text = I18n.t(
                        "当前为 ASS 字幕（仅覆盖底部）：底部对白套用中/英自定义样式，顶部注释与屏幕字保留原样式。",
                        "ASS (Bottom Only): bottom dialogue uses CN/EN styles; top signs/notes keep original style."
                    )
                }
                AssOverrideMode.OVERRIDE_ALL -> {
                    subTitleView.setTextColor(UiKit.ACCENT_GREEN)
                    subTitleView.text = I18n.t(
                        "当前为 ASS 字幕（全部覆盖）：所有对白均按中/英自定义样式统一渲染。",
                        "ASS (Override All): all lines rendered with custom CN/EN styles."
                    )
                }
            }
        } else {
            subTitleView.setTextColor(UiKit.ACCENT_GREEN)
            subTitleView.text = when (activeStyleGroup) {
                StyleGroup.GENERAL -> I18n.t("支持双语过滤、扫码传字体与位置调节；切至「中文/英文」可分别选字体与配色。", "Adjust bilingual, upload custom fonts & layout; switch to CN/EN for font & color.")
                StyleGroup.CN -> I18n.t("中文主样式（单语字幕也采用此样式），可左右切换自定义字体，无字体时按确定扫码上传。", "Chinese / primary style; L/R switches fonts, OK opens QR upload when empty.")
                StyleGroup.EN -> I18n.t("英文副样式（仅双语字幕生效），默认「跟随中文」字体，也可单独指定英文字体。", "English secondary style (bilingual only); defaults to CN font or pick separately.")
            }
        }
    }

    private fun refreshStyleRowValues() {
        val s = host.subtitles().settings
        val groupLabel = when (activeStyleGroup) {
            StyleGroup.GENERAL -> I18n.t("通用", "General")
            StyleGroup.CN -> I18n.t("中文", "Chinese")
            StyleGroup.EN -> I18n.t("英文", "English")
        }
        val fontCount = SubtitleFontManager.listFonts(context).size

        val values: List<String> = when (activeStyleGroup) {
            StyleGroup.GENERAL -> listOf(
                groupLabel,
                s.bilingualMode.label,
                I18n.t("距底 ${s.bottomMarginPercent}%", "Bottom ${s.bottomMarginPercent}%"),
                s.bgLabel(),
                s.assOverrideMode.label,
                if (s.assOverrideMode == AssOverrideMode.OVERRIDE_ALL) {
                    I18n.t("未启用", "Off")
                } else {
                    "${s.assScalePercent}%"
                },
                if (fontCount > 0) I18n.t("已存${fontCount}款 · 扫码", "$fontCount saved · QR")
                else I18n.t("按确定扫码", "Scan QR"),
                I18n.t("按确定重置", "Press OK")
            )
            StyleGroup.CN, StyleGroup.EN -> {
                val ls = currentEditingLangStyle()
                val isEn = activeStyleGroup == StyleGroup.EN
                listOf(
                    groupLabel,
                    SubtitleFontManager.labelForSelection(context, isEnglish = isEn),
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
            val isUploadRow = activeStyleGroup == StyleGroup.GENERAL && i == 6
            val isResetRow = activeStyleGroup == StyleGroup.GENERAL && i == 7
            holder.valueView.text = values.getOrElse(i) { "" }
            holder.row.alpha = if (disabled) 0.45f else 1.0f
            holder.labelView.setTextColor(if (disabled) UiKit.TEXT_MUTED else UiKit.TEXT_PRIMARY)
            holder.valueView.setTextColor(
                when {
                    disabled -> UiKit.TEXT_MUTED
                    isUploadRow -> UiKit.ACCENT_GREEN
                    isResetRow -> UiKit.ACCENT_ORANGE
                    i == 0 -> Color.parseColor("#80D8FF")
                    else -> UiKit.ACCENT_BLUE
                }
            )
            val arrowVis = if (disabled || isResetRow || isUploadRow) View.INVISIBLE else View.VISIBLE
            holder.leftArrow.visibility = arrowVis
            holder.rightArrow.visibility = arrowVis

            if (isLangTab && (i == 4 || i == 5)) {
                holder.colorSwatch.visibility = View.VISIBLE
                holder.colorSwatch.background = UiKit.roundedBg(
                    context,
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

    private fun cycleSubtitleFont(isEnglish: Boolean, delta: Int, fromConfirm: Boolean) {
        val uploaded = SubtitleFontManager.listFonts(context)
        if (fromConfirm && uploaded.isEmpty()) {
            open(Mode.SUB_FONT_UPLOAD)
            return
        }
        val choices = mutableListOf<String>()
        if (isEnglish) {
            choices.add(SubtitleFontManager.FONT_FOLLOW_CN)
        }
        choices.add(SubtitleFontManager.FONT_SYSTEM)
        uploaded.forEach { choices.add(it.fileName) }

        if (choices.size <= 1) {
            host.showAlert(I18n.t("暂未上传字体，按确定扫码上传", "No custom fonts yet, press OK to upload"))
            return
        }
        val cur = if (isEnglish) {
            SubtitleFontManager.getSelectedEnFontId(context)
        } else {
            SubtitleFontManager.getSelectedCnFontId(context)
        }
        val curIdx = choices.indexOf(cur).coerceAtLeast(0)
        val nextId = choices[(curIdx + delta + choices.size) % choices.size]
        if (isEnglish) {
            SubtitleFontManager.setSelectedEnFontId(context, nextId)
        } else {
            SubtitleFontManager.setSelectedCnFontId(context, nextId)
        }
        host.subtitles().refreshFonts()
    }

    private fun adjustStyleRow(rowIdx: Int, delta: Int, fromConfirm: Boolean = false) {
        if (rowIdx == 0) {
            val all = StyleGroup.values()
            activeStyleGroup = all[(activeStyleGroup.ordinal + delta + all.size) % all.size]
            selectedIndex = 0
            rebuild()
            host.onRenderSubtitles()
            return
        }
        if (isStyleRowDisabled(rowIdx)) return

        val subs = host.subtitles()
        val s = subs.settings
        when (activeStyleGroup) {
            StyleGroup.GENERAL -> {
                when (rowIdx) {
                    1 -> {
                        val all = BilingualDisplayMode.values()
                        val next = all[(s.bilingualMode.ordinal + delta + all.size) % all.size]
                        subs.updateSettings(s.copy(bilingualMode = next))
                    }
                    2 -> subs.updateSettings(
                        s.copy(bottomMarginPercent = (s.bottomMarginPercent + delta * 2).coerceIn(2, 45))
                    )
                    3 -> {
                        val len = SubtitleSettings.BG_LABELS_ZH.size
                        subs.updateSettings(s.copy(bgMode = (s.bgMode + delta + len) % len))
                    }
                    4 -> {
                        val all = AssOverrideMode.values()
                        val next = all[(s.assOverrideMode.ordinal + delta + all.size) % all.size]
                        subs.updateSettings(s.copy(assOverrideMode = next))
                    }
                    5 -> subs.updateSettings(
                        s.copy(assScalePercent = (s.assScalePercent + delta * 10).coerceIn(60, 200))
                    )
                    6 -> {
                        if (fromConfirm) {
                            open(Mode.SUB_FONT_UPLOAD)
                        }
                        return
                    }
                    7 -> {
                        if (fromConfirm) {
                            subs.updateSettings(SubtitleSettings.defaults())
                            SubtitleFontManager.resetSelection(context)
                            subs.refreshFonts()
                            host.showAlert(I18n.t("已恢复默认字幕样式", "Subtitle style reset to defaults"), 2_000L)
                        } else {
                            return
                        }
                    }
                }
            }
            StyleGroup.CN, StyleGroup.EN -> {
                if (rowIdx == 1) {
                    cycleSubtitleFont(isEnglish = activeStyleGroup == StyleGroup.EN, delta = delta, fromConfirm = fromConfirm)
                    if (activeMode == Mode.SUB_STYLE) {
                        refreshStyleRowValues()
                        host.onRenderSubtitles()
                    }
                    return
                }
                val cur = currentEditingLangStyle()
                val updated = when (rowIdx) {
                    2 -> cur.copy(scalePercent = (cur.scalePercent + delta * 10).coerceIn(60, 200))
                    3 -> {
                        val len = SubtitleLangStyle.WEIGHT_LABELS_ZH.size
                        cur.copy(weightIndex = (cur.weightIndex + delta + len) % len)
                    }
                    4 -> {
                        val len = SubtitleLangStyle.COLOR_VALUES.size
                        cur.copy(colorIndex = (cur.colorIndex + delta + len) % len)
                    }
                    5 -> {
                        val len = SubtitleLangStyle.BRIGHTNESS_FACTORS.size
                        cur.copy(brightnessIndex = (cur.brightnessIndex + delta + len) % len)
                    }
                    6 -> {
                        val len = SubtitleLangStyle.STROKE_LABELS_ZH.size
                        cur.copy(strokeMode = (cur.strokeMode + delta + len) % len)
                    }
                    7 -> {
                        val len = SubtitleLangStyle.BORDER_ALPHA_VALUES.size
                        cur.copy(borderAlphaIndex = (cur.borderAlphaIndex + delta + len) % len)
                    }
                    else -> cur
                }
                if (activeStyleGroup == StyleGroup.CN) {
                    subs.updateSettings(s.copy(cnStyle = updated))
                } else {
                    subs.updateSettings(s.copy(enStyle = updated))
                }
            }
        }

        refreshStyleRowValues()
        if (activeMode == Mode.SUB_STYLE) {
            updateStylePanelSubtitleTip()
        }
        host.onRenderSubtitles()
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
        rows.forEachIndexed { idx, row ->
            val selected = idx == selectedIndex
            row.background = if (selected) {
                UiKit.roundedBg(context, Color.parseColor("#26354D"), 6, UiKit.ACCENT_BLUE, 2)
            } else {
                UiKit.roundedBg(context, UiKit.BG_CARD, 6, UiKit.BORDER_NORMAL, 1)
            }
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
