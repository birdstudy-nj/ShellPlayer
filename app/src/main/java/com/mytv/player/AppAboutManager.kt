package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.EnumMap
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class AppRemoteConfig(
    val rev: String = "",
    val latestVersion: String = "",
    val releaseTag: String = "",
    val releaseTitle: String = "",
    val publishedAt: String = "",
    val githubUrl: String = AppAboutManager.DEFAULT_GITHUB_URL,
    val releaseUrl: String = "${AppAboutManager.DEFAULT_GITHUB_URL}/releases/latest",
    val downloadGithub: String = "",
    val downloadProxy: String = "",
    val apkName: String = "",
    val apkSize: Long = 0L,
    val donateZh: String = AppAboutManager.DEFAULT_DONATE_URL,
    val donateEn: String = AppAboutManager.DEFAULT_DONATE_URL,
    val donateTipZh: String = AppAboutManager.DEFAULT_DONATE_TIP_ZH,
    val donateTipEn: String = AppAboutManager.DEFAULT_DONATE_TIP_EN
)

object AppAboutManager {

    const val DEFAULT_GITHUB_URL = "https://github.com/birdstudy-nj/ShellPlayer"
    const val DEFAULT_DONATE_URL = "https://qr.alipay.com/45t14241sjcgtsahq6xgo4f"
    const val DEFAULT_DONATE_TIP_ZH = "觉得好用？请作者喝杯咖啡"
    const val DEFAULT_DONATE_TIP_EN = "Buy me a coffee (Alipay)"

    private const val APP_ID = "shellplayer"
    private const val PREFS_NAME = "shell_app_config"
    private const val KEY_JSON = "config_json"
    private const val KEY_REV = "config_rev"

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ShellAppConfig").apply { isDaemon = true }
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun resolveConfigEndpoint(): String {
        val raw = BuildConfig.STATS_ENDPOINT.trim()
        if (raw.isBlank()) return ""
        return try {
            URL(URL(raw), "/api/app-config").toString()
        } catch (_: Exception) {
            ""
        }
    }

    fun getCachedConfig(context: Context): AppRemoteConfig {
        val raw = prefs(context).getString(KEY_JSON, null) ?: return AppRemoteConfig()
        return parseConfig(raw) ?: AppRemoteConfig()
    }

    fun hasUpdate(context: Context): Boolean = hasUpdate(getCachedConfig(context))

    fun hasUpdate(config: AppRemoteConfig): Boolean {
        return isRemoteNewer(config.latestVersion, BuildConfig.VERSION_NAME)
    }

    fun isRemoteNewer(remoteVer: String, localVer: String): Boolean {
        val rClean = remoteVer.trim().removePrefix("v").removePrefix("V")
        val lClean = localVer.trim().removePrefix("v").removePrefix("V")
        if (rClean.isBlank() || lClean.isBlank()) return false
        val rParts = parseVersionParts(rClean)
        val lParts = parseVersionParts(lClean)
        if (rParts.isEmpty()) return false
        val maxLen = maxOf(rParts.size, lParts.size)
        for (i in 0 until maxLen) {
            val rv = rParts.getOrElse(i) { 0 }
            val lv = lParts.getOrElse(i) { 0 }
            if (rv != lv) return rv > lv
        }
        return false
    }

    private fun parseVersionParts(ver: String): List<Int> {
        val digitRegex = Regex("^\\d+")
        return ver.split('.').map { seg ->
            digitRegex.find(seg.trim())?.value?.toIntOrNull() ?: 0
        }
    }

    fun refreshAsync(
        context: Context,
        onResult: ((config: AppRemoteConfig, changed: Boolean, success: Boolean) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val endpoint = resolveConfigEndpoint()
        val appKey = BuildConfig.STATS_APP_KEY.trim()
        if (endpoint.isBlank() || appKey.isBlank()) {
            val cached = getCachedConfig(appCtx)
            onResult?.let { cb -> mainHandler.post { cb(cached, false, false) } }
            return
        }

        ioExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("X-App-Id", APP_ID)
                    setRequestProperty("X-App-Key", appKey)
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val cached = getCachedConfig(appCtx)
                    onResult?.let { cb -> mainHandler.post { cb(cached, false, false) } }
                    return@execute
                }
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val parsed = parseConfig(body)
                if (parsed == null) {
                    val cached = getCachedConfig(appCtx)
                    onResult?.let { cb -> mainHandler.post { cb(cached, false, false) } }
                    return@execute
                }

                val p = prefs(appCtx)
                val oldRev = p.getString(KEY_REV, "").orEmpty()
                val changed = parsed.rev.isNotBlank() && parsed.rev != oldRev
                if (changed || p.getString(KEY_JSON, null).isNullOrBlank()) {
                    p.edit()
                        .putString(KEY_JSON, body)
                        .putString(KEY_REV, parsed.rev)
                        .apply()
                }
                onResult?.let { cb -> mainHandler.post { cb(parsed, changed, true) } }
            } catch (_: Throwable) {
                val cached = getCachedConfig(appCtx)
                onResult?.let { cb -> mainHandler.post { cb(cached, false, false) } }
            } finally {
                try { conn?.disconnect() } catch (_: Exception) {}
            }
        }
    }

    private fun parseConfig(raw: String): AppRemoteConfig? {
        return try {
            val j = JSONObject(raw)
            if (!j.optBoolean("ok", false)) return null
            val gh = j.optString("github_url").trim().ifBlank { DEFAULT_GITHUB_URL }
            val relUrl = j.optString("release_url").trim().ifBlank { "$gh/releases/latest" }
            val donateZh = j.optString("donate_zh").trim().ifBlank { DEFAULT_DONATE_URL }
            val donateEn = j.optString("donate_en").trim().ifBlank { donateZh }
            AppRemoteConfig(
                rev = j.optString("rev").trim(),
                latestVersion = j.optString("latest_version").trim(),
                releaseTag = j.optString("release_tag").trim(),
                releaseTitle = j.optString("release_title").trim(),
                publishedAt = j.optString("published_at").trim(),
                githubUrl = gh,
                releaseUrl = relUrl,
                downloadGithub = j.optString("download_github").trim(),
                downloadProxy = j.optString("download_proxy").trim(),
                apkName = j.optString("apk_name").trim(),
                apkSize = j.optLong("apk_size", 0L).coerceAtLeast(0L),
                donateZh = donateZh,
                donateEn = donateEn,
                donateTipZh = j.optString("donate_tip_zh").trim().ifBlank { DEFAULT_DONATE_TIP_ZH },
                donateTipEn = j.optString("donate_tip_en").trim().ifBlank { DEFAULT_DONATE_TIP_EN }
            )
        } catch (_: Exception) {
            null
        }
    }

    // ==================== 统一留白二维码渲染（居中叠加外壳 Logo / 咖啡图标） ====================

    fun renderUniformQrBitmap(
        content: String,
        sizePx: Int,
        errorCorrection: ErrorCorrectionLevel = ErrorCorrectionLevel.M,
        quietZoneRatio: Float = 0.085f
    ): Bitmap {
        val hints = EnumMap<EncodeHintType, Any>(EncodeHintType::class.java).apply {
            put(EncodeHintType.ERROR_CORRECTION, errorCorrection)
            put(EncodeHintType.MARGIN, 0)
            put(EncodeHintType.CHARACTER_SET, "UTF-8")
        }
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 1, 1, hints)
        val mw = matrix.width
        val mh = matrix.height

        var minX = mw
        var minY = mh
        var maxX = -1
        var maxY = -1
        for (y in 0 until mh) {
            for (x in 0 until mw) {
                if (matrix.get(x, y)) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
        }
        val cropW = (maxX - minX + 1).coerceAtLeast(1)
        val cropH = (maxY - minY + 1).coerceAtLeast(1)

        val rawBmp = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        val rawPixels = IntArray(cropW * cropH)
        for (y in 0 until cropH) {
            val rowOff = y * cropW
            for (x in 0 until cropW) {
                rawPixels[rowOff + x] = if (matrix.get(minX + x, minY + y)) Color.BLACK else Color.WHITE
            }
        }
        rawBmp.setPixels(rawPixels, 0, cropW, 0, 0, cropW, cropH)

        val outBmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(outBmp)
        canvas.drawColor(Color.WHITE)

        val quietPx = (sizePx * quietZoneRatio).toInt().coerceAtLeast(4)
        val destRect = Rect(quietPx, quietPx, sizePx - quietPx, sizePx - quietPx)
        val paint = Paint().apply {
            isFilterBitmap = false
            isAntiAlias = false
            isDither = false
        }
        canvas.drawBitmap(rawBmp, null, destRect, paint)
        rawBmp.recycle()
        return outBmp
    }

    fun generateAppLogoQr(context: Context, content: String, sizePx: Int): Bitmap {
        return generateQrWithCenterBadge(content, sizePx) { canvas, innerRect ->
            val rawLogo = try {
                BitmapFactory.decodeResource(context.resources, R.drawable.ic_launcher)
            } catch (_: Throwable) {
                null
            }
            if (rawLogo != null) {
                val clipPath = Path().apply {
                    val r = innerRect.width() * 0.20f
                    addRoundRect(innerRect, r, r, Path.Direction.CW)
                }
                canvas.save()
                canvas.clipPath(clipPath)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                val src = Rect(0, 0, rawLogo.width, rawLogo.height)
                canvas.drawBitmap(rawLogo, src, innerRect, paint)
                canvas.restore()
            } else {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.parseColor("#2979FF")
                    style = Paint.Style.FILL
                }
                canvas.drawRoundRect(innerRect, innerRect.width() * 0.2f, innerRect.width() * 0.2f, p)
            }
        }
    }

    fun generateCoffeeQr(content: String, sizePx: Int): Bitmap {
        return generateQrWithCenterBadge(content, sizePx) { canvas, r ->
            val w = r.width()
            val h = r.height()
            val x0 = r.left
            val y0 = r.top
            val coffeeDark = Color.parseColor("#5D4037")
            val coffeeWarm = Color.parseColor("#8D6E63")

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = coffeeDark
                style = Paint.Style.FILL
            }
            val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = coffeeDark
                style = Paint.Style.STROKE
                strokeWidth = (w * 0.085f).coerceAtLeast(1.8f)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }

            // 1. 顶部两条柔和热气
            val steamPaint = Paint(strokePaint).apply {
                color = coffeeWarm
                strokeWidth = (w * 0.068f).coerceAtLeast(1.5f)
            }
            val s1 = Path().apply {
                moveTo(x0 + w * 0.34f, y0 + h * 0.30f)
                quadTo(x0 + w * 0.28f, y0 + h * 0.19f, x0 + w * 0.36f, y0 + h * 0.10f)
            }
            val s2 = Path().apply {
                moveTo(x0 + w * 0.54f, y0 + h * 0.30f)
                quadTo(x0 + w * 0.48f, y0 + h * 0.19f, x0 + w * 0.56f, y0 + h * 0.10f)
            }
            canvas.drawPath(s1, steamPaint)
            canvas.drawPath(s2, steamPaint)

            // 2. 咖啡杯身
            val cupPath = Path().apply {
                moveTo(x0 + w * 0.16f, y0 + h * 0.39f)
                lineTo(x0 + w * 0.72f, y0 + h * 0.39f)
                lineTo(x0 + w * 0.67f, y0 + h * 0.68f)
                quadTo(x0 + w * 0.65f, y0 + h * 0.80f, x0 + w * 0.54f, y0 + h * 0.80f)
                lineTo(x0 + w * 0.34f, y0 + h * 0.80f)
                quadTo(x0 + w * 0.23f, y0 + h * 0.80f, x0 + w * 0.21f, y0 + h * 0.68f)
                close()
            }
            canvas.drawPath(cupPath, fillPaint)

            // 3. 右侧杯把
            val handleRect = RectF(
                x0 + w * 0.63f,
                y0 + h * 0.44f,
                x0 + w * 0.88f,
                y0 + h * 0.68f
            )
            canvas.drawArc(handleRect, -85f, 175f, false, strokePaint)

            // 4. 底部杯碟
            val saucerRect = RectF(
                x0 + w * 0.12f,
                y0 + h * 0.85f,
                x0 + w * 0.78f,
                y0 + h * 0.93f
            )
            canvas.drawRoundRect(saucerRect, h * 0.04f, h * 0.04f, fillPaint)
        }
    }

    private fun generateQrWithCenterBadge(
        content: String,
        sizePx: Int,
        drawIcon: (Canvas, RectF) -> Unit
    ): Bitmap {
        val bmp = renderUniformQrBitmap(
            content = content,
            sizePx = sizePx,
            errorCorrection = ErrorCorrectionLevel.H,
            quietZoneRatio = 0.085f
        )

        val canvas = Canvas(bmp)
        val badgeSize = sizePx * 0.22f
        val left = (sizePx - badgeSize) / 2f
        val top = (sizePx - badgeSize) / 2f
        val badgeRect = RectF(left, top, left + badgeSize, top + badgeSize)
        val radius = badgeSize * 0.22f

        val platePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E0E0E0")
            style = Paint.Style.STROKE
            strokeWidth = (sizePx * 0.008f).coerceAtLeast(1.2f)
        }
        canvas.drawRoundRect(badgeRect, radius, radius, platePaint)
        canvas.drawRoundRect(badgeRect, radius, radius, borderPaint)

        val pad = badgeSize * 0.13f
        val innerRect = RectF(
            badgeRect.left + pad,
            badgeRect.top + pad,
            badgeRect.right - pad,
            badgeRect.bottom - pad
        )
        drawIcon(canvas, innerRect)
        return bmp
    }
}

/**
 * 电视「关于」弹窗打开期间启用的本地落地页服务（手机同 Wi-Fi 扫码查看主页与高速下载）
 */
class AboutLandingServer(private val context: Context) {

    private val appContext = context.applicationContext
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    var port: Int = 18083
        private set

    fun start(): String? {
        if (running.get()) return buildAccessUrl()
        val ip = WebConfigServer.getLocalLanIp() ?: return null
        return try {
            val ss = try {
                ServerSocket(18083)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = ss
            port = ss.localPort
            running.set(true)
            Thread({
                while (running.get()) {
                    try {
                        val client = ss.accept()
                        Thread { handleClient(client) }.start()
                    } catch (_: Exception) {
                        if (!running.get()) break
                    }
                }
            }, "ShellAboutLanding").start()
            "http://$ip:$port/about"
        } catch (_: Exception) {
            null
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun buildAccessUrl(): String? {
        val ip = WebConfigServer.getLocalLanIp() ?: return null
        return "http://$ip:$port/about"
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val path = parts[1].substringBefore("?")

            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }

            if (method == "GET" && (path == "/" || path == "/about")) {
                sendResponse(output, "200 OK", "text/html; charset=utf-8", renderLandingHtml())
            } else {
                sendResponse(output, "404 Not Found", "text/plain; charset=utf-8", "Not Found")
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun sendResponse(output: OutputStream, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun escHtml(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun renderLandingHtml(): String {
        val cfg = AppAboutManager.getCachedConfig(appContext)
        val zh = I18n.isChinese()
        val htmlLang = if (zh) "zh-CN" else "en"
        val appName = escHtml(I18n.appName())
        val pageTitle = if (zh) "$appName · 主页与下载" else "$appName · Home & Download"
        val wxBanner = if (zh) {
            "检测到正在微信内打开，微信会拦截 APK 直接下载。请点右上角「···」选择「在浏览器打开」，或点击下方按钮复制链接到浏览器下载。"
        } else {
            "WeChat blocks direct APK downloads. Tap \"···\" at top right and choose \"Open in Browser\", or copy the link below."
        }

        val verTag = cfg.releaseTag.ifBlank {
            if (cfg.latestVersion.isNotBlank()) "v${cfg.latestVersion}" else ""
        }
        val sizePart = if (cfg.apkSize > 0L) " · ${MediaFormats.formatSize(cfg.apkSize)}" else ""
        val apkMeta = if (cfg.apkName.isNotBlank()) "${escHtml(cfg.apkName)}${escHtml(sizePart)}" else ""

        val releaseTitleBlock = if (cfg.releaseTitle.isNotBlank()) {
            val heading = if (zh) "最新更新说明" else "Latest Release Notes"
            val tagBadge = if (verTag.isNotBlank()) "<span class=\"badge\">${escHtml(verTag)}</span>" else ""
            """
            <div class="notes">
              <div class="notes-head">$heading $tagBadge</div>
              <div class="notes-body">${escHtml(cfg.releaseTitle)}</div>
            </div>
            """.trimIndent()
        } else ""

        val copyLabel = if (zh) "复制" else "Copy"
        val copiedMsg = if (zh) "链接已复制到剪贴板" else "Link copied to clipboard"
        val copyFailMsg = if (zh) "复制失败，请长按按钮复制链接" else "Copy failed, please long-press the link"

        val downloadSection = StringBuilder()
        if (cfg.downloadProxy.isNotBlank()) {
            val btnTxt = if (zh) "国内高速下载 APK" else "Fast Download APK (Mirror)"
            val u = escHtml(cfg.downloadProxy)
            downloadSection.append(
                """
                <div class="dl-row">
                  <a class="btn primary" href="$u">$btnTxt</a>
                  <button type="button" class="btn copy" data-url="$u" onclick="copyLink(this)">$copyLabel</button>
                </div>
                """.trimIndent()
            )
        }
        if (cfg.downloadGithub.isNotBlank()) {
            val btnTxt = if (zh) "GitHub 官方原链下载" else "Download from GitHub"
            val u = escHtml(cfg.downloadGithub)
            val cls = if (cfg.downloadProxy.isBlank()) "btn primary" else "btn secondary"
            downloadSection.append(
                """
                <div class="dl-row">
                  <a class="$cls" href="$u">$btnTxt</a>
                  <button type="button" class="btn copy" data-url="$u" onclick="copyLink(this)">$copyLabel</button>
                </div>
                """.trimIndent()
            )
        }
        if (downloadSection.isEmpty()) {
            val btnTxt = if (zh) "前往 GitHub Releases 下载" else "Download on GitHub Releases"
            val u = escHtml(cfg.releaseUrl)
            downloadSection.append(
                """
                <div class="dl-row">
                  <a class="btn primary" href="$u">$btnTxt</a>
                  <button type="button" class="btn copy" data-url="$u" onclick="copyLink(this)">$copyLabel</button>
                </div>
                """.trimIndent()
            )
        }

        val hDownload = if (zh) "安装包下载与分享" else "APK Download & Share"
        val tipShare = if (zh) {
            "下载链接为公网地址，可直接转发给朋友或在电脑/手机浏览器打开下载。"
        } else {
            "Download links are public URLs and can be shared or opened in any browser."
        }
        val hRepo = if (zh) "开源项目主页" else "Open Source Repository"
        val btnRepo = if (zh) "访问 GitHub 项目主页" else "Visit GitHub Homepage"
        val tipStar = if (zh) "如果觉得好用，欢迎去 GitHub 点亮 Star 或提交反馈。" else "Star the repo or report issues on GitHub."
        val ghUrlEsc = escHtml(cfg.githubUrl)

        return """
<!DOCTYPE html>
<html lang="$htmlLang">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>$pageTitle</title>
<style>
*{box-sizing:border-box}
body{background:#0f1115;color:#f5f7fa;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;margin:0;padding:16px;max-width:520px;margin:0 auto}
.wx-tip{display:none;background:#3a260a;border:1px solid #f59e0b;color:#fde68a;border-radius:10px;padding:12px 14px;font-size:13px;line-height:1.5;margin-bottom:14px}
.card{background:#1b1f27;border:1px solid #2a303c;border-radius:12px;padding:16px;margin-bottom:14px}
.head{display:flex;align-items:baseline;justify-content:space-between;gap:8px;margin-bottom:6px}
h1{margin:0;font-size:20px;color:#fff}
h2{margin:0 0 12px;font-size:16px;color:#e3f2fd}
.sub{font-size:13px;color:#9aa4b2;word-break:break-all;line-height:1.45}
.badge{display:inline-block;font-size:12px;padding:2px 8px;border-radius:99px;background:#1d3557;color:#80d8ff;margin-left:6px;vertical-align:middle}
.notes{margin-top:12px;padding:11px 12px;border-radius:8px;background:#12151c;border:1px solid #262e3d}
.notes-head{font-size:12px;color:#9aa4b2;margin-bottom:5px}
.notes-body{font-size:14px;color:#f5f7fa;line-height:1.55;word-break:break-word}
.dl-row{display:flex;gap:8px;margin-bottom:10px}
.dl-row:last-of-type{margin-bottom:0}
.btn{display:flex;align-items:center;justify-content:center;padding:12px 14px;border-radius:8px;font-size:15px;font-weight:500;text-decoration:none;border:none;cursor:pointer;-webkit-tap-highlight-color:transparent}
.btn.primary{flex:1;background:#2979ff;color:#fff}
.btn.secondary{flex:1;background:#242c3a;border:1px solid #384459;color:#e3f2fd}
.btn.copy{flex:0 0 auto;min-width:68px;background:#12151c;border:1px solid #333b4a;color:#90caf9;font-size:13px}
.url-box{margin-top:10px;padding:9px 11px;border-radius:6px;background:#12151c;color:#64b5f6;font-size:12px;word-break:break-all}
.toast{position:fixed;left:50%;bottom:24px;transform:translateX(-50%);background:#1e3a5f;border:1px solid #2979ff;color:#fff;padding:9px 16px;border-radius:8px;font-size:13px;opacity:0;pointer-events:none;transition:opacity .2s}
.toast.show{opacity:1}
</style>
</head>
<body>
<div id="wxTip" class="wx-tip">$wxBanner</div>

<div class="card">
  <div class="head">
    <h1>$appName</h1>
    ${if (verTag.isNotBlank()) "<span class=\"badge\">${escHtml(verTag)}</span>" else ""}
  </div>
  ${if (apkMeta.isNotBlank()) "<div class=\"sub\">$apkMeta</div>" else ""}
  $releaseTitleBlock
</div>

<div class="card">
  <h2>$hDownload</h2>
  $downloadSection
  <div class="sub" style="margin-top:10px">$tipShare</div>
</div>

<div class="card">
  <h2>$hRepo</h2>
  <div class="dl-row">
    <a class="btn secondary" href="$ghUrlEsc">$btnRepo</a>
    <button type="button" class="btn copy" data-url="$ghUrlEsc" onclick="copyLink(this)">$copyLabel</button>
  </div>
  <div class="url-box">$ghUrlEsc</div>
  <div class="sub" style="margin-top:8px">$tipStar</div>
</div>

<div id="toast" class="toast"></div>

<script>
if (/MicroMessenger/i.test(navigator.userAgent || '')) {
  document.getElementById('wxTip').style.display = 'block';
}
let toastTimer = null;
function showToast(txt) {
  const el = document.getElementById('toast');
  el.innerText = txt;
  el.classList.add('show');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.remove('show'), 2200);
}
function copyLink(btn) {
  const url = btn.getAttribute('data-url') || '';
  if (!url) return;
  if (navigator.clipboard && window.isSecureContext) {
    navigator.clipboard.writeText(url).then(() => showToast('$copiedMsg'), () => fallbackCopy(url));
  } else {
    fallbackCopy(url);
  }
}
function fallbackCopy(text) {
  const ta = document.createElement('textarea');
  ta.value = text;
  ta.style.position = 'fixed';
  ta.style.opacity = '0';
  document.body.appendChild(ta);
  ta.focus();
  ta.select();
  let ok = false;
  try { ok = document.execCommand('copy'); } catch (e) {}
  document.body.removeChild(ta);
  showToast(ok ? '$copiedMsg' : '$copyFailMsg');
}
</script>
</body>
</html>
        """.trimIndent()
    }
}
