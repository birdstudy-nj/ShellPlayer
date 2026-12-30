package com.mytv.player

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class CustomFontInfo(
    val fileName: String,
    val displayName: String,
    val sizeBytes: Long
)

object SubtitleFontManager {

    const val FONT_SYSTEM = ""
    const val FONT_FOLLOW_CN = "__FOLLOW_CN__"

    private const val PREFS_NAME = "shell_subtitle_fonts"
    private const val KEY_CN_FONT = "cn_font"
    private const val KEY_EN_FONT = "en_font"
    private const val MAX_FONT_BYTES = 50L * 1024L * 1024L

    private val defaultNormal: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    private val defaultBold: Typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    private val typefaceCache = ConcurrentHashMap<String, Pair<Typeface, Typeface>>()

    private val uiHandler = Handler(Looper.getMainLooper())
    private val serverRunning = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var serverPort: Int = 18082
    @Volatile private var onFontEventCallback: ((event: String, fontName: String) -> Unit)? = null

    private fun fontsDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "subtitle_fonts")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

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

    fun getSelectedCnFontId(context: Context): String {
        val saved = prefs(context).getString(KEY_CN_FONT, FONT_SYSTEM).orEmpty()
        if (saved.isBlank()) return FONT_SYSTEM
        val f = File(fontsDir(context), saved)
        return if (f.isFile) saved else FONT_SYSTEM
    }

    fun getSelectedEnFontId(context: Context): String {
        val saved = prefs(context).getString(KEY_EN_FONT, FONT_FOLLOW_CN) ?: FONT_FOLLOW_CN
        if (saved == FONT_FOLLOW_CN || saved == FONT_SYSTEM) return saved
        val f = File(fontsDir(context), saved)
        return if (f.isFile) saved else FONT_FOLLOW_CN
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

    fun labelForSelection(context: Context, isEnglish: Boolean): String {
        val id = if (isEnglish) getSelectedEnFontId(context) else getSelectedCnFontId(context)
        return when (id) {
            FONT_FOLLOW_CN -> I18n.t("跟随中文", "Follow CN")
            FONT_SYSTEM -> I18n.t("系统默认", "System")
            else -> displayNameOf(id)
        }
    }

    fun resolveTypefaces(context: Context, isEnglish: Boolean): Pair<Typeface, Typeface> {
        val rawId = if (isEnglish) {
            val en = getSelectedEnFontId(context)
            if (en == FONT_FOLLOW_CN) getSelectedCnFontId(context) else en
        } else {
            getSelectedCnFontId(context)
        }
        if (rawId.isBlank()) return defaultNormal to defaultBold

        val file = File(fontsDir(context), rawId)
        if (!file.isFile) return defaultNormal to defaultBold

        val cacheKey = "${file.name}_${file.length()}_${file.lastModified()}"
        typefaceCache[cacheKey]?.let { return it }

        return try {
            val base = Typeface.createFromFile(file)
            val bold = Typeface.create(base, Typeface.BOLD)
            val pair = base to bold
            typefaceCache[cacheKey] = pair
            pair
        } catch (_: Throwable) {
            defaultNormal to defaultBold
        }
    }

    fun deleteFont(context: Context, fileName: String): Boolean {
        val clean = sanitizeFileName(fileName) ?: return false
        val file = File(fontsDir(context), clean)
        val ok = if (file.isFile) file.delete() else false
        typefaceCache.keys.filter { it.startsWith("${clean}_") }.forEach { typefaceCache.remove(it) }
        if (getSelectedCnFontId(context) == clean) {
            setSelectedCnFontId(context, FONT_SYSTEM)
        }
        if (getSelectedEnFontId(context) == clean) {
            setSelectedEnFontId(context, FONT_FOLLOW_CN)
        }
        return ok
    }

    private fun isSupportedFontExt(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return ext == "ttf" || ext == "otf" || ext == "ttc"
    }

    private fun sanitizeFileName(raw: String): String? {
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
        // TrueType (00 01 00 00), OpenType (OTTO), Apple TrueType (true), Collection (ttcf)
        val isTtf = b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00
        val tag = String(hdr, Charsets.US_ASCII)
        return isTtf || tag == "OTTO" || tag == "true" || tag == "ttcf"
    }

    // ==================== 局域网扫码上传字体 HTTP 服务 ====================

    fun startUploadServer(
        context: Context,
        onEvent: (event: String, fontName: String) -> Unit
    ): String? {
        val appCtx = context.applicationContext
        onFontEventCallback = onEvent
        if (serverRunning.get()) return buildAccessUrl()
        return try {
            val ss = try {
                ServerSocket(18082)
            } catch (_: Exception) {
                ServerSocket(0)
            }
            serverSocket = ss
            serverPort = ss.localPort
            serverRunning.set(true)
            Thread({
                while (serverRunning.get()) {
                    try {
                        val client = ss.accept()
                        Thread { handleClient(appCtx, client) }.start()
                    } catch (_: Exception) {
                        if (!serverRunning.get()) break
                    }
                }
            }, "ShellFontUpload").start()
            buildAccessUrl()
        } catch (_: Exception) {
            null
        }
    }

    fun stopUploadServer() {
        serverRunning.set(false)
        onFontEventCallback = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun buildAccessUrl(): String {
        val ip = WebConfigServer.getLocalLanIp() ?: "127.0.0.1"
        return "http://$ip:$serverPort"
    }

    private fun notifyEvent(event: String, fontName: String) {
        val cb = onFontEventCallback ?: return
        uiHandler.post { cb(event, fontName) }
    }

    private fun handleClient(context: Context, socket: Socket) {
        try {
            socket.soTimeout = 60_000
            val input = BufferedInputStream(socket.getInputStream(), 32 * 1024)
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val fullTarget = parts[1]
            val path = fullTarget.substringBefore("?")
            val query = fullTarget.substringAfter("?", "")

            var contentLength = 0L
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("content-length", true)) {
                    contentLength = line.substring(colon + 1).trim().toLongOrNull() ?: 0L
                }
            }

            when {
                method == "GET" && path == "/" -> {
                    sendResponse(output, "200 OK", "text/html; charset=utf-8", renderHtml())
                }
                method == "GET" && path == "/api/fonts" -> {
                    val cnActive = getSelectedCnFontId(context)
                    val enActive = getSelectedEnFontId(context)
                    val arr = JSONArray()
                    listFonts(context).forEach { f ->
                        arr.put(JSONObject().apply {
                            put("fileName", f.fileName)
                            put("displayName", f.displayName)
                            put("sizeText", MediaFormats.formatSize(f.sizeBytes))
                            put("isCnActive", f.fileName == cnActive)
                            put("isEnActive", f.fileName == enActive)
                        })
                    }
                    val resp = JSONObject().apply {
                        put("cnActive", cnActive)
                        put("enActive", enActive)
                        put("fonts", arr)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/upload" -> {
                    val rawName = parseQueryParam(query, "name") ?: ""
                    val cleanName = sanitizeFileName(rawName)
                    if (cleanName == null) {
                        drainInput(input, minOf(contentLength, 256 * 1024L))
                        sendJsonResult(
                            output, false,
                            I18n.t("仅支持 .ttf / .otf / .ttc 字体文件", "Only .ttf / .otf / .ttc fonts are supported")
                        )
                        return
                    }
                    if (contentLength <= 0L || contentLength > MAX_FONT_BYTES) {
                        sendJsonResult(
                            output, false,
                            I18n.t("字体文件大小异常（最大支持 50MB）", "Invalid file size (max 50MB)")
                        )
                        return
                    }
                    val dir = fontsDir(context)
                    val tmpFile = File(dir, ".tmp_${System.currentTimeMillis()}_$cleanName")
                    try {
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
                        if (tmpFile.length() != contentLength || !hasValidFontHeader(tmpFile)) {
                            tmpFile.delete()
                            sendJsonResult(
                                output, false,
                                I18n.t("文件传输不完整或不是有效的字体文件", "Incomplete upload or invalid font header")
                            )
                            return
                        }
                        // 使用系统字体引擎实测加载，拦截损坏或当前电视不兼容的字体
                        val testTf = try {
                            Typeface.createFromFile(tmpFile)
                        } catch (_: Throwable) {
                            null
                        }
                        if (testTf == null) {
                            tmpFile.delete()
                            sendJsonResult(
                                output, false,
                                I18n.t("当前电视系统无法解析该字体文件", "This font cannot be loaded by TV system")
                            )
                            return
                        }
                        val dest = File(dir, cleanName)
                        if (dest.exists()) dest.delete()
                        if (!tmpFile.renameTo(dest)) {
                            tmpFile.copyTo(dest, overwrite = true)
                            tmpFile.delete()
                        }
                        typefaceCache.keys.filter { it.startsWith("${cleanName}_") }.forEach { typefaceCache.remove(it) }
                        setSelectedCnFontId(context, cleanName)
                        notifyEvent("UPLOAD", cleanName)
                        sendJsonResult(
                            output, true,
                            I18n.t("上传成功，电视已立即应用：${displayNameOf(cleanName)}", "Uploaded & applied on TV: ${displayNameOf(cleanName)}")
                        )
                    } catch (e: Throwable) {
                        tmpFile.delete()
                        sendJsonResult(
                            output, false,
                            I18n.t("保存失败：${e.message ?: e.javaClass.simpleName}", "Save failed: ${e.message ?: e.javaClass.simpleName}")
                        )
                    }
                }
                method == "POST" && path == "/api/apply" -> {
                    val body = readSmallBody(input, contentLength)
                    val json = JSONObject(body)
                    val name = json.optString("fileName")
                    val target = json.optString("target", "CN")
                    if (target == "EN") {
                        setSelectedEnFontId(context, name)
                    } else {
                        setSelectedCnFontId(context, name)
                    }
                    notifyEvent("APPLY", name)
                    sendJsonResult(output, true, I18n.t("已应用到电视字幕", "Applied on TV"))
                }
                method == "POST" && path == "/api/delete" -> {
                    val body = readSmallBody(input, contentLength)
                    val name = JSONObject(body).optString("fileName")
                    deleteFont(context, name)
                    notifyEvent("DELETE", name)
                    sendJsonResult(output, true, I18n.t("已删除字体", "Font deleted"))
                }
                else -> {
                    sendResponse(output, "404 Not Found", "text/plain; charset=utf-8", "Not Found")
                }
            }
        } catch (_: Exception) {
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun parseQueryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (pair in query.split('&')) {
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) pair.substring(0, eq) else pair
            if (k == key) {
                val v = if (eq >= 0) pair.substring(eq + 1) else ""
                return try { URLDecoder.decode(v, "UTF-8") } catch (_: Exception) { v }
            }
        }
        return null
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

    private fun readSmallBody(input: InputStream, contentLength: Long): String {
        if (contentLength <= 0L || contentLength > 64 * 1024L) return "{}"
        val len = contentLength.toInt()
        val buf = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = input.read(buf, got, len - got)
            if (n <= 0) break
            got += n
        }
        return String(buf, 0, got, Charsets.UTF_8)
    }

    private fun drainInput(input: InputStream, bytes: Long) {
        var rem = bytes
        val buf = ByteArray(8192)
        while (rem > 0L) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n <= 0) break
            rem -= n
        }
    }

    private fun sendJsonResult(output: OutputStream, success: Boolean, message: String) {
        val obj = JSONObject().apply {
            put("success", success)
            put("message", message)
        }
        sendResponse(output, "200 OK", "application/json; charset=utf-8", obj.toString())
    }

    private fun sendResponse(output: OutputStream, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun renderHtml(): String {
        val zh = I18n.isChinese()
        val htmlLang = if (zh) "zh-CN" else "en"
        val title = if (zh) "外壳播放器 · 上传字幕字体" else "ShellPlayer · Upload Subtitle Font"
        val hUpload = if (zh) "上传自定义字幕字体" else "Upload Custom Subtitle Font"
        val tipFmt = if (zh) "支持 .ttf / .otf / .ttc 格式（单文件最大 50MB），上传后电视端字幕预览会立即生效。" else "Supports .ttf / .otf / .ttc (max 50MB). TV preview updates immediately after upload."
        val btnPick = if (zh) "选择字体文件并上传" else "Choose Font & Upload"
        val hList = if (zh) "电视已安装的自定义字体" else "Installed Custom Fonts on TV"
        val loadingTxt = if (zh) "加载中..." else "Loading..."
        val emptyTxt = if (zh) "暂未上传自定义字体（当前使用系统默认字体）" else "No custom fonts uploaded yet (using system default)"
        val btnUse = if (zh) "使用" else "Use"
        val activeTag = if (zh) "使用中" else "Active"
        val btnSys = if (zh) "切回系统默认字体" else "Reset to System Font"
        val delTxt = if (zh) "删除" else "Delete"
        val errExt = if (zh) "请选择 .ttf / .otf / .ttc 格式的字体文件" else "Please select a .ttf / .otf / .ttc font file"
        val errSize = if (zh) "文件超过 50MB 上限" else "File exceeds 50MB limit"
        val uploadingTxt = if (zh) "正在上传 " else "Uploading "
        val errNet = if (zh) "网络中断，请确认手机与电视仍在同一 Wi-Fi" else "Network error, check Wi-Fi connection"

        return """
<!DOCTYPE html>
<html lang="$htmlLang">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>$title</title>
<style>
body{background:#0f1115;color:#f5f7fa;font-family:-apple-system,sans-serif;margin:0;padding:16px}
.card{background:#1b1f27;border:1px solid #2a303c;border-radius:10px;padding:16px;margin-bottom:14px}
h2{margin:0 0 10px;font-size:18px;color:#fff}
.tip{font-size:13px;color:#9aa4b2;line-height:1.5;margin-bottom:14px}
input[type=file]{display:none}
button.primary{width:100%;padding:12px;border:none;border-radius:7px;font-size:15px;font-weight:500;color:#fff;background:#2979ff;cursor:pointer}
button.secondary{width:100%;margin-top:10px;padding:10px;border:1px solid #333b4a;border-radius:7px;font-size:14px;color:#cfd8dc;background:#12151c;cursor:pointer}
.prog-wrap{display:none;margin-top:12px;background:#12151c;border-radius:6px;overflow:hidden;height:8px;border:1px solid #2a303c}
.prog-bar{height:100%;width:0%;background:#2979ff;transition:width .1s}
#msg{margin-top:10px;font-size:14px;color:#80cbc4;white-space:pre-wrap}
.item{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px 0;border-bottom:1px solid #2a303c}
.item:last-child{border-bottom:none}
.info{min-width:0;flex:1}
.name{font-size:15px;color:#fff;word-break:break-all}
.sub{font-size:12px;color:#9aa4b2;margin-top:2px}
.badge{display:inline-block;font-size:11px;padding:2px 6px;border-radius:4px;background:#1d3557;color:#80d8ff;margin-left:6px}
.actions{display:flex;gap:6px;flex-shrink:0}
button.use{border:none;border-radius:6px;background:#2e7d32;color:#fff;padding:6px 11px;font-size:13px;cursor:pointer}
button.del{border:none;border-radius:6px;background:#c62828;color:#fff;padding:6px 11px;font-size:13px;cursor:pointer}
</style>
</head>
<body>
<div class="card">
  <h2>$hUpload</h2>
  <div class="tip">$tipFmt</div>
  <input id="fontFile" type="file" onchange="onFilePicked(this)">
  <button type="button" class="primary" onclick="document.getElementById('fontFile').click()">$btnPick</button>
  <div id="progWrap" class="prog-wrap"><div id="progBar" class="prog-bar"></div></div>
  <div id="msg"></div>
</div>

<div class="card">
  <h2>$hList</h2>
  <div id="list">$loadingTxt</div>
  <button type="button" class="secondary" onclick="applyFont('')">$btnSys</button>
</div>

<script>
function esc(s){
  return String(s||'').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}
function setMsg(text, color){
  const el = document.getElementById('msg');
  el.style.color = color || '#80cbc4';
  el.innerText = text;
}
function onFilePicked(input){
  const file = input.files && input.files[0];
  if(!file) return;
  input.value = '';
  const lower = file.name.toLowerCase();
  if(!lower.endsWith('.ttf') && !lower.endsWith('.otf') && !lower.endsWith('.ttc')){
    setMsg('$errExt', '#ef9a9a');
    return;
  }
  if(file.size > 50 * 1024 * 1024){
    setMsg('$errSize', '#ef9a9a');
    return;
  }
  const progWrap = document.getElementById('progWrap');
  const progBar = document.getElementById('progBar');
  progWrap.style.display = 'block';
  progBar.style.width = '0%';
  setMsg('$uploadingTxt' + file.name + ' (0%)', '#ffa726');

  const xhr = new XMLHttpRequest();
  xhr.open('POST', '/api/upload?name=' + encodeURIComponent(file.name), true);
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');
  xhr.upload.onprogress = function(e){
    if(e.lengthComputable){
      const pct = Math.round((e.loaded / e.total) * 100);
      progBar.style.width = pct + '%';
      setMsg('$uploadingTxt' + file.name + ' (' + pct + '%)', '#ffa726');
    }
  };
  xhr.onload = function(){
    progWrap.style.display = 'none';
    try{
      const d = JSON.parse(xhr.responseText);
      setMsg(d.message, d.success ? '#80cbc4' : '#ef9a9a');
    }catch(e){
      setMsg('HTTP ' + xhr.status, '#ef9a9a');
    }
    loadFonts();
  };
  xhr.onerror = function(){
    progWrap.style.display = 'none';
    setMsg('$errNet', '#ef9a9a');
  };
  xhr.send(file);
}
async function applyFont(fileName){
  const r = await fetch('/api/apply', {
    method: 'POST',
    body: JSON.stringify({ fileName: fileName, target: 'CN' })
  });
  const d = await r.json();
  setMsg(d.message, d.success ? '#80cbc4' : '#ef9a9a');
  loadFonts();
}
async function deleteFont(fileName){
  const r = await fetch('/api/delete', {
    method: 'POST',
    body: JSON.stringify({ fileName: fileName })
  });
  const d = await r.json();
  setMsg(d.message, '#80cbc4');
  loadFonts();
}
async function loadFonts(){
  const r = await fetch('/api/fonts');
  const d = await r.json();
  const el = document.getElementById('list');
  if(!d.fonts || !d.fonts.length){
    el.innerText = '$emptyTxt';
    return;
  }
  el.innerHTML = d.fonts.map(f => {
    const badge = f.isCnActive ? '<span class="badge">$activeTag</span>' : '';
    const useBtn = f.isCnActive ? '' : '<button type="button" class="use" onclick="applyFont(\'' + esc(f.fileName) + '\')">$btnUse</button>';
    return '<div class="item"><div class="info"><div class="name">' + esc(f.displayName) + badge + '</div><div class="sub">' + esc(f.fileName) + ' · ' + esc(f.sizeText) + '</div></div>' +
      '<div class="actions">' + useBtn + '<button type="button" class="del" onclick="deleteFont(\'' + esc(f.fileName) + '\')">$delTxt</button></div></div>';
  }).join('');
}
loadFonts();
</script>
</body>
</html>
""".trimIndent()
    }
}
