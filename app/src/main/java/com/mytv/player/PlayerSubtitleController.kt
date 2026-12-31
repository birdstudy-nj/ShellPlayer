package com.mytv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class PlayerSubtitleController(
    private val context: Context,
    private val overlay: SubtitleOverlayView,
    private val host: Host
) {
    enum class StylePreviewMode {
        NONE,
        ASS,
        SRT
    }

    enum class ActiveSubtitleFormat {
        NONE,
        ASS,
        SRT
    }

    interface Host {
        fun isFinishing(): Boolean
        fun currentShortcut(): ShortcutItem
        fun currentFilePath(): String
        fun currentFileName(): String
        fun currentHeaderInfo(): MediaHeaderInfo
        fun currentPositionMs(): Long
        fun isRemoteSource(): Boolean
        fun showAlert(message: String)
        fun onSubtitleTrackButtonText(text: String)
        fun onSubtitleSyncButtonText(text: String)
        fun onSubtitleStyleContextChanged()
        fun onSubtitleTrackListChanged()
        fun onRenderSubtitlesRequested()
        fun onTelemetryDirty()
    }

    private val uiHandler = Handler(Looper.getMainLooper())

    var settings: SubtitleSettings = AppStore.getSubtitleSettings(context)
        private set

    val options = mutableListOf<SubtitleTrackOption>()
    var activeOption: SubtitleTrackOption =
        SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF)
        private set

    private var userManuallyPicked = false
    private var externalEntries: List<MediaEntry> = emptyList()

    @Volatile private var staticCues: List<SubtitleCue> = emptyList()
    @Volatile private var staticCuesIsBilingual: Boolean = false
    @Volatile var liveSniffer: MkvLiveSubtitleSniffer? = null

    // 从当前电影真实 ASS 轨道采样的底部主/次样式与顶部注释样式（供 ASS 实时预览借鉴）
    @Volatile private var sampledAssCnColor: Int? = null
    @Volatile private var sampledAssCnScale: Float = 1.0f
    @Volatile private var sampledAssEnColor: Int? = null
    @Volatile private var sampledAssEnScale: Float = 0.72f
    @Volatile private var sampledAssTopColor: Int? = null
    @Volatile private var sampledAssTopScale: Float = 0.85f
    @Volatile private var hasSampledAssBottom: Boolean = false
    @Volatile private var hasSampledAssTop: Boolean = false

    var delayMs: Long = 0L
        private set
    private var loadingNote: String = ""
    private val loadGen = AtomicInteger(0)

    init {
        overlay.refreshCustomFonts()
        resetForNewMedia()
    }

    private fun currentVideoKey(): String {
        return try {
            val path = host.currentFilePath()
            if (path.isBlank()) "" else AppStore.videoKeyOf(host.currentShortcut(), path)
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resetSampledAssStyle() {
        sampledAssCnColor = null
        sampledAssCnScale = 1.0f
        sampledAssEnColor = null
        sampledAssEnScale = 0.72f
        sampledAssTopColor = null
        sampledAssTopScale = 0.85f
        hasSampledAssBottom = false
        hasSampledAssTop = false
    }

    private fun sampleAssStyleFromCues(cues: List<SubtitleCue>) {
        if (cues.isEmpty()) return
        if (hasSampledAssBottom && hasSampledAssTop && sampledAssEnColor != null) return
        var scanned = 0
        for (cue in cues) {
            if (!cue.isAss) continue
            if (++scanned > 240) break
            if (cue.alignTop) {
                if (!hasSampledAssTop) {
                    val sp = cue.lines.asSequence()
                        .flatMap { it.spans.asSequence() }
                        .firstOrNull { it.text.isNotBlank() }
                    if (sp != null) {
                        sampledAssTopColor = sp.colorOverride ?: 0xFF80DEEA.toInt()
                        sampledAssTopScale = sp.relativeScale.coerceIn(0.55f, 1.45f)
                        hasSampledAssTop = true
                    }
                }
            } else {
                for (line in cue.lines) {
                    val sp = line.spans.firstOrNull { it.text.isNotBlank() && it.colorOverride != null }
                        ?: line.spans.firstOrNull { it.text.isNotBlank() }
                        ?: continue
                    if (line.role == SubtitleLineRole.EN) {
                        if (sampledAssEnColor == null || sp.colorOverride != null) {
                            sampledAssEnColor = sp.colorOverride ?: 0xFFFFE082.toInt()
                            sampledAssEnScale = sp.relativeScale.coerceIn(0.50f, 1.30f)
                        }
                    } else if (!hasSampledAssBottom || (sampledAssCnColor == null && sp.colorOverride != null)) {
                        sampledAssCnColor = sp.colorOverride ?: 0xFFFFFFFF.toInt()
                        sampledAssCnScale = sp.relativeScale.coerceIn(0.65f, 1.45f)
                        hasSampledAssBottom = true
                    }
                }
            }
            if (hasSampledAssBottom && hasSampledAssTop && sampledAssEnColor != null) break
        }
    }

    fun refreshFonts() {
        overlay.refreshCustomFonts()
        host.onRenderSubtitlesRequested()
    }

    fun resetForNewMedia() {
        loadGen.incrementAndGet()
        externalEntries = emptyList()
        val offOpt = SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF)
        options.clear()
        options.add(offOpt)
        activeOption = offOpt
        userManuallyPicked = false
        staticCues = emptyList()
        staticCuesIsBilingual = false
        liveSniffer = null
        resetSampledAssStyle()
        delayMs = 0L
        loadingNote = ""

        // 加载本影片独立保存的字幕设置（首次播放则沿用最新全局默认）
        settings = AppStore.getSubtitleSettingsForVideo(context, currentVideoKey())
        overlay.updateSettings(settings)
        overlay.updateCues(emptyList(), false)
        host.onSubtitleTrackButtonText(I18n.t("字幕选择", "Subtitles"))
        host.onSubtitleSyncButtonText(syncButtonLabel())
        host.onSubtitleStyleContextChanged()
    }

    fun snapshotCurrentMovieSettings() {
        val key = currentVideoKey()
        if (key.isNotBlank()) {
            AppStore.snapshotSubtitleSettingsIfAbsent(context, key, settings)
        }
    }

    fun cancelPendingLoads() {
        loadGen.incrementAndGet()
        liveSniffer = null
    }

    fun onExternalSubtitlesScanned(subs: List<MediaEntry>) {
        externalEntries = subs
        rebuildOptionsAndAutoSelect(host.currentFileName(), host.currentHeaderInfo(), host.isRemoteSource())
    }

    fun rebuildOptionsAndAutoSelect(
        fileName: String,
        headerInfo: MediaHeaderInfo,
        isRemoteSource: Boolean
    ) {
        val list = mutableListOf<SubtitleTrackOption>()
        list.add(SubtitleTrackOption("off", I18n.t("关闭字幕", "Subtitles Off"), SubtitleSourceKind.OFF))

        val videoBase = MediaFormats.baseNameOf(fileName).lowercase(Locale.ROOT)
        val matchedExternals = externalEntries.filter {
            val sb = MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT)
            sb == videoBase || sb.startsWith("$videoBase.")
        }
        val otherExternals = externalEntries.filterNot { it in matchedExternals }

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

        options.clear()
        options.addAll(list)

        if (!userManuallyPicked) {
            val bestExt = list.firstOrNull { it.kind == SubtitleSourceKind.EXTERNAL && it.label.startsWith(extPrefix) }
            val bestEmb = pickPreferredEmbedded(list)
            val candidate = bestExt ?: bestEmb
            if (candidate != null && candidate.id != activeOption.id) {
                val alreadyHasMatchedExt = activeOption.kind == SubtitleSourceKind.EXTERNAL &&
                    activeOption.label.startsWith(extPrefix)
                if (!alreadyHasMatchedExt) {
                    selectOption(candidate, manual = false)
                    host.onSubtitleTrackListChanged()
                    return
                }
            }
        }
        host.onSubtitleTrackButtonText(trackButtonLabel())
        host.onSubtitleTrackListChanged()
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

    fun selectOption(option: SubtitleTrackOption, manual: Boolean) {
        if (manual) userManuallyPicked = true
        if (option.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED) {
            Toast.makeText(
                context,
                I18n.t(
                    "该轨道为 PGS/VobSub 图形字幕，暂不支持文字自绘，请改选文本或外挂字幕。",
                    "Graphic subtitles (PGS/VobSub) are not supported yet. Please pick a text or external subtitle."
                ),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        activeOption = option
        loadingNote = ""
        resetSampledAssStyle()
        val gen = loadGen.incrementAndGet()
        host.onSubtitleTrackButtonText(trackButtonLabel())
        host.onSubtitleStyleContextChanged()

        when (option.kind) {
            SubtitleSourceKind.OFF -> {
                staticCues = emptyList()
                staticCuesIsBilingual = false
                overlay.updateCues(emptyList(), false)
            }
            SubtitleSourceKind.EXTERNAL -> {
                staticCues = emptyList()
                staticCuesIsBilingual = false
                loadingNote = I18n.t("加载外挂字幕...", "Loading subtitle...")
                val path = option.externalPath
                val name = option.externalName
                val shortcut = host.currentShortcut()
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
                        if (loadGen.get() == gen) {
                            staticCues = cues
                            staticCuesIsBilingual = bilingual
                            if (ext == "ass" || ext == "ssa") {
                                sampleAssStyleFromCues(cues)
                            }
                            uiHandler.post {
                                if (loadGen.get() != gen) return@post
                                loadingNote = ""
                                host.onSubtitleTrackButtonText(trackButtonLabel())
                                if (manual) {
                                    host.showAlert(I18n.t("已加载外挂字幕（${cues.size} 条）", "Loaded external subtitle (${cues.size} cues)"))
                                }
                                host.onRenderSubtitlesRequested()
                            }
                        }
                    } catch (e: Throwable) {
                        if (loadGen.get() == gen) {
                            uiHandler.post {
                                if (loadGen.get() != gen) return@post
                                loadingNote = I18n.t("加载失败", "Failed")
                                Toast.makeText(
                                    context,
                                    I18n.t(
                                        "读取外挂字幕失败：${e.message ?: e.javaClass.simpleName}",
                                        "Failed to load subtitle: ${e.message ?: e.javaClass.simpleName}"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_LOCAL -> {
                val track = option.embeddedTrack ?: return
                staticCues = emptyList()
                staticCuesIsBilingual = false
                loadingNote = I18n.t("高速提取内嵌字幕...", "Extracting embedded subtitle...")
                val curPath = host.currentFilePath()
                val curName = host.currentFileName()
                val curHeader = host.currentHeaderInfo()
                val shortcut = host.currentShortcut()
                Thread {
                    try {
                        val isMp4 = MediaFormats.extOf(curName) in setOf("mp4", "m4v", "mov")
                        val cues = if (isMp4) {
                            val src = MediaSourceFactory.create(shortcut)
                            LocalSubtitleExtractor.extractMp4Track(src, curPath, track.trackNumber)
                        } else {
                            LocalSubtitleExtractor.extractLocalMkvTrack(
                                context = context.applicationContext,
                                filePath = curPath,
                                headerInfo = curHeader,
                                targetTrack = track,
                                isCancelled = { loadGen.get() != gen || host.isFinishing() }
                            )
                        }
                        val bilingual = SubtitleTextHelper.isBilingualCues(cues)
                        if (loadGen.get() == gen) {
                            staticCues = cues
                            staticCuesIsBilingual = bilingual
                            if (isCurrentSubtitleAss()) {
                                sampleAssStyleFromCues(cues)
                            }
                            uiHandler.post {
                                if (loadGen.get() != gen) return@post
                                loadingNote = ""
                                host.onSubtitleTrackButtonText(trackButtonLabel())
                                if (cues.isNotEmpty()) {
                                    host.showAlert(I18n.t("内嵌字幕提取完成（${cues.size} 条）", "Extracted embedded subtitle (${cues.size} cues)"))
                                }
                                host.onRenderSubtitlesRequested()
                            }
                        }
                    } catch (e: Throwable) {
                        if (loadGen.get() == gen) {
                            uiHandler.post {
                                if (loadGen.get() != gen) return@post
                                loadingNote = I18n.t("提取失败", "Failed")
                                Toast.makeText(
                                    context,
                                    I18n.t(
                                        "提取内嵌字幕失败：${e.message ?: e.javaClass.simpleName}",
                                        "Failed to extract subtitle: ${e.message ?: e.javaClass.simpleName}"
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                }.start()
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                staticCues = emptyList()
                staticCuesIsBilingual = false
                if (manual) {
                    host.showAlert(I18n.t("已切换流式内嵌字幕（随缓冲实时提取）", "Live embedded subtitle enabled"))
                }
                host.onRenderSubtitlesRequested()
            }
            SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> Unit
        }
    }

    fun isCurrentSubtitleAss(): Boolean {
        return when (activeOption.kind) {
            SubtitleSourceKind.EXTERNAL -> {
                val ext = MediaFormats.extOf(activeOption.externalName)
                ext == "ass" || ext == "ssa"
            }
            SubtitleSourceKind.EMBEDDED_LOCAL, SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val codec = activeOption.embeddedTrack?.codec ?: ""
                codec.equals("ASS", ignoreCase = true) || codec.equals("SSA", ignoreCase = true)
            }
            else -> false
        }
    }

    fun activeSubtitleFormat(): ActiveSubtitleFormat {
        return when (activeOption.kind) {
            SubtitleSourceKind.OFF, SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED -> ActiveSubtitleFormat.NONE
            else -> if (isCurrentSubtitleAss()) ActiveSubtitleFormat.ASS else ActiveSubtitleFormat.SRT
        }
    }

    fun updateSettings(updated: SubtitleSettings) {
        settings = updated
        overlay.updateSettings(updated)
        AppStore.saveSubtitleSettingsForVideo(context, currentVideoKey(), updated, updateGlobal = true)
    }

    fun resetAssDefaults() {
        updateSettings(settings.resetAssDefaults())
    }

    fun resetSrtPrimaryDefaults() {
        SubtitleFontManager.resetCnSelection(context)
        updateSettings(settings.resetSrtPrimaryDefaults())
        refreshFonts()
    }

    fun resetSrtSecondaryDefaults() {
        SubtitleFontManager.resetEnSelection(context)
        updateSettings(settings.resetSrtSecondaryDefaults())
        refreshFonts()
    }

    fun restoreDelayMs(savedDelayMs: Long) {
        delayMs = savedDelayMs
        host.onSubtitleSyncButtonText(syncButtonLabel())
    }

    fun stepSyncBy(deltaMs: Long) {
        delayMs = (delayMs + deltaMs).coerceIn(-180_000L, 180_000L)
        host.onSubtitleSyncButtonText(syncButtonLabel())
        host.onRenderSubtitlesRequested()
        host.onTelemetryDirty()
    }

    fun resetSyncOffset() {
        delayMs = 0L
        host.onSubtitleSyncButtonText(syncButtonLabel())
        host.onRenderSubtitlesRequested()
        host.onTelemetryDirty()
    }

    fun formatSyncLabel(ms: Long): String {
        val absSec = kotlin.math.abs(ms) / 1000.0
        return when {
            ms > 0L -> String.format(Locale.US, I18n.t("字幕推迟 %.1fs", "Delay +%.1fs"), absSec)
            ms < 0L -> String.format(Locale.US, I18n.t("字幕提前 %.1fs", "Advance -%.1fs"), absSec)
            else -> I18n.t("正常 0.0s", "Sync 0.0s")
        }
    }

    fun syncButtonLabel(): String {
        return if (delayMs == 0L) {
            I18n.t("字幕同步", "Sub Sync")
        } else {
            val absSec = kotlin.math.abs(delayMs) / 1000.0
            if (delayMs < 0L) {
                String.format(Locale.US, I18n.t("同步:提前%.1fs", "Sync:-%.1fs"), absSec)
            } else {
                String.format(Locale.US, I18n.t("同步:推迟%.1fs", "Sync:+%.1fs"), absSec)
            }
        }
    }

    fun trackButtonLabel(): String {
        val textAvailCount = options.count {
            it.kind != SubtitleSourceKind.OFF && it.kind != SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        val graphicCount = options.count {
            it.kind == SubtitleSourceKind.EMBEDDED_GRAPHIC_UNSUPPORTED
        }
        return when {
            activeOption.kind == SubtitleSourceKind.OFF -> when {
                textAvailCount > 0 -> I18n.t("字幕选择(关/$textAvailCount)", "Sub(Off/$textAvailCount)")
                graphicCount > 0 -> I18n.t("字幕(仅图形$graphicCount)", "Sub(Graphic $graphicCount)")
                else -> I18n.t("字幕选择(无)", "Sub(None)")
            }
            loadingNote.isNotBlank() -> I18n.t("字幕(提取中)", "Sub(Loading)")
            else -> I18n.t("字幕选择($textAvailCount)", "Sub($textAvailCount)")
        }
    }

    fun renderNow(previewMode: StylePreviewMode = StylePreviewMode.NONE) {
        val fmt = activeSubtitleFormat()

        if (fmt == ActiveSubtitleFormat.NONE) {
            when (previewMode) {
                StylePreviewMode.ASS -> overlay.updateCues(buildAssPreviewCues(isCrossFormat = true, isSubOff = true), isBilingualTrack = true)
                StylePreviewMode.SRT -> overlay.updateCues(buildSrtPreviewCues(crossFormatReason = SrtPreviewReason.SUB_OFF), isBilingualTrack = true)
                StylePreviewMode.NONE -> overlay.updateCues(emptyList(), isBilingualTrack = false)
            }
            return
        }

        val queryMs = host.currentPositionMs() - delayMs
        var isBilingual = false
        val active: List<SubtitleCue> = when (activeOption.kind) {
            SubtitleSourceKind.EXTERNAL, SubtitleSourceKind.EMBEDDED_LOCAL -> {
                isBilingual = staticCuesIsBilingual
                queryStaticCues(staticCues, queryMs)
            }
            SubtitleSourceKind.EMBEDDED_SMB_LIVE -> {
                val tn = activeOption.embeddedTrack?.trackNumber ?: -1
                if (tn > 0) {
                    isBilingual = liveSniffer?.isBilingualTrack(tn) ?: false
                    liveSniffer?.queryActiveCues(tn, queryMs).orEmpty()
                } else emptyList()
            }
            else -> emptyList()
        }

        // 流式内嵌 ASS 字幕随播随采样真实配色与比例
        if (fmt == ActiveSubtitleFormat.ASS && active.isNotEmpty()) {
            sampleAssStyleFromCues(active)
        }

        when (previewMode) {
            StylePreviewMode.NONE -> {
                overlay.updateCues(active, isBilingualTrack = isBilingual)
            }
            StylePreviewMode.ASS -> {
                if (fmt == ActiveSubtitleFormat.ASS) {
                    if (active.isNotEmpty()) {
                        overlay.updateCues(active, isBilingualTrack = isBilingual)
                    } else {
                        overlay.updateCues(buildAssPreviewCues(isCrossFormat = false, isSubOff = false), isBilingualTrack = true)
                    }
                } else {
                    // 当前正在播 SRT 时打开 ASS 样式：强制展示 ASS 预览并明确提示仅供参考
                    overlay.updateCues(buildAssPreviewCues(isCrossFormat = true, isSubOff = false), isBilingualTrack = true)
                }
            }
            StylePreviewMode.SRT -> {
                if (fmt == ActiveSubtitleFormat.ASS && settings.assOverrideMode == AssOverrideMode.PRESERVE_ALL) {
                    // 当前是 ASS 保留原样式，改 SRT 样式不会作用于当前画面：强制展示 SRT 参考预览
                    overlay.updateCues(buildSrtPreviewCues(crossFormatReason = SrtPreviewReason.ASS_ORIGINAL), isBilingualTrack = true)
                } else if (active.isNotEmpty()) {
                    overlay.updateCues(active, isBilingualTrack = isBilingual)
                } else {
                    overlay.updateCues(buildSrtPreviewCues(crossFormatReason = SrtPreviewReason.NORMAL), isBilingualTrack = true)
                }
            }
        }
    }

    private enum class SrtPreviewReason {
        NORMAL,
        ASS_ORIGINAL,
        SUB_OFF
    }

    private fun buildAssPreviewCues(isCrossFormat: Boolean, isSubOff: Boolean): List<SubtitleCue> {
        val cnColor = if (!isCrossFormat && hasSampledAssBottom) sampledAssCnColor ?: 0xFFFFFFFF.toInt() else 0xFFFFFFFF.toInt()
        val cnScale = if (!isCrossFormat && hasSampledAssBottom) sampledAssCnScale else 1.0f
        val enColor = if (!isCrossFormat && sampledAssEnColor != null) sampledAssEnColor else 0xFFFFE082.toInt()
        val enScale = if (!isCrossFormat && sampledAssEnColor != null) sampledAssEnScale else 0.72f
        val topColor = if (!isCrossFormat && hasSampledAssTop) sampledAssTopColor ?: 0xFF80DEEA.toInt() else 0xFF80DEEA.toInt()
        val topScale = if (!isCrossFormat && hasSampledAssTop) sampledAssTopScale else 0.85f

        val cnText = when {
            isSubOff -> I18n.t("♪ ASS 样式预览（当前已关闭字幕，仅供参考）", "♪ ASS Preview (Subtitles Off · Reference Only)")
            isCrossFormat -> I18n.t("♪ ASS 样式预览（当前非ASS字幕，仅供参考）", "♪ ASS Preview (Not an ASS Track · Reference Only)")
            else -> I18n.t("♪ ASS 实时字幕预览（当前 ASS 样式）", "♪ ASS Live Preview (Current ASS Style)")
        }
        val enText = when {
            isSubOff -> "ASS Preview Only · Subtitles Off"
            isCrossFormat -> "ASS Preview Only · Current Track Is Not ASS"
            else -> "Real-time ASS Bilingual Subtitle Preview"
        }

        val cues = mutableListOf(
            SubtitleCue(
                startMs = 0L,
                endMs = Long.MAX_VALUE,
                lines = listOf(
                    SubtitleLine(listOf(SubtitleSpan(cnText, cnColor, cnScale)), SubtitleLineRole.CN),
                    SubtitleLine(listOf(SubtitleSpan(enText, enColor, enScale)), SubtitleLineRole.EN)
                ),
                alignTop = false,
                isAss = true
            )
        )

        if (settings.assOverrideMode != AssOverrideMode.OVERRIDE_ALL) {
            val topText = when {
                isSubOff -> I18n.t("顶部 ASS 注释预览（当前已关闭字幕，仅供参考）", "Top ASS Sign Preview (Subtitles Off)")
                isCrossFormat -> I18n.t("顶部 ASS 注释预览（当前非ASS字幕，仅供参考）", "Top ASS Sign Preview (Not ASS · Reference)")
                else -> I18n.t("顶部 ASS 注释 / 特效预览", "Top ASS Sign / Note Preview")
            }
            cues.add(
                SubtitleCue(
                    startMs = 0L,
                    endMs = Long.MAX_VALUE,
                    lines = listOf(
                        SubtitleLine(listOf(SubtitleSpan(topText, topColor, topScale)), SubtitleLineRole.CN)
                    ),
                    alignTop = true,
                    isAss = true
                )
            )
        }
        return cues
    }

    private fun buildSrtPreviewCues(crossFormatReason: SrtPreviewReason): List<SubtitleCue> {
        val cnText = when (crossFormatReason) {
            SrtPreviewReason.NORMAL -> I18n.t("♪ 实时字幕预览（主字幕样式）", "♪ Real-time Primary Subtitle Preview")
            SrtPreviewReason.ASS_ORIGINAL -> I18n.t(
                "♪ SRT 样式预览（当前为ASS原样式，仅供参考）",
                "♪ SRT Preview (Current ASS Original · Reference Only)"
            )
            SrtPreviewReason.SUB_OFF -> I18n.t(
                "♪ SRT 样式预览（当前已关闭字幕，仅供参考）",
                "♪ SRT Preview (Subtitles Off · Reference Only)"
            )
        }
        val enText = when (crossFormatReason) {
            SrtPreviewReason.NORMAL -> "Real-time Secondary Subtitle Preview"
            SrtPreviewReason.ASS_ORIGINAL -> "SRT Preview Only · Switch ASS Mode to SRT to Apply"
            SrtPreviewReason.SUB_OFF -> "SRT Preview Only · Subtitles Off"
        }

        return listOf(
            SubtitleCue(
                startMs = 0L,
                endMs = Long.MAX_VALUE,
                lines = listOf(
                    SubtitleLine(listOf(SubtitleSpan(cnText, null, 1.0f)), SubtitleLineRole.CN),
                    SubtitleLine(listOf(SubtitleSpan(enText, null, 1.0f)), SubtitleLineRole.EN)
                ),
                alignTop = false,
                isAss = false
            )
        )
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
}
