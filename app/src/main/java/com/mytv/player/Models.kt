package com.mytv.player

import android.content.Context
import android.graphics.Color
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.Collator
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

enum class SourceType(private val zhName: String, private val enName: String) {
    LOCAL("本地 / U盘", "Local / USB"),
    SMB("SMB", "SMB"),
    FTP("FTP", "FTP"),
    WEBDAV("WebDAV", "WebDAV");

    val displayName: String
        get() = I18n.t(zhName, enName)

    companion object {
        fun fromName(name: String?): SourceType {
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: LOCAL
        }
    }
}

enum class SmbDialect(private val zhLabel: String, private val enLabel: String) {
    AUTO("自动探测", "Auto"),
    SMB3("SMB 3.0", "SMB 3.0"),
    SMB2("SMB 2.0", "SMB 2.0"),
    SMB1("SMB 1.0", "SMB 1.0");

    val label: String
        get() = I18n.t(zhLabel, enLabel)

    companion object {
        fun fromName(name: String?): SmbDialect {
            return values().firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
        }
    }
}

enum class AspectMode(private val zhLabel: String, private val enLabel: String) {
    ORIGINAL("原始比例", "Original"),
    FILL("铺满全屏", "Fill"),
    RATIO_16_9("16:9", "16:9"),
    RATIO_4_3("4:3", "4:3");

    val label: String
        get() = I18n.t(zhLabel, enLabel)

    fun next(): AspectMode {
        val all = values()
        return all[(ordinal + 1) % all.size]
    }
}

enum class BilingualDisplayMode(private val zhLabel: String, private val enLabel: String) {
    BOTH("双语", "Bilingual"),
    CN_ONLY("仅中文", "CN Only"),
    EN_ONLY("仅英文", "EN Only");

    val label: String
        get() = I18n.t(zhLabel, enLabel)

    companion object {
        fun fromOrdinal(ord: Int): BilingualDisplayMode {
            val all = values()
            return all.getOrElse(ord) { BOTH }
        }
    }
}

enum class AssOverrideMode(private val zhLabel: String, private val enLabel: String) {
    PRESERVE_ALL("保留原样式", "Original"),
    OVERRIDE_BOTTOM("底部SRT样式", "Bottom SRT"),
    OVERRIDE_ALL("全部SRT样式", "All SRT");

    val label: String
        get() = I18n.t(zhLabel, enLabel)

    companion object {
        fun fromOrdinal(ord: Int): AssOverrideMode {
            val all = values()
            return all.getOrElse(ord) { PRESERVE_ALL }
        }
    }
}

data class SubtitleLangStyle(
    val scalePercent: Int = 100,      // FOLLOW_PRIMARY(-1) 或 60 ~ 200，步进 10%
    val weightIndex: Int = 2,         // FOLLOW_PRIMARY(-1) 或 0=常规, 1=微粗, 2=加粗, 3=特粗
    val colorIndex: Int = 0,          // FOLLOW_PRIMARY(-1) 或 0=纯白, 1=暖黄, 2=冰青, 3=浅绿, 4=银灰
    val brightnessIndex: Int = 0,     // FOLLOW_PRIMARY(-1) 或 0=100%, 1=85%, 2=70%, 3=55%, 4=40%
    val strokeMode: Int = 1,          // FOLLOW_PRIMARY(-1) 或 0=无边框, 1=细边框, 2=粗边框
    val borderAlphaIndex: Int = 2     // FOLLOW_PRIMARY(-1) 或 0=浅, 1=中, 2=深
) {
    fun resolveWithPrimary(primary: SubtitleLangStyle): SubtitleLangStyle {
        return SubtitleLangStyle(
            scalePercent = if (scalePercent == FOLLOW_PRIMARY) primary.scalePercent else scalePercent.coerceIn(60, 200),
            weightIndex = if (weightIndex == FOLLOW_PRIMARY) primary.weightIndex else weightIndex.coerceIn(0, WEIGHT_LABELS_ZH.lastIndex),
            colorIndex = if (colorIndex == FOLLOW_PRIMARY) primary.colorIndex else colorIndex.coerceIn(0, COLOR_VALUES.lastIndex),
            brightnessIndex = if (brightnessIndex == FOLLOW_PRIMARY) primary.brightnessIndex else brightnessIndex.coerceIn(0, BRIGHTNESS_FACTORS.lastIndex),
            strokeMode = if (strokeMode == FOLLOW_PRIMARY) primary.strokeMode else strokeMode.coerceIn(0, STROKE_LABELS_ZH.lastIndex),
            borderAlphaIndex = if (borderAlphaIndex == FOLLOW_PRIMARY) primary.borderAlphaIndex else borderAlphaIndex.coerceIn(0, BORDER_ALPHA_VALUES.lastIndex)
        )
    }

    fun effectiveTextColor(): Int {
        val base = COLOR_VALUES[colorIndex.coerceIn(0, COLOR_VALUES.lastIndex)]
        val factor = BRIGHTNESS_FACTORS[brightnessIndex.coerceIn(0, BRIGHTNESS_FACTORS.lastIndex)]
        val r = (Color.red(base) * factor).roundToInt().coerceIn(0, 255)
        val g = (Color.green(base) * factor).roundToInt().coerceIn(0, 255)
        val b = (Color.blue(base) * factor).roundToInt().coerceIn(0, 255)
        return Color.argb(255, r, g, b)
    }

    fun effectiveBorderColor(): Int {
        val base = MATCHING_BORDER_VALUES[colorIndex.coerceIn(0, MATCHING_BORDER_VALUES.lastIndex)]
        val alpha = BORDER_ALPHA_VALUES[borderAlphaIndex.coerceIn(0, BORDER_ALPHA_VALUES.lastIndex)]
        return Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base))
    }

    fun scaleLabel(): String {
        if (scalePercent == FOLLOW_PRIMARY) return followPrimaryLabel()
        return "${scalePercent.coerceIn(60, 200)}%"
    }

    fun colorLabel(): String {
        if (colorIndex == FOLLOW_PRIMARY) return followPrimaryLabel()
        val idx = colorIndex.coerceIn(0, COLOR_LABELS_ZH.lastIndex)
        return I18n.t(COLOR_LABELS_ZH[idx], COLOR_LABELS_EN[idx])
    }

    fun brightnessLabel(): String {
        if (brightnessIndex == FOLLOW_PRIMARY) return followPrimaryLabel()
        val idx = brightnessIndex.coerceIn(0, BRIGHTNESS_LABELS.lastIndex)
        return BRIGHTNESS_LABELS[idx]
    }

    fun weightLabel(): String {
        if (weightIndex == FOLLOW_PRIMARY) return followPrimaryLabel()
        val idx = weightIndex.coerceIn(0, WEIGHT_LABELS_ZH.lastIndex)
        return I18n.t(WEIGHT_LABELS_ZH[idx], WEIGHT_LABELS_EN[idx])
    }

    fun strokeLabel(): String {
        if (strokeMode == FOLLOW_PRIMARY) return followPrimaryLabel()
        val idx = strokeMode.coerceIn(0, STROKE_LABELS_ZH.lastIndex)
        return I18n.t(STROKE_LABELS_ZH[idx], STROKE_LABELS_EN[idx])
    }

    fun borderAlphaLabel(): String {
        if (borderAlphaIndex == FOLLOW_PRIMARY) return followPrimaryLabel()
        val idx = borderAlphaIndex.coerceIn(0, BORDER_ALPHA_LABELS_ZH.lastIndex)
        return I18n.t(BORDER_ALPHA_LABELS_ZH[idx], BORDER_ALPHA_LABELS_EN[idx])
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("scale", scalePercent)
        put("weight", weightIndex)
        put("color", colorIndex)
        put("bright", brightnessIndex)
        put("stroke", strokeMode)
        put("bAlpha", borderAlphaIndex)
    }

    companion object {
        const val FOLLOW_PRIMARY = -1

        fun followPrimaryLabel(): String = I18n.t("跟随主字幕", "Follow Primary")

        val COLOR_VALUES = intArrayOf(
            0xFFFFFFFF.toInt(), // 纯白
            0xFFFFE082.toInt(), // 暖黄
            0xFF80DEEA.toInt(), // 冰青
            0xFFA5D6A7.toInt(), // 浅绿
            0xFFCFD8DC.toInt()  // 银灰
        )

        // 针对各预设文字色手调的同色系极深描边，兼顾清晰度与电影感
        val MATCHING_BORDER_VALUES = intArrayOf(
            0xFF000000.toInt(), // 纯白 -> 纯黑
            0xFF3E2406.toInt(), // 暖黄 -> 深琥珀褐
            0xFF072B36.toInt(), // 冰青 -> 深海青
            0xFF0E2C14.toInt(), // 浅绿 -> 深松绿
            0xFF1A2024.toInt()  // 银灰 -> 深炭灰
        )

        val COLOR_LABELS_ZH = arrayOf("纯白", "暖黄", "冰青", "浅绿", "银灰")
        val COLOR_LABELS_EN = arrayOf("White", "Warm Yellow", "Ice Cyan", "Light Green", "Silver")

        val BRIGHTNESS_FACTORS = floatArrayOf(1.00f, 0.85f, 0.70f, 0.55f, 0.40f)
        val BRIGHTNESS_LABELS = arrayOf("100%", "85%", "70%", "55%", "40%")

        val WEIGHT_LABELS_ZH = arrayOf("常规", "微粗", "加粗", "特粗")
        val WEIGHT_LABELS_EN = arrayOf("Normal", "Medium", "Bold", "Extra Bold")

        val STROKE_LABELS_ZH = arrayOf("无边框", "细边框", "粗边框")
        val STROKE_LABELS_EN = arrayOf("None", "Thin", "Thick")

        val BORDER_ALPHA_VALUES = intArrayOf(115, 180, 240)
        val BORDER_ALPHA_LABELS_ZH = arrayOf("浅", "中", "深")
        val BORDER_ALPHA_LABELS_EN = arrayOf("Light", "Medium", "Deep")

        val DEFAULT_CN = SubtitleLangStyle(
            scalePercent = 100,
            weightIndex = 2,
            colorIndex = 0,
            brightnessIndex = 0,
            strokeMode = 1,
            borderAlphaIndex = 2
        )

        val DEFAULT_EN = SubtitleLangStyle(
            scalePercent = 70,
            weightIndex = 0,
            colorIndex = 1,
            brightnessIndex = 0,
            strokeMode = 1,
            borderAlphaIndex = 2
        )

        fun clampField(raw: Int, minVal: Int, maxVal: Int, allowFollow: Boolean): Int {
            return if (allowFollow && raw == FOLLOW_PRIMARY) FOLLOW_PRIMARY else raw.coerceIn(minVal, maxVal)
        }

        fun fromJson(
            obj: JSONObject?,
            fallback: SubtitleLangStyle,
            allowFollow: Boolean
        ): SubtitleLangStyle {
            if (obj == null) return fallback
            return SubtitleLangStyle(
                scalePercent = clampField(obj.optInt("scale", fallback.scalePercent), 60, 200, allowFollow),
                weightIndex = clampField(obj.optInt("weight", fallback.weightIndex), 0, WEIGHT_LABELS_ZH.lastIndex, allowFollow),
                colorIndex = clampField(obj.optInt("color", fallback.colorIndex), 0, COLOR_VALUES.lastIndex, allowFollow),
                brightnessIndex = clampField(obj.optInt("bright", fallback.brightnessIndex), 0, BRIGHTNESS_FACTORS.lastIndex, allowFollow),
                strokeMode = clampField(obj.optInt("stroke", fallback.strokeMode), 0, STROKE_LABELS_ZH.lastIndex, allowFollow),
                borderAlphaIndex = clampField(obj.optInt("bAlpha", fallback.borderAlphaIndex), 0, BORDER_ALPHA_VALUES.lastIndex, allowFollow)
            )
        }

        /**
         * 为 ASS 自带彩色文字自动生成柔和的同色系极深边框
         */
        fun deriveDeepBorderForColor(argb: Int, borderAlphaIndex: Int): Int {
            val alpha = BORDER_ALPHA_VALUES[borderAlphaIndex.coerceIn(0, BORDER_ALPHA_VALUES.lastIndex)]
            val hsv = FloatArray(3)
            Color.colorToHSV(argb, hsv)
            if (hsv[1] < 0.12f) {
                return Color.argb(alpha, 0, 0, 0)
            }
            if (hsv[0] in 42f..68f) {
                hsv[0] = (hsv[0] - 12f).coerceAtLeast(28f)
            }
            hsv[1] = (hsv[1] * 1.15f).coerceIn(0.35f, 0.90f)
            hsv[2] = 0.22f
            val darkRgb = Color.HSVToColor(hsv)
            return Color.argb(alpha, Color.red(darkRgb), Color.green(darkRgb), Color.blue(darkRgb))
        }
    }
}

data class SubtitleSettings(
    // ASS 独立配置
    val assBottomMarginPercent: Int = 8, // 2 ~ 45
    val assScalePercent: Int = 100,      // 60 ~ 200
    val assOverrideMode: AssOverrideMode = AssOverrideMode.PRESERVE_ALL,
    val assBilingualMode: BilingualDisplayMode = BilingualDisplayMode.BOTH,
    // SRT 独立配置
    val srtBottomMarginPercent: Int = 8, // 2 ~ 45
    val srtBilingualMode: BilingualDisplayMode = BilingualDisplayMode.BOTH,
    val bgMode: Int = 0,                 // 0=无背景, 1=半透明, 2=深黑框
    val cnStyle: SubtitleLangStyle = SubtitleLangStyle.DEFAULT_CN,
    val enStyle: SubtitleLangStyle = SubtitleLangStyle.DEFAULT_EN
) {
    fun bgLabel(): String {
        val idx = bgMode.coerceIn(0, BG_LABELS_ZH.lastIndex)
        return I18n.t(BG_LABELS_ZH[idx], BG_LABELS_EN[idx])
    }

    fun resetAssDefaults(): SubtitleSettings = copy(
        assBottomMarginPercent = 8,
        assScalePercent = 100,
        assOverrideMode = AssOverrideMode.PRESERVE_ALL,
        assBilingualMode = BilingualDisplayMode.BOTH
    )

    fun resetSrtPrimaryDefaults(): SubtitleSettings = copy(
        srtBottomMarginPercent = 8,
        srtBilingualMode = BilingualDisplayMode.BOTH,
        bgMode = 0,
        cnStyle = SubtitleLangStyle.DEFAULT_CN
    )

    fun resetSrtSecondaryDefaults(): SubtitleSettings = copy(
        enStyle = SubtitleLangStyle.DEFAULT_EN
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("assMargin", assBottomMarginPercent)
        put("assScale", assScalePercent)
        put("assMode", assOverrideMode.ordinal)
        put("assBi", assBilingualMode.ordinal)
        put("srtMargin", srtBottomMarginPercent)
        put("srtBi", srtBilingualMode.ordinal)
        put("bgMode", bgMode)
        put("cn", cnStyle.toJson())
        put("en", enStyle.toJson())
    }

    companion object {
        val BG_LABELS_ZH = arrayOf("无背景", "半透明", "深黑框")
        val BG_LABELS_EN = arrayOf("None", "Translucent", "Dark Box")

        fun defaults(): SubtitleSettings = SubtitleSettings()

        fun fromJson(obj: JSONObject?, fallback: SubtitleSettings = defaults()): SubtitleSettings {
            if (obj == null) return fallback
            return SubtitleSettings(
                assBottomMarginPercent = obj.optInt("assMargin", fallback.assBottomMarginPercent).coerceIn(2, 45),
                assScalePercent = obj.optInt("assScale", fallback.assScalePercent).coerceIn(60, 200),
                assOverrideMode = AssOverrideMode.fromOrdinal(obj.optInt("assMode", fallback.assOverrideMode.ordinal)),
                assBilingualMode = BilingualDisplayMode.fromOrdinal(obj.optInt("assBi", fallback.assBilingualMode.ordinal)),
                srtBottomMarginPercent = obj.optInt("srtMargin", fallback.srtBottomMarginPercent).coerceIn(2, 45),
                srtBilingualMode = BilingualDisplayMode.fromOrdinal(obj.optInt("srtBi", fallback.srtBilingualMode.ordinal)),
                bgMode = obj.optInt("bgMode", fallback.bgMode).coerceIn(0, BG_LABELS_ZH.lastIndex),
                cnStyle = SubtitleLangStyle.fromJson(obj.optJSONObject("cn"), fallback.cnStyle, allowFollow = false),
                enStyle = SubtitleLangStyle.fromJson(obj.optJSONObject("en"), fallback.enStyle, allowFollow = true)
            )
        }
    }
}

data class ShortcutItem(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val type: SourceType,
    val host: String = "", // SMB/FTP 为主机IP；WebDAV 为完整服务地址如 http://192.168.1.9:5244/dav
    val port: Int = 445,
    val share: String = "",
    val username: String = "",
    val password: String = "",
    val dialect: SmbDialect = SmbDialect.AUTO,
    val negotiatedDialect: String = "",
    val path: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("type", type.name)
        put("host", host)
        put("port", port)
        put("share", share)
        put("username", username)
        put("password", password)
        put("dialect", dialect.name)
        put("negotiatedDialect", negotiatedDialect)
        put("path", path)
    }

    fun subtitle(): String {
        return when (type) {
            SourceType.LOCAL -> path
            SourceType.SMB -> {
                val portPart = if (port != 445) ":$port" else ""
                val sharePart = if (share.isNotBlank()) "/$share" else ""
                val subPart = if (path.isNotBlank()) "/${path.trim('/')}" else ""
                "//$host$portPart$sharePart$subPart"
            }
            SourceType.FTP -> {
                val portPart = if (port != 21 && port > 0) ":$port" else ""
                val subPart = if (path.isNotBlank()) "/${path.trim('/')}" else ""
                "ftp://$host$portPart$subPart"
            }
            SourceType.WEBDAV -> {
                val base = host.trimEnd('/')
                val subPart = path.trim('/')
                if (subPart.isBlank()) base else "$base/$subPart"
            }
        }
    }

    companion object {
        fun fromJson(obj: JSONObject): ShortcutItem {
            val type = SourceType.fromName(obj.optString("type", SourceType.LOCAL.name))
            val defaultPort = when (type) {
                SourceType.FTP -> 21
                SourceType.SMB -> 445
                else -> 0
            }
            return ShortcutItem(
                id = obj.optString("id", UUID.randomUUID().toString()),
                name = obj.optString("name", I18n.t("未命名目录", "Untitled Folder")),
                type = type,
                host = obj.optString("host", ""),
                port = obj.optInt("port", defaultPort),
                share = obj.optString("share", ""),
                username = obj.optString("username", ""),
                password = obj.optString("password", ""),
                dialect = SmbDialect.fromName(obj.optString("dialect", "AUTO")),
                negotiatedDialect = obj.optString("negotiatedDialect", ""),
                path = obj.optString("path", "")
            )
        }
    }
}

data class MediaEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val lastModified: Long,
    val hasSubtitle: Boolean = false
)

data class PlaylistItem(
    val name: String,
    val path: String,
    val size: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("path", path)
        put("size", size)
    }

    companion object {
        fun fromJson(obj: JSONObject): PlaylistItem {
            return PlaylistItem(
                name = obj.optString("name", ""),
                path = obj.optString("path", ""),
                size = obj.optLong("size", 0L)
            )
        }
    }
}

data class PlaybackRecord(
    val videoKey: String,
    val fileName: String,
    val filePath: String,
    val fileSize: Long,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
    val shortcutJson: String,
    val subtitleDelayMs: Long = 0L
) {
    fun progressPercent(): Int {
        if (durationMs <= 0L) return 0
        return ((positionMs * 100L) / durationMs).toInt().coerceIn(0, 100)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("videoKey", videoKey)
        put("fileName", fileName)
        put("filePath", filePath)
        put("fileSize", fileSize)
        put("positionMs", positionMs)
        put("durationMs", durationMs)
        put("updatedAt", updatedAt)
        put("shortcutJson", shortcutJson)
        put("subtitleDelayMs", subtitleDelayMs)
    }

    companion object {
        fun fromJson(obj: JSONObject): PlaybackRecord {
            return PlaybackRecord(
                videoKey = obj.optString("videoKey", ""),
                fileName = obj.optString("fileName", ""),
                filePath = obj.optString("filePath", ""),
                fileSize = obj.optLong("fileSize", 0L),
                positionMs = obj.optLong("positionMs", 0L),
                durationMs = obj.optLong("durationMs", 0L),
                updatedAt = obj.optLong("updatedAt", 0L),
                shortcutJson = obj.optString("shortcutJson", ""),
                subtitleDelayMs = obj.optLong("subtitleDelayMs", 0L)
            )
        }
    }
}

data class AppSettings(
    val usbCachePath: String = "",
    val tier1MemMb: Int = 0,       // 0 表示自动采用本机推荐预设
    val tier2MemMb: Int = 0,       // 0 表示自动采用本机推荐预设
    val tier3UsbMb: Int = 300,     // 0 表示关闭外接 U 盘缓存
    val language: String = AppLanguage.AUTO.code,
    val tmdbApiKey: String = "",   // 保留字段以兼容旧调用，固定使用内置默认 Key
    val tmdbProxyHost: String = ""
)

object CacheConfigHelper {
    data class MemoryPreset(
        val maxHeapMb: Int,
        val recommendedTier1Mb: Int,
        val recommendedTier2Mb: Int,
        val safeMaxMemMb: Int
    )

    fun memoryPreset(): MemoryPreset {
        val maxHeapBytes = Runtime.getRuntime().maxMemory().coerceAtLeast(32L * 1024 * 1024)
        val maxHeapMb = (maxHeapBytes / (1024L * 1024L)).toInt().coerceAtLeast(32)
        val recT1 = (maxHeapMb * 0.18).roundToInt().coerceIn(8, 24)
        val recT2 = (maxHeapMb * 0.42).roundToInt().coerceIn(recT1 + 8, 128)
        val safeMax = (maxHeapMb * 0.55).roundToInt().coerceAtLeast(recT2)
        return MemoryPreset(maxHeapMb, recT1, recT2, safeMax)
    }

    fun effectiveTier1Mb(settings: AppSettings): Int {
        val preset = memoryPreset()
        return if (settings.tier1MemMb > 0) settings.tier1MemMb.coerceAtLeast(4) else preset.recommendedTier1Mb
    }

    fun effectiveTier2Mb(settings: AppSettings): Int {
        val preset = memoryPreset()
        val t1 = effectiveTier1Mb(settings)
        val raw = if (settings.tier2MemMb > 0) settings.tier2MemMb else preset.recommendedTier2Mb
        return raw.coerceAtLeast(t1)
    }

    fun effectiveTier3Mb(settings: AppSettings): Int {
        return settings.tier3UsbMb.coerceAtLeast(0)
    }

    fun availableSpaceMb(dir: File): Int {
        return try {
            val stat = StatFs(dir.canonicalPath)
            (stat.availableBytes / (1024L * 1024L)).toInt().coerceAtLeast(0)
        } catch (_: Exception) {
            0
        }
    }

    fun recommendedTier3Mb(availMb: Int): Int {
        if (availMb <= 0) return 300
        return minOf(300, (availMb / 2).coerceAtLeast(64))
    }

    fun safeMaxTier3Mb(availMb: Int): Int {
        if (availMb <= 0) return 512
        return minOf(2048, (availMb * 60 / 100).coerceAtLeast(64))
    }
}

data class CacheStats(
    val tier: Int,
    val tierLabel: String,
    val bufferedBytes: Long,
    val maxBytes: Long,
    val speedBytesPerSec: Long,
    val bufferedPosition: Long,
    val totalLength: Long,
    val alertMessage: String = ""
)

/**
 * 50MB 硬上限临时缓存管理器（字幕缓存 + TMDB 影片元数据/海报缩略图，防止 8GB 老电视爆存储）
 */
object TempCacheManager {
    private const val MAX_BYTES = 50L * 1024 * 1024

    fun cacheDir(context: Context): File {
        val dir = File(context.cacheDir, "shell_temp")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun fileFor(context: Context, key: String, ext: String, prefix: String = "sub"): File {
        val safeHash = key.hashCode().toUInt().toString(16)
        return File(cacheDir(context), "${prefix}_${safeHash}.$ext")
    }

    fun touch(file: File) {
        if (file.exists()) {
            file.setLastModified(System.currentTimeMillis())
        }
    }

    fun enforceLimit(context: Context) {
        val dir = cacheDir(context)
        val files = dir.listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= MAX_BYTES) break
            val len = f.length()
            if (f.delete()) {
                total -= len
            }
        }
    }
}

object AppStore {
    private const val PREF_NAME = "shell_player_v1"
    private const val KEY_SHORTCUTS = "shortcuts_json"
    private const val KEY_RECORDS = "playback_records_json"
    private const val KEY_USB_CACHE = "usb_cache_path"
    private const val KEY_CACHE_T1_MB = "cache_t1_mb"
    private const val KEY_CACHE_T2_MB = "cache_t2_mb"
    private const val KEY_CACHE_T3_MB = "cache_t3_mb"
    private const val KEY_LANGUAGE = "app_language"

    // 旧版字幕键（用于平滑迁移）
    private const val KEY_SUB_SCALE = "sub_scale"
    private const val KEY_SUB_MARGIN = "sub_margin"
    private const val KEY_SUB_COLOR = "sub_color"
    private const val KEY_SUB_STROKE = "sub_stroke"
    private const val KEY_SUB_BG = "sub_bg"
    private const val KEY_SUB_ASS = "sub_preserve_ass"
    private const val KEY_SUB_ASS_SCALE = "sub_ass_scale"
    private const val KEY_SUB_BILINGUAL_MODE = "sub_bilingual_mode"

    // 新版 ASS / SRT 独立配置键
    private const val KEY_SUB_ASS_MARGIN = "sub_ass_margin"
    private const val KEY_SUB_ASS_BILINGUAL = "sub_ass_bilingual_mode"
    private const val KEY_SUB_ASS_MODE = "sub_ass_override_mode"
    private const val KEY_SUB_SRT_MARGIN = "sub_srt_margin"
    private const val KEY_SUB_SRT_BILINGUAL = "sub_srt_bilingual_mode"
    private const val KEY_SUB_CN_SCALE = "sub_cn_scale"
    private const val KEY_SUB_CN_WEIGHT = "sub_cn_weight"
    private const val KEY_SUB_CN_COLOR = "sub_cn_color"
    private const val KEY_SUB_CN_BRIGHT = "sub_cn_bright"
    private const val KEY_SUB_CN_STROKE = "sub_cn_stroke"
    private const val KEY_SUB_CN_BORDER_ALPHA = "sub_cn_border_alpha"
    private const val KEY_SUB_EN_SCALE = "sub_en_scale"
    private const val KEY_SUB_EN_WEIGHT = "sub_en_weight"
    private const val KEY_SUB_EN_COLOR = "sub_en_color"
    private const val KEY_SUB_EN_BRIGHT = "sub_en_bright"
    private const val KEY_SUB_EN_STROKE = "sub_en_stroke"
    private const val KEY_SUB_EN_BORDER_ALPHA = "sub_en_border_alpha"

    // 按影片独立保存的字幕设置（LRU 上限 60 部）
    private const val KEY_MOVIE_SUB_SETTINGS = "movie_sub_settings_json"

    private const val MAX_RECORDS = 60

    fun getShortcuts(context: Context): MutableList<ShortcutItem> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SHORTCUTS, "[]") ?: "[]"
        val list = mutableListOf<ShortcutItem>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                list.add(ShortcutItem.fromJson(arr.getJSONObject(i)))
            }
        } catch (_: Exception) {
        }
        return list
    }

    fun saveShortcuts(context: Context, list: List<ShortcutItem>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SHORTCUTS, arr.toString())
            .apply()
    }

    fun addOrUpdateShortcut(context: Context, item: ShortcutItem) {
        val list = getShortcuts(context)
        val idx = list.indexOfFirst { it.id == item.id }
        if (idx >= 0) {
            list[idx] = item
        } else {
            list.add(item)
        }
        saveShortcuts(context, list)
    }

    fun deleteShortcut(context: Context, id: String) {
        val list = getShortcuts(context).filterNot { it.id == id }
        saveShortcuts(context, list)
    }

    fun findShortcut(context: Context, id: String): ShortcutItem? {
        return getShortcuts(context).firstOrNull { it.id == id }
    }

    fun videoKeyOf(shortcut: ShortcutItem, filePath: String): String {
        return when (shortcut.type) {
            SourceType.LOCAL -> "local:$filePath"
            SourceType.SMB -> {
                val sharePart = shortcut.share.trim('/')
                val relPart = filePath.trim('/')
                val fullRel = listOf(sharePart, relPart).filter { it.isNotBlank() }.joinToString("/")
                "smb:${shortcut.host}:${shortcut.port}/$fullRel"
            }
            SourceType.FTP -> "ftp:${shortcut.host}:${shortcut.port}/${filePath.trim('/')}"
            SourceType.WEBDAV -> "webdav:${shortcut.host.trimEnd('/')}/${filePath.trim('/')}"
        }
    }

    fun getPlaybackRecords(context: Context): MutableList<PlaybackRecord> {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECORDS, "[]") ?: "[]"
        val list = mutableListOf<PlaybackRecord>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val r = PlaybackRecord.fromJson(arr.getJSONObject(i))
                if (r.videoKey.isNotBlank()) list.add(r)
            }
        } catch (_: Exception) {
        }
        return list.sortedByDescending { it.updatedAt }.toMutableList()
    }

    fun getRecentRecords(context: Context, limit: Int = 4): List<PlaybackRecord> {
        return getPlaybackRecords(context).take(limit)
    }

    fun getProgressMap(context: Context): Map<String, PlaybackRecord> {
        return getPlaybackRecords(context).associateBy { it.videoKey }
    }

    fun getProgress(context: Context, videoKey: String): PlaybackRecord? {
        return getPlaybackRecords(context).firstOrNull { it.videoKey == videoKey }
    }

    fun saveProgress(context: Context, record: PlaybackRecord) {
        val list = getPlaybackRecords(context).filterNot { it.videoKey == record.videoKey }.toMutableList()
        list.add(0, record)
        val trimmed = list.take(MAX_RECORDS)
        val arr = JSONArray()
        trimmed.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, arr.toString())
            .apply()
    }

    fun removePlaybackRecord(context: Context, videoKey: String) {
        val list = getPlaybackRecords(context).filterNot { it.videoKey == videoKey }
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, arr.toString())
            .apply()
    }

    fun clearPlaybackRecords(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECORDS, "[]")
            .apply()
    }

    fun getSettings(context: Context): AppSettings {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        return AppSettings(
            usbCachePath = prefs.getString(KEY_USB_CACHE, "") ?: "",
            tier1MemMb = prefs.getInt(KEY_CACHE_T1_MB, 0),
            tier2MemMb = prefs.getInt(KEY_CACHE_T2_MB, 0),
            tier3UsbMb = prefs.getInt(KEY_CACHE_T3_MB, 300),
            language = prefs.getString(KEY_LANGUAGE, AppLanguage.AUTO.code) ?: AppLanguage.AUTO.code,
            tmdbApiKey = "",
            tmdbProxyHost = ""
        )
    }

    fun effectiveTmdbApiKey(context: Context): String = BuildConfig.DEFAULT_TMDB_API_KEY

    fun saveSettings(context: Context, settings: AppSettings) {
        val lang = AppLanguage.fromCode(settings.language)
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_USB_CACHE, settings.usbCachePath.trim())
            .putInt(KEY_CACHE_T1_MB, settings.tier1MemMb.coerceAtLeast(0))
            .putInt(KEY_CACHE_T2_MB, settings.tier2MemMb.coerceAtLeast(0))
            .putInt(KEY_CACHE_T3_MB, settings.tier3UsbMb.coerceAtLeast(0))
            .putString(KEY_LANGUAGE, lang.code)
            .apply()
        I18n.setLanguage(lang)
    }

    fun getSubtitleSettings(context: Context): SubtitleSettings {
        val p = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val defCn = SubtitleLangStyle.DEFAULT_CN
        val defEn = SubtitleLangStyle.DEFAULT_EN

        val assMode = if (p.contains(KEY_SUB_ASS_MODE)) {
            AssOverrideMode.fromOrdinal(p.getInt(KEY_SUB_ASS_MODE, AssOverrideMode.PRESERVE_ALL.ordinal))
        } else {
            val legacyPreserve = p.getBoolean(KEY_SUB_ASS, true)
            if (legacyPreserve) AssOverrideMode.PRESERVE_ALL else AssOverrideMode.OVERRIDE_ALL
        }

        val legacyMargin = p.getInt(KEY_SUB_MARGIN, 8).coerceIn(2, 45)
        val assMargin = p.getInt(KEY_SUB_ASS_MARGIN, legacyMargin).coerceIn(2, 45)
        val srtMargin = p.getInt(KEY_SUB_SRT_MARGIN, legacyMargin).coerceIn(2, 45)

        val legacyBi = p.getInt(KEY_SUB_BILINGUAL_MODE, BilingualDisplayMode.BOTH.ordinal)
        val assBi = BilingualDisplayMode.fromOrdinal(p.getInt(KEY_SUB_ASS_BILINGUAL, legacyBi))
        val srtBi = BilingualDisplayMode.fromOrdinal(p.getInt(KEY_SUB_SRT_BILINGUAL, legacyBi))

        val cnStyle = SubtitleLangStyle(
            scalePercent = p.getInt(KEY_SUB_CN_SCALE, p.getInt(KEY_SUB_SCALE, defCn.scalePercent)).coerceIn(60, 200),
            weightIndex = p.getInt(KEY_SUB_CN_WEIGHT, defCn.weightIndex).coerceIn(0, SubtitleLangStyle.WEIGHT_LABELS_ZH.lastIndex),
            colorIndex = p.getInt(KEY_SUB_CN_COLOR, p.getInt(KEY_SUB_COLOR, defCn.colorIndex)).coerceIn(0, SubtitleLangStyle.COLOR_VALUES.lastIndex),
            brightnessIndex = p.getInt(KEY_SUB_CN_BRIGHT, defCn.brightnessIndex).coerceIn(0, SubtitleLangStyle.BRIGHTNESS_FACTORS.lastIndex),
            strokeMode = p.getInt(KEY_SUB_CN_STROKE, p.getInt(KEY_SUB_STROKE, defCn.strokeMode)).coerceIn(0, SubtitleLangStyle.STROKE_LABELS_ZH.lastIndex),
            borderAlphaIndex = p.getInt(KEY_SUB_CN_BORDER_ALPHA, defCn.borderAlphaIndex).coerceIn(0, SubtitleLangStyle.BORDER_ALPHA_VALUES.lastIndex)
        )

        val enStyle = SubtitleLangStyle(
            scalePercent = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_SCALE, defEn.scalePercent), 60, 200, allowFollow = true),
            weightIndex = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_WEIGHT, defEn.weightIndex), 0, SubtitleLangStyle.WEIGHT_LABELS_ZH.lastIndex, allowFollow = true),
            colorIndex = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_COLOR, defEn.colorIndex), 0, SubtitleLangStyle.COLOR_VALUES.lastIndex, allowFollow = true),
            brightnessIndex = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_BRIGHT, defEn.brightnessIndex), 0, SubtitleLangStyle.BRIGHTNESS_FACTORS.lastIndex, allowFollow = true),
            strokeMode = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_STROKE, defEn.strokeMode), 0, SubtitleLangStyle.STROKE_LABELS_ZH.lastIndex, allowFollow = true),
            borderAlphaIndex = SubtitleLangStyle.clampField(p.getInt(KEY_SUB_EN_BORDER_ALPHA, defEn.borderAlphaIndex), 0, SubtitleLangStyle.BORDER_ALPHA_VALUES.lastIndex, allowFollow = true)
        )

        return SubtitleSettings(
            assBottomMarginPercent = assMargin,
            assScalePercent = p.getInt(KEY_SUB_ASS_SCALE, 100).coerceIn(60, 200),
            assOverrideMode = assMode,
            assBilingualMode = assBi,
            srtBottomMarginPercent = srtMargin,
            srtBilingualMode = srtBi,
            bgMode = p.getInt(KEY_SUB_BG, 0).coerceIn(0, SubtitleSettings.BG_LABELS_ZH.lastIndex),
            cnStyle = cnStyle,
            enStyle = enStyle
        )
    }

    fun saveSubtitleSettings(context: Context, s: SubtitleSettings) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_SUB_ASS_MARGIN, s.assBottomMarginPercent)
            .putInt(KEY_SUB_ASS_SCALE, s.assScalePercent)
            .putInt(KEY_SUB_ASS_MODE, s.assOverrideMode.ordinal)
            .putInt(KEY_SUB_ASS_BILINGUAL, s.assBilingualMode.ordinal)
            .putInt(KEY_SUB_SRT_MARGIN, s.srtBottomMarginPercent)
            .putInt(KEY_SUB_SRT_BILINGUAL, s.srtBilingualMode.ordinal)
            .putInt(KEY_SUB_BG, s.bgMode)
            .putInt(KEY_SUB_CN_SCALE, s.cnStyle.scalePercent)
            .putInt(KEY_SUB_CN_WEIGHT, s.cnStyle.weightIndex)
            .putInt(KEY_SUB_CN_COLOR, s.cnStyle.colorIndex)
            .putInt(KEY_SUB_CN_BRIGHT, s.cnStyle.brightnessIndex)
            .putInt(KEY_SUB_CN_STROKE, s.cnStyle.strokeMode)
            .putInt(KEY_SUB_CN_BORDER_ALPHA, s.cnStyle.borderAlphaIndex)
            .putInt(KEY_SUB_EN_SCALE, s.enStyle.scalePercent)
            .putInt(KEY_SUB_EN_WEIGHT, s.enStyle.weightIndex)
            .putInt(KEY_SUB_EN_COLOR, s.enStyle.colorIndex)
            .putInt(KEY_SUB_EN_BRIGHT, s.enStyle.brightnessIndex)
            .putInt(KEY_SUB_EN_STROKE, s.enStyle.strokeMode)
            .putInt(KEY_SUB_EN_BORDER_ALPHA, s.enStyle.borderAlphaIndex)
            .apply()
    }

    fun getSubtitleSettingsForVideo(context: Context, videoKey: String): SubtitleSettings {
        val global = getSubtitleSettings(context)
        if (videoKey.isBlank()) return global
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MOVIE_SUB_SETTINGS, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("k") == videoKey) {
                    return SubtitleSettings.fromJson(item.optJSONObject("s"), global)
                }
            }
        } catch (_: Exception) {
        }
        return global
    }

    fun saveSubtitleSettingsForVideo(
        context: Context,
        videoKey: String,
        s: SubtitleSettings,
        updateGlobal: Boolean = true
    ) {
        if (updateGlobal) {
            saveSubtitleSettings(context, s)
        }
        if (videoKey.isBlank()) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MOVIE_SUB_SETTINGS, "[]") ?: "[]"
        val out = JSONArray()
        out.put(JSONObject().apply {
            put("k", videoKey)
            put("s", s.toJson())
        })
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                if (out.length() >= MAX_RECORDS) break
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("k") != videoKey) {
                    out.put(item)
                }
            }
        } catch (_: Exception) {
        }
        prefs.edit().putString(KEY_MOVIE_SUB_SETTINGS, out.toString()).apply()
    }

    fun snapshotSubtitleSettingsIfAbsent(context: Context, videoKey: String, s: SubtitleSettings) {
        if (videoKey.isBlank()) return
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_MOVIE_SUB_SETTINGS, "[]") ?: "[]"
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("k") == videoKey) return
            }
        } catch (_: Exception) {
        }
        saveSubtitleSettingsForVideo(context, videoKey, s, updateGlobal = false)
    }
}

object MediaFormats {
    val VIDEO_EXTS = setOf(
        "mp4", "mkv", "ts", "m2ts", "avi", "mov", "flv", "webm", "wmv", "mpg", "mpeg", "rmvb", "iso"
    )
    val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt")

    fun extOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot >= 0 && dot < name.length - 1) {
            name.substring(dot + 1).lowercase(Locale.ROOT)
        } else ""
    }

    fun baseNameOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot > 0) name.substring(0, dot) else name
    }

    fun isVideo(name: String): Boolean = extOf(name) in VIDEO_EXTS
    fun isSubtitle(name: String): Boolean = extOf(name) in SUBTITLE_EXTS

    fun mimeType(name: String): String {
        return when (extOf(name)) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "ts", "m2ts" -> "video/mp2t"
            "avi" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "webm" -> "video/webm"
            "flv" -> "video/x-flv"
            else -> "application/octet-stream"
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes <= 0) return "-"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String {
        if (bytesPerSec <= 0) return "0 KB/s"
        val mb = 1024.0 * 1024.0
        return if (bytesPerSec >= mb) {
            String.format(Locale.US, "%.2f MB/s", bytesPerSec / mb)
        } else {
            String.format(Locale.US, "%.0f KB/s", bytesPerSec / 1024.0)
        }
    }

    fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) {
            String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        } else {
            String.format(Locale.US, "%02d:%02d", m, s)
        }
    }
}

object NaturalOrderComparator : Comparator<String> {
    private val chinaCollator = object : ThreadLocal<Collator>() {
        override fun initialValue(): Collator {
            return Collator.getInstance(Locale.CHINA).apply {
                strength = Collator.SECONDARY
            }
        }
    }

    private fun isAsciiOrFullWidthDigit(ch: Char): Boolean {
        return ch in '0'..'9' || ch in '０'..'９'
    }

    private fun normalizeDigits(s: String, start: Int, end: Int): String {
        val sb = StringBuilder(end - start)
        for (i in start until end) {
            val d = Character.digit(s[i], 10)
            sb.append(if (d in 0..9) ('0' + d) else s[i])
        }
        return sb.toString()
    }

    override fun compare(a: String, b: String): Int {
        val collator = chinaCollator.get()!!
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length

        while (ia < la && ib < lb) {
            val aIsNum = isAsciiOrFullWidthDigit(a[ia])
            val bIsNum = isAsciiOrFullWidthDigit(b[ib])

            if (aIsNum && bIsNum) {
                var endA = ia
                while (endA < la && isAsciiOrFullWidthDigit(a[endA])) endA++
                var endB = ib
                while (endB < lb && isAsciiOrFullWidthDigit(b[endB])) endB++

                val rawA = normalizeDigits(a, ia, endA)
                val rawB = normalizeDigits(b, ib, endB)
                val trimA = rawA.trimStart('0')
                val trimB = rawB.trimStart('0')

                if (trimA.length != trimB.length) return trimA.length - trimB.length
                val numCmp = trimA.compareTo(trimB)
                if (numCmp != 0) return numCmp
                if (rawA.length != rawB.length) return rawA.length - rawB.length

                ia = endA
                ib = endB
            } else if (aIsNum != bIsNum) {
                return if (aIsNum) -1 else 1
            } else {
                var endA = ia
                while (endA < la && !isAsciiOrFullWidthDigit(a[endA])) endA++
                var endB = ib
                while (endB < lb && !isAsciiOrFullWidthDigit(b[endB])) endB++

                val chunkA = a.substring(ia, endA)
                val chunkB = b.substring(ib, endB)
                val cmp = collator.compare(chunkA, chunkB)
                if (cmp != 0) return cmp

                ia = endA
                ib = endB
            }
        }
        return (la - ia) - (lb - ib)
    }
}
