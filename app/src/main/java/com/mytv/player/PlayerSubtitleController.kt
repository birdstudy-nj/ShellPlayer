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

    var delayMs: Long = 0L
        private set
    private var loadingNote: String = ""
    private val loadGen = AtomicInteger(0)

    init {
        overlay.updateSettings(settings)
        overlay.refreshCustomFonts()
        resetForNewMedia()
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
        delayMs = 0L
        loadingNote = ""
        overlay.updateCues(emptyList(), false)
        host.onSubtitleTrackButtonText(I18n.t("字幕选择", "Subtitles"))
        host.onSubtitleSyncButtonText(syncButtonLabel())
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

    fun updateSettings(updated: SubtitleSettings) {
        settings = updated
        overlay.updateSettings(updated)
        AppStore.saveSubtitleSettings(context, updated)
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

    fun renderNow(allowPreview: Boolean, focusingAssScale: Boolean) {
        if (activeOption.kind == SubtitleSourceKind.OFF) {
            if (allowPreview) {
                overlay.updateCues(buildPreviewCues(focusingAssScale), isBilingualTrack = true)
            } else {
                overlay.updateCues(emptyList(), isBilingualTrack = false)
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

        if (active.isEmpty() && allowPreview) {
            overlay.updateCues(buildPreviewCues(focusingAssScale), isBilingualTrack = true)
        } else {
            overlay.updateCues(active, isBilingualTrack = isBilingual)
        }
    }

    private fun buildPreviewCues(focusingAssScale: Boolean): List<SubtitleCue> {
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

        if (focusingAssScale && settings.assOverrideMode == AssOverrideMode.OVERRIDE_BOTTOM) {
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
