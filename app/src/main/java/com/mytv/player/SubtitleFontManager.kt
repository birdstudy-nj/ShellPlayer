package com.mytv.player

import android.content.Context
import android.graphics.Typeface
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class CustomFontInfo(
    val fileName: String,
    val displayName: String,
    val sizeBytes: Long
)

data class FontChoice(
    val id: String,
    val label: String
)

data class FontInstallResult(
    val success: Boolean,
    val fileName: String = "",
    val message: String
)

object SubtitleFontManager {

    const val FONT_SYSTEM = ""
    const val FONT_FOLLOW_CN = "__FOLLOW_CN__"
    const val FONT_SYS_SERIF = "__SYS_SERIF__"
    const val FONT_SYS_CONDENSED = "__SYS_CONDENSED__"
    const val FONT_SYS_MONO = "__SYS_MONO__"
    const val SYS_FILE_PREFIX = "__SYSFILE__:"

    const val MAX_FONT_BYTES = 50L * 1024L * 1024L

    private const val PREFS_NAME = "shell_subtitle_fonts"
    private const val KEY_CN_FONT = "cn_font"
    private const val KEY_EN_FONT = "en_font"

    private val sansNormal: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val sansBold: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val serifNormal: Typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
    private val serifBold: Typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
    private val condensedNormal: Typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
    private val condensedBold: Typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    private val monoNormal: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    private val monoBold: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)

    private val typefaceCache = ConcurrentHashMap<String, Pair<Typeface, Typeface>>()

    private data class ScannedSysFont(
        val id: String,
        val zhName: String,
        val enName: String,
        val recognized: Boolean,
        val sortKey: String
    )

    @Volatile private var cachedSysCnFonts: List<ScannedSysFont>? = null
    @Volatile private var cachedSysEnFonts: List<ScannedSysFont>? = null

    private fun fontsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "subtitle_fonts")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isSupportedFontExt(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "ttf" || ext == "otf" || ext == "ttc"
    }

    fun listFonts(context: Context): List<CustomFontInfo> {
        val dir = fontsDir(context)
        val files = dir.listFiles() ?: return emptyList()
        return files
            .filter { it.isFile && !it.name.startsWith(".") && isSupportedFontExt(it.name) }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .map {
                CustomFontInfo(
                    fileName = it.name,
                    displayName = displayNameOf(it.name),
                    sizeBytes = it.length()
                )
            }
    }

    fun displayNameOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot > 0) fileName.substring(0, dot) else fileName
    }

    private fun isBuiltinFontId(id: String): Boolean {
        return id == FONT_SYSTEM ||
            id == FONT_SYS_SERIF ||
            id == FONT_SYS_CONDENSED ||
            id == FONT_SYS_MONO
    }

    private fun isValidFontId(context: Context, id: String, allowFollowCn: Boolean): Boolean {
        if (allowFollowCn && id == FONT_FOLLOW_CN) return true
        if (isBuiltinFontId(id)) return true
        if (id.startsWith(SYS_FILE_PREFIX)) {
            val path = id.removePrefix(SYS_FILE_PREFIX)
            return path.isNotBlank() && File(path).isFile
        }
        return File(fontsDir(context), id).isFile
    }

    fun getSelectedCnFontId(context: Context): String {
        val saved = prefs(context).getString(KEY_CN_FONT, FONT_SYSTEM).orEmpty()
        return if (isValidFontId(context, saved, allowFollowCn = false)) saved else FONT_SYSTEM
    }

    fun getSelectedEnFontId(context: Context): String {
        val saved = prefs(context).getString(KEY_EN_FONT, FONT_FOLLOW_CN) ?: FONT_FOLLOW_CN
        return if (isValidFontId(context, saved, allowFollowCn = true)) saved else FONT_FOLLOW_CN
    }

    fun setSelectedCnFontId(context: Context, fontId: String) {
        prefs(context).edit().putString(KEY_CN_FONT, fontId).apply()
    }

    fun setSelectedEnFontId(context: Context, fontId: String) {
        prefs(context).edit().putString(KEY_EN_FONT, fontId).apply()
    }

    fun resetSelection(context: Context) {
        prefs(context).edit()
            .putString(KEY_CN_FONT, FONT_SYSTEM)
            .putString(KEY_EN_FONT, FONT_FOLLOW_CN)
            .apply()
    }

    /**
     * 中文可选字体顺序：已上传/导入自定义字体 -> 系统默认(黑体/衬线/窄体/等宽) -> 其他已识别/未识别系统中文字体
     */
    fun getCnFontChoices(context: Context): List<FontChoice> {
        val list = mutableListOf<FontChoice>()
        listFonts(context).forEach { f ->
            list.add(FontChoice(f.fileName, f.displayName))
        }
        list.add(FontChoice(FONT_SYSTEM, I18n.t("黑体 (系统默认)", "Sans-Serif (Default)")))
        list.add(FontChoice(FONT_SYS_SERIF, I18n.t("衬线 (宋体)", "Serif")))
        list.add(FontChoice(FONT_SYS_CONDENSED, I18n.t("窄体", "Condensed")))
        list.add(FontChoice(FONT_SYS_MONO, I18n.t("等宽", "Monospace")))
        getScannedSystemFonts(forChinese = true).forEach { sf ->
            list.add(FontChoice(sf.id, I18n.t(sf.zhName, sf.enName)))
        }
        return list
    }

    /**
     * 英文可选字体顺序：跟随中文 -> 已上传/导入自定义字体 -> 系统默认(黑体/衬线/窄体/等宽) -> 其他系统拉丁字体
     */
    fun getEnFontChoices(context: Context): List<FontChoice> {
        val list = mutableListOf<FontChoice>()
        list.add(FontChoice(FONT_FOLLOW_CN, I18n.t("跟随中文", "Follow CN")))
        listFonts(context).forEach { f ->
            list.add(FontChoice(f.fileName, f.displayName))
        }
        list.add(FontChoice(FONT_SYSTEM, I18n.t("黑体 (系统默认)", "Sans-Serif (Default)")))
        list.add(FontChoice(FONT_SYS_SERIF, I18n.t("衬线", "Serif")))
        list.add(FontChoice(FONT_SYS_CONDENSED, I18n.t("窄体", "Condensed")))
        list.add(FontChoice(FONT_SYS_MONO, I18n.t("等宽", "Monospace")))
        getScannedSystemFonts(forChinese = false).forEach { sf ->
            list.add(FontChoice(sf.id, I18n.t(sf.zhName, sf.enName)))
        }
        return list
    }

    fun labelForSelection(context: Context, isEnglish: Boolean): String {
        val id = if (isEnglish) getSelectedEnFontId(context) else getSelectedCnFontId(context)
        return labelForId(id, isEnglish)
    }

    fun labelForId(id: String, isEnglish: Boolean = false): String {
        return when (id) {
            FONT_FOLLOW_CN -> I18n.t("跟随中文", "Follow CN")
            FONT_SYSTEM -> I18n.t("黑体 (系统默认)", "Sans-Serif (Default)")
            FONT_SYS_SERIF -> if (isEnglish) I18n.t("衬线", "Serif") else I18n.t("衬线 (宋体)", "Serif")
            FONT_SYS_CONDENSED -> I18n.t("窄体", "Condensed")
            FONT_SYS_MONO -> I18n.t("等宽", "Monospace")
            else -> {
                if (id.startsWith(SYS_FILE_PREFIX)) {
                    val path = id.removePrefix(SYS_FILE_PREFIX)
                    val fileName = File(path).name
                    val (zh, en, _) = friendlySystemFontName(fileName)
                    I18n.t(zh, en)
                } else {
                    displayNameOf(id)
                }
            }
        }
    }

    fun resolveTypefaces(context: Context, isEnglish: Boolean): Pair<Typeface, Typeface> {
        val rawId = if (isEnglish) {
            val en = getSelectedEnFontId(context)
            if (en == FONT_FOLLOW_CN) getSelectedCnFontId(context) else en
        } else {
            getSelectedCnFontId(context)
        }

        return when (rawId) {
            FONT_SYSTEM -> sansNormal to sansBold
            FONT_SYS_SERIF -> serifNormal to serifBold
            FONT_SYS_CONDENSED -> condensedNormal to condensedBold
            FONT_SYS_MONO -> monoNormal to monoBold
            else -> {
                val file = if (rawId.startsWith(SYS_FILE_PREFIX)) {
                    File(rawId.removePrefix(SYS_FILE_PREFIX))
                } else {
                    File(fontsDir(context), rawId)
                }
                if (!file.isFile) return sansNormal to sansBold
                val cacheKey = "${file.absolutePath}_${file.length()}_${file.lastModified()}"
                typefaceCache[cacheKey]?.let { return it }
                try {
                    val base = Typeface.createFromFile(file)
                    val bold = Typeface.create(base, Typeface.BOLD)
                    val pair = base to bold
                    typefaceCache[cacheKey] = pair
                    pair
                } catch (_: Throwable) {
                    sansNormal to sansBold
                }
            }
        }
    }

    // ==================== 统一字体安装与删除（手机上传 + 本地/U盘/网络导入共用） ====================

    fun installFontFromStream(
        context: Context,
        rawName: String,
        contentLength: Long,
        input: InputStream,
        autoApplyToCn: Boolean = true
    ): FontInstallResult {
        val cleanName = sanitizeFileName(rawName)
            ?: return FontInstallResult(
                false,
                message = I18n.t("仅支持 .ttf / .otf / .ttc 字体文件", "Only .ttf / .otf / .ttc fonts are supported")
            )
        if (contentLength <= 0L || contentLength > MAX_FONT_BYTES) {
            return FontInstallResult(
                false,
                message = I18n.t("字体文件大小异常（最大支持 50MB）", "Invalid file size (max 50MB)")
            )
        }

        val dir = fontsDir(context)
        val tmpFile = File(dir, ".tmp_${System.currentTimeMillis()}_$cleanName")
        return try {
            FileOutputStream(tmpFile).use { fos ->
                val buf = ByteArray(32 * 1024)
                var remaining = contentLength
                while (remaining > 0L) {
                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    fos.write(buf, 0, n)
                    remaining -= n
                }
                fos.flush()
            }
            if (tmpFile.length() != contentLength) {
                tmpFile.delete()
                return FontInstallResult(
                    false,
                    message = I18n.t("文件传输不完整，请重试", "Incomplete upload, please retry")
                )
            }
            finalizeInstalledFont(context, tmpFile, cleanName, autoApplyToCn)
        } catch (e: Throwable) {
            tmpFile.delete()
            FontInstallResult(
                false,
                message = I18n.t("保存失败：${e.message ?: e.javaClass.simpleName}", "Save failed: ${e.message ?: e.javaClass.simpleName}")
            )
        }
    }

    fun installFontFromMediaSource(
        context: Context,
        source: MediaSource,
        remotePath: String,
        rawName: String,
        knownLength: Long = -1L,
        autoApplyToCn: Boolean = true
    ): FontInstallResult {
        val cleanName = sanitizeFileName(rawName)
            ?: return FontInstallResult(
                false,
                message = I18n.t("仅支持 .ttf / .otf / .ttc 字体文件", "Only .ttf / .otf / .ttc fonts are supported")
            )
        if (knownLength > MAX_FONT_BYTES) {
            return FontInstallResult(
                false,
                message = I18n.t("字体文件超过 50MB 上限", "Font file exceeds 50MB limit")
            )
        }

        val dir = fontsDir(context)
        val tmpFile = File(dir, ".tmp_${System.currentTimeMillis()}_$cleanName")
        return try {
            val copied = source.copyFileTo(remotePath, tmpFile, MAX_FONT_BYTES, knownLength)
            if (copied < 12L) {
                tmpFile.delete()
                return FontInstallResult(
                    false,
                    message = I18n.t("读取字体文件失败或文件为空", "Failed to read font or file is empty")
                )
            }
            finalizeInstalledFont(context, tmpFile, cleanName, autoApplyToCn)
        } catch (e: Throwable) {
            tmpFile.delete()
            FontInstallResult(
                false,
                message = I18n.t("导入失败：${e.message ?: e.javaClass.simpleName}", "Import failed: ${e.message ?: e.javaClass.simpleName}")
            )
        }
    }

    private fun finalizeInstalledFont(
        context: Context,
        tmpFile: File,
        cleanName: String,
        autoApplyToCn: Boolean
    ): FontInstallResult {
        if (!hasValidFontHeader(tmpFile)) {
            tmpFile.delete()
            return FontInstallResult(
                false,
                message = I18n.t("不是有效的 .ttf / .otf / .ttc 字体文件", "Invalid .ttf / .otf / .ttc font header")
            )
        }
        val testTf = try {
            Typeface.createFromFile(tmpFile)
        } catch (_: Throwable) {
            null
        }
        if (testTf == null) {
            tmpFile.delete()
            return FontInstallResult(
                false,
                message = I18n.t("当前电视系统无法解析该字体文件", "This font cannot be loaded by TV system")
            )
        }

        val dest = File(fontsDir(context), cleanName)
        if (dest.exists()) dest.delete()
        if (!tmpFile.renameTo(dest)) {
            tmpFile.copyTo(dest, overwrite = true)
            tmpFile.delete()
        }
        val destAbs = dest.absolutePath
        typefaceCache.keys.filter { it.startsWith("${destAbs}_") }.forEach { typefaceCache.remove(it) }
        if (autoApplyToCn) {
            setSelectedCnFontId(context, cleanName)
        }
        return FontInstallResult(
            success = true,
            fileName = cleanName,
            message = I18n.t(
                "已安装并应用字体：${displayNameOf(cleanName)}",
                "Installed & applied font: ${displayNameOf(cleanName)}"
            )
        )
    }

    fun deleteFont(context: Context, fileName: String): Boolean {
        val clean = sanitizeFileName(fileName) ?: return false
        val file = File(fontsDir(context), clean)
        val abs = file.absolutePath
        val ok = if (file.isFile) file.delete() else false
        typefaceCache.keys.filter { it.startsWith("${abs}_") }.forEach { typefaceCache.remove(it) }
        if (getSelectedCnFontId(context) == clean) {
            setSelectedCnFontId(context, FONT_SYSTEM)
        }
        if (getSelectedEnFontId(context) == clean) {
            setSelectedEnFontId(context, FONT_FOLLOW_CN)
        }
        return ok
    }

    fun sanitizeFileName(raw: String): String? {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        if (base.isEmpty() || base.startsWith(".")) return null
        if (!isSupportedFontExt(base)) return null
        val cleaned = base.replace(Regex("""[<>:"/\\|?*\u0000-\u001F]"""), "_").take(80)
        return if (cleaned.isNotBlank() && isSupportedFontExt(cleaned)) cleaned else null
    }

    private fun hasValidFontHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 12L) return false
        val hdr = ByteArray(4)
        file.inputStream().use { if (it.read(hdr) < 4) return false }
        val b0 = hdr[0].toInt() and 0xFF
        val b1 = hdr[1].toInt() and 0xFF
        val b2 = hdr[2].toInt() and 0xFF
        val b3 = hdr[3].toInt() and 0xFF
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val tag = String(hdr, Charsets.US_ASCII)
        return isTtf || tag == "OTTO" || tag == "true" || tag == "ttcf"
    }

    // ==================== 系统字体扫描与真实字形(cmap)过滤 ====================

    private val NON_TEXT_KEYWORDS = listOf(
        "emoji", "symbol", "clock", "math", "braille", "music", "icon", "notdef", "lastresort", "color"
    )

    private val VARIANT_SKIP_REGEX = Regex(
        """(?:^|[-_])(bold|italic|oblique|bolditalic|thin|light|medium|black|heavy|semibold|demibold|extralight|ultralight|hairline|condensedbold)(?:$|[-_])""",
        RegexOption.IGNORE_CASE
    )

    private val PRESET_DUPLICATE_BASES = setOf(
        "roboto-regular", "roboto", "robotocondensed-regular", "robotocondensed",
        "droidsans", "droidsansmono", "robotomono-regular", "notoserif-regular", "droidserif-regular"
    )

    private val CJK_HINT_KEYWORDS = listOf(
        "cjk", "hans", "hant", "sc", "tc", "hk", "zh", "cn", "gb", "chinese",
        "fallback", "misans", "milan", "harmony", "fangzheng", "fz", "heiti", "song",
        "kai", "fangsong", "pingfang", "simhei", "simsun", "yahei", "wqy", "sourcehan",
        "oppo", "vivo", "huawei", "honor", "meizu", "flyme", "hyqihei", "hanyi"
    )

    private fun getScannedSystemFonts(forChinese: Boolean): List<ScannedSysFont> {
        if (forChinese) {
            cachedSysCnFonts?.let { return it }
        } else {
            cachedSysEnFonts?.let { return it }
        }

        val scanDirs = listOf("/system/fonts", "/product/fonts", "/system_ext/fonts")
        val seenPaths = HashSet<String>()
        val seenBases = HashSet<String>()
        val result = mutableListOf<ScannedSysFont>()

        for (dirPath in scanDirs) {
            val dir = File(dirPath)
            if (!dir.isDirectory || !dir.canRead()) continue
            val files = dir.listFiles() ?: continue
            for (f in files) {
                if (!f.isFile || !f.canRead() || !isSupportedFontExt(f.name)) continue
                val size = f.length()
                if (size < 20L * 1024L) continue
                val canonical = try { f.canonicalPath } catch (_: Exception) { f.absolutePath }
                if (!seenPaths.add(canonical)) continue

                val baseName = displayNameOf(f.name)
                val lowerBase = baseName.lowercase(Locale.ROOT)
                if (!seenBases.add(lowerBase)) continue
                if (lowerBase in PRESET_DUPLICATE_BASES) continue
                if (NON_TEXT_KEYWORDS.any { lowerBase.contains(it) }) continue
                if (VARIANT_SKIP_REGEX.containsMatchIn(lowerBase)) continue

                if (forChinese) {
                    // 纯小语种 Noto 字体直接跳过，避免无谓读取
                    if ((lowerBase.startsWith("notosans") || lowerBase.startsWith("notoserif")) &&
                        !CJK_HINT_KEYWORDS.any { lowerBase.contains(it) }
                    ) {
                        continue
                    }
                    // 中文字体文件通常至少 800KB 以上，再通过 SFNT cmap 实测是否真正包含「中」「国」字形
                    if (size < 800L * 1024L) continue
                    if (!fontFileContainsCodepoints(f, intArrayOf(0x4E2D, 0x56FD))) continue
                } else {
                    // 英文列表跳过非拉丁 Noto 小语种与 CJK 超大字体（中文字体在中文分组或跟随中文中已覆盖）
                    if ((lowerBase.startsWith("notosans") || lowerBase.startsWith("notoserif")) &&
                        !lowerBase.contains("latin") && !lowerBase.contains("display") && !lowerBase.contains("mono")
                    ) {
                        continue
                    }
                    if (size >= 3L * 1024L * 1024L && CJK_HINT_KEYWORDS.any { lowerBase.contains(it) }) {
                        continue
                    }
                    if (!fontFileContainsCodepoints(f, intArrayOf('A'.code, 'a'.code, 'g'.code))) continue
                }

                val (zhName, enName, recognized) = friendlySystemFontName(f.name)
                result.add(
                    ScannedSysFont(
                        id = SYS_FILE_PREFIX + canonical,
                        zhName = zhName,
                        enName = enName,
                        recognized = recognized,
                        sortKey = lowerBase
                    )
                )
            }
        }

        // 已识别的常见系统字体排前面，无法识别名称的排在后面
        val sorted = result.sortedWith(
            compareByDescending<ScannedSysFont> { it.recognized }.thenBy { it.sortKey }
        )
        if (forChinese) {
            cachedSysCnFonts = sorted
        } else {
            cachedSysEnFonts = sorted
        }
        return sorted
    }

    private fun friendlySystemFontName(fileName: String): Triple<String, String, Boolean> {
        val base = displayNameOf(fileName)
        val low = base.lowercase(Locale.ROOT)
        return when {
            low.contains("notoserifcjk") || low.contains("sourcehanserif") ->
                Triple("思源宋体 (系统)", "Noto Serif CJK (Sys)", true)
            low.contains("notosanscjk") || low.contains("sourcehansans") ->
                Triple("思源黑体 (系统)", "Noto Sans CJK (Sys)", true)
            low.contains("misans") ->
                Triple("MiSans (系统)", "MiSans (Sys)", true)
            low.contains("milan") ->
                Triple("小米兰亭 (系统)", "MiLanPro (Sys)", true)
            low.contains("harmonyos") ->
                Triple("鸿蒙黑体 (系统)", "HarmonyOS Sans (Sys)", true)
            low.contains("opposans") ->
                Triple("OPPO Sans (系统)", "OPPO Sans (Sys)", true)
            low.contains("vivosans") ->
                Triple("vivo Sans (系统)", "vivo Sans (Sys)", true)
            low.contains("droidsansfallback") ->
                Triple("经典中文 (系统)", "Droid Fallback CN (Sys)", true)
            low.contains("fangsong") ->
                Triple("仿宋 (系统)", "FangSong (Sys)", true)
            low.contains("kai") ->
                Triple("楷体 (系统)", "KaiTi (Sys)", true)
            low.contains("song") || low.contains("simsun") ->
                Triple("宋体 (系统)", "SongTi (Sys)", true)
            low.contains("heiti") || low.contains("simhei") || low.contains("qihei") ->
                Triple("黑体 (系统)", "HeiTi (Sys)", true)
            low.contains("googlesans") || low.contains("productsans") ->
                Triple("Google Sans (系统)", "Google Sans (Sys)", true)
            low.contains("robotoslab") ->
                Triple("Roboto Slab (系统)", "Roboto Slab (Sys)", true)
            low.contains("dancingscript") ->
                Triple("Dancing Script (系统)", "Dancing Script (Sys)", true)
            low.contains("carroisgothic") ->
                Triple("Carrois Gothic (系统)", "Carrois Gothic (Sys)", true)
            low.contains("comingsoon") ->
                Triple("Coming Soon (系统)", "Coming Soon (Sys)", true)
            low.contains("cutive") ->
                Triple("Cutive Mono (系统)", "Cutive Mono (Sys)", true)
            else -> Triple("$base (系统)", "$base (Sys)", false)
        }
    }

    /**
     * 直接读取字体文件 SFNT cmap 表验证真实字形覆盖，避免 Android Paint 系统回退链造成的误判（兼容 API 19+）
     */
    private fun fontFileContainsCodepoints(file: File, codepoints: IntArray): Boolean {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 16L) return false
                val tagBytes = ByteArray(4)
                raf.readFully(tagBytes)
                val tag = String(tagBytes, Charsets.US_ASCII)
                if (tag == "ttcf") {
                    raf.skipBytes(4) // major/minor version
                    val numFonts = readUInt32(raf).coerceAtMost(12L).toInt()
                    if (numFonts <= 0) return false
                    val offsets = LongArray(numFonts) { readUInt32(raf) }
                    for (off in offsets) {
                        if (sfntHasCodepoints(raf, off, fileLen, codepoints)) return true
                    }
                    false
                } else {
                    sfntHasCodepoints(raf, 0L, fileLen, codepoints)
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun sfntHasCodepoints(
        raf: RandomAccessFile,
        sfntOffset: Long,
        fileLen: Long,
        codepoints: IntArray
    ): Boolean {
        if (sfntOffset < 0L || sfntOffset + 12L > fileLen) return false
        raf.seek(sfntOffset + 4L)
        val numTables = readUInt16(raf).coerceAtMost(64)
        raf.seek(sfntOffset + 12L)

        var cmapOffset = -1L
        val tagBuf = ByteArray(4)
        for (i in 0 until numTables) {
            if (raf.filePointer + 16L > fileLen) break
            raf.readFully(tagBuf)
            raf.skipBytes(4) // checksum
            val off = readUInt32(raf)
            raf.skipBytes(4) // length
            if (tagBuf[0] == 'c'.code.toByte() &&
                tagBuf[1] == 'm'.code.toByte() &&
                tagBuf[2] == 'a'.code.toByte() &&
                tagBuf[3] == 'p'.code.toByte()
            ) {
                cmapOffset = off
                break
            }
        }
        if (cmapOffset < 0L || cmapOffset + 4L > fileLen) return false

        raf.seek(cmapOffset + 2L)
        val numSubtables = readUInt16(raf).coerceAtMost(32)
        val subOffsets = mutableListOf<Long>()
        for (i in 0 until numSubtables) {
            if (raf.filePointer + 8L > fileLen) break
            val platformId = readUInt16(raf)
            val encodingId = readUInt16(raf)
            val relOff = readUInt32(raf)
            val isUnicode = (platformId == 3 && (encodingId == 10 || encodingId == 1)) ||
                (platformId == 0 && encodingId in 0..4)
            if (isUnicode) {
                subOffsets.add(cmapOffset + relOff)
            }
        }

        for (subPos in subOffsets) {
            if (subPos < 0L || subPos + 14L > fileLen) continue
            raf.seek(subPos)
            when (readUInt16(raf)) {
                4 -> {
                    raf.seek(subPos + 6L)
                    val segCountX2 = readUInt16(raf)
                    val segCount = segCountX2 / 2
                    if (segCount <= 0 || segCount > 8192) continue
                    val endPos = subPos + 14L
                    val startPos = endPos + segCountX2 + 2L
                    if (startPos + segCountX2 > fileLen) continue
                    val endBuf = ByteArray(segCountX2)
                    val startBuf = ByteArray(segCountX2)
                    raf.seek(endPos)
                    raf.readFully(endBuf)
                    raf.seek(startPos)
                    raf.readFully(startBuf)

                    val allFound = codepoints.all { cp ->
                        var hit = false
                        for (s in 0 until segCount) {
                            val idx = s * 2
                            val endCode = ((endBuf[idx].toInt() and 0xFF) shl 8) or (endBuf[idx + 1].toInt() and 0xFF)
                            val startCode = ((startBuf[idx].toInt() and 0xFF) shl 8) or (startBuf[idx + 1].toInt() and 0xFF)
                            if (endCode == 0xFFFF && startCode == 0xFFFF) continue
                            if (cp in startCode..endCode) {
                                hit = true
                                break
                            }
                        }
                        hit
                    }
                    if (allFound) return true
                }
                12 -> {
                    if (subPos + 16L > fileLen) continue
                    raf.seek(subPos + 12L)
                    val numGroups = readUInt32(raf).coerceAtMost(32768L).toInt()
                    if (numGroups <= 0) continue
                    val byteLen = numGroups * 12
                    if (subPos + 16L + byteLen > fileLen) continue
                    val gBuf = ByteArray(byteLen)
                    raf.readFully(gBuf)

                    val allFound = codepoints.all { cp ->
                        var hit = false
                        for (g in 0 until numGroups) {
                            val off = g * 12
                            val startChar = readUInt32FromBuf(gBuf, off)
                            val endChar = readUInt32FromBuf(gBuf, off + 4)
                            if (cp.toLong() in startChar..endChar) {
                                hit = true
                                break
                            }
                        }
                        hit
                    }
                    if (allFound) return true
                }
            }
        }
        return false
    }

    private fun readUInt16(raf: RandomAccessFile): Int {
        val b0 = raf.read()
        val b1 = raf.read()
        if (b0 < 0 || b1 < 0) return 0
        return (b0 shl 8) or b1
    }

    private fun readUInt32(raf: RandomAccessFile): Long {
        val b0 = raf.read().toLong()
        val b1 = raf.read().toLong()
        val b2 = raf.read().toLong()
        val b3 = raf.read().toLong()
        if (b0 < 0 || b1 < 0 || b2 < 0 || b3 < 0) return 0L
        return (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
    }

    private fun readUInt32FromBuf(buf: ByteArray, off: Int): Long {
        return ((buf[off].toLong() and 0xFF) shl 24) or
            ((buf[off + 1].toLong() and 0xFF) shl 16) or
            ((buf[off + 2].toLong() and 0xFF) shl 8) or
            (buf[off + 3].toLong() and 0xFF)
    }

    // 临时兼容旧调用（第 2 批替换 PlayerPanelController/PlayerActivity 后即不再使用）
    @Suppress("UNUSED_PARAMETER")
    fun startUploadServer(context: Context, onEvent: (event: String, fontName: String) -> Unit): String? = null
    fun stopUploadServer() = Unit
}
