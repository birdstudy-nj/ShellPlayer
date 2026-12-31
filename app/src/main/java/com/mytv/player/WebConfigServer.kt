package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class WebConfigServer(
    private val context: Context,
    private val onDataChanged: () -> Unit,
    private val onOpenRemoteOnTv: (ShortcutItem) -> Unit,
    private val onFontChanged: (event: String, fontName: String) -> Unit = { _, _ -> }
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    var port: Int = 18080
        private set

    fun start(): String? {
        if (running.get()) return buildAccessUrl()
        return try {
            val ss = try {
                ServerSocket(18080)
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
            }, "ShellWebConfig").start()
            buildAccessUrl()
        } catch (_: Exception) {
            null
        }
    }

    fun stop() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun buildAccessUrl(): String {
        val ip = getLocalLanIp() ?: "127.0.0.1"
        return "http://$ip:$port"
    }

    private fun handleClient(socket: Socket) {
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
                method == "GET" && path == "/api/state" -> {
                    val resp = JSONObject().apply {
                        val arr = JSONArray()
                        AppStore.getShortcuts(context).forEach {
                            val o = it.toJson()
                            o.put("displaySubtitle", it.subtitle())
                            arr.put(o)
                        }
                        put("shortcuts", arr)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/test-and-open" -> {
                    val bodyStr = readSmallBody(input, contentLength)
                    val json = JSONObject(bodyStr)
                    val probe = parseRemoteFromJson(json)
                    val res = MediaSourceFactory.testConnection(probe)
                    val out = JSONObject().apply {
                        put("success", res.success)
                        put("message", res.message)
                    }
                    if (res.success) {
                        val readyItem = probe.copy(
                            dialect = SmbDialect.AUTO,
                            negotiatedDialect = res.negotiatedDialect?.name ?: ""
                        )
                        onOpenRemoteOnTv(readyItem)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", out.toString())
                }
                method == "POST" && path == "/api/delete" -> {
                    val bodyStr = readSmallBody(input, contentLength)
                    val id = JSONObject(bodyStr).optString("id")
                    if (id.isNotBlank()) {
                        AppStore.deleteShortcut(context, id)
                        onDataChanged()
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
                }
                method == "GET" && path == "/api/fonts" -> {
                    val cnActive = SubtitleFontManager.getSelectedCnFontId(context)
                    val enActive = SubtitleFontManager.getSelectedEnFontId(context)
                    val arr = JSONArray()
                    SubtitleFontManager.listFonts(context).forEach { f ->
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
                        put("cnActiveLabel", SubtitleFontManager.labelForId(cnActive, isEnglish = false))
                        put("enActive", enActive)
                        put("enActiveLabel", SubtitleFontManager.labelForId(enActive, isEnglish = true))
                        put("fonts", arr)
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/font-upload" -> {
                    val rawName = parseQueryParam(query, "name") ?: ""
                    val cleanName = SubtitleFontManager.sanitizeFileName(rawName)
                    if (cleanName == null) {
                        drainInput(input, minOf(contentLength, 256 * 1024L))
                        sendJsonResult(
                            output,
                            false,
                            I18n.t("仅支持 .ttf / .otf / .ttc 字体文件", "Only .ttf / .otf / .ttc fonts are supported")
                        )
                        return
                    }
                    if (contentLength <= 0L || contentLength > SubtitleFontManager.MAX_FONT_BYTES) {
                        sendJsonResult(
                            output,
                            false,
                            I18n.t("字体文件大小异常（最大支持 50MB）", "Invalid file size (max 50MB)")
                        )
                        return
                    }
                    val result = SubtitleFontManager.installFontFromStream(
                        context = context,
                        rawName = cleanName,
                        contentLength = contentLength,
                        input = input,
                        autoApplyToCn = true
                    )
                    if (result.success) {
                        onFontChanged("UPLOAD", result.fileName)
                    }
                    sendJsonResult(output, result.success, result.message)
                }
                method == "POST" && path == "/api/font-apply" -> {
                    val bodyStr = readSmallBody(input, contentLength)
                    val json = JSONObject(bodyStr)
                    val name = json.optString("fileName")
                    val target = json.optString("target", "CN")
                    if (target == "EN") {
                        SubtitleFontManager.setSelectedEnFontId(context, name)
                    } else {
                        SubtitleFontManager.setSelectedCnFontId(context, name)
                    }
                    onFontChanged("APPLY", name)
                    sendJsonResult(
                        output,
                        true,
                        I18n.t(
                            "已切换字幕字体：${SubtitleFontManager.labelForId(name, target == "EN")}",
                            "Subtitle font applied: ${SubtitleFontManager.labelForId(name, target == "EN")}"
                        )
                    )
                }
                method == "POST" && path == "/api/font-delete" -> {
                    val bodyStr = readSmallBody(input, contentLength)
                    val name = JSONObject(bodyStr).optString("fileName")
                    SubtitleFontManager.deleteFont(context, name)
                    onFontChanged("DELETE", name)
                    sendJsonResult(output, true, I18n.t("已删除自定义字体", "Custom font deleted"))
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

    private fun parseRemoteFromJson(json: JSONObject): ShortcutItem {
        val type = SourceType.fromName(json.optString("type", "SMB"))
        val rawHost = json.optString("host").trim()
        val finalHost = if (type == SourceType.WEBDAV) WebDavMediaSource.normalizeBaseUrl(rawHost) else rawHost
        val defaultPort = when (type) {
            SourceType.FTP -> 21
            SourceType.SMB -> 445
            else -> 0
        }
        val portVal = if (type == SourceType.WEBDAV) 0 else (json.optInt("port", defaultPort).takeIf { it > 0 } ?: defaultPort)
        val label = when (type) {
            SourceType.WEBDAV -> finalHost.substringAfter("://").substringBefore("/").ifBlank { "WebDAV" }
            else -> finalHost
        }
        return ShortcutItem(
            name = label,
            type = type,
            host = finalHost,
            port = portVal,
            share = "",
            username = json.optString("username").trim(),
            password = json.optString("password"),
            dialect = SmbDialect.AUTO,
            negotiatedDialect = "",
            path = ""
        )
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
        if (contentLength <= 0L || contentLength > 256 * 1024L) return "{}"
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
            "Cache-Control: no-store\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun renderHtml(): String {
        val zh = I18n.isChinese()
        val htmlLang = if (zh) "zh-CN" else "en"
        val title = if (zh) "外壳播放器 · 手机助手" else "ShellPlayer · Mobile Assistant"
        val mainTabNetwork = if (zh) "网络源配置" else "Network Sources"
        val mainTabFonts = if (zh) "上传字体" else "Subtitle Fonts"

        val hConnect = if (zh) "连接网络服务器（SMB / FTP / WebDAV）" else "Connect Network Server (SMB / FTP / WebDAV)"
        val lProto = if (zh) "协议类型" else "Protocol"
        val tabSmb = if (zh) "SMB 共享" else "SMB Share"
        val tabFtp = "FTP"
        val tabDav = "WebDAV"
        val descSmb = if (zh) "自动探测 SMB 3.0 → 2.0 → 1.0，局域网推荐首选" else "Auto-detects SMB 3.0 → 2.0 → 1.0, recommended for LAN"
        val descFtp = if (zh) "支持 64 位大文件 FTP，自动探测 UTF-8 / GB18030 中文编码" else "Supports 64-bit large files with auto UTF-8 / GB18030 encoding"
        val descDav = if (zh) "兼容 Alist / 群晖 / 飞牛，支持 HTTP 与自签名 HTTPS" else "Compatible with Alist / NAS, supports HTTP and self-signed HTTPS"
        val lHostSmb = if (zh) "服务器 IP / 主机名 *" else "Server IP / Host *"
        val lHostFtp = if (zh) "FTP 服务器 IP / 主机名 *" else "FTP Server IP / Host *"
        val lHostDav = if (zh) "WebDAV 完整服务地址 *" else "WebDAV Full URL *"
        val lPort = if (zh) "端口" else "Port"
        val lUser = if (zh) "用户名（匿名访客可留空）" else "Username (leave blank for guest)"
        val lPass = if (zh) "密码" else "Password"
        val btnTest = if (zh) "连接测试并在电视直接进入" else "Test & Open on TV"
        val tipConnect = if (zh) "测试成功后电视会自动进入目录浏览，找到想看的文件夹点【保存并钉到首页】即可。" else "Once connected, your TV opens the folder automatically. Select \"Pin to Home\" inside any folder to save it."
        val hShortcuts = if (zh) "电视首页现有快捷文件夹" else "Saved Shortcut Folders on TV"
        val loadingTxt = if (zh) "加载中..." else "Loading..."
        val emptyTxt = if (zh) "暂无快捷文件夹" else "No saved shortcut folders"
        val delTxt = if (zh) "删除" else "Delete"
        val testingPre = if (zh) "正在测试 " else "Testing "
        val testingPost = if (zh) " 连接..." else " connection..."
        val openedMsg = if (zh) "\\n电视端已自动进入浏览！" else "\\nOpened on TV!"

        val hFontUpload = if (zh) "上传自定义字幕字体" else "Upload Custom Subtitle Font"
        val tipFontFmt = if (zh) "支持 .ttf / .otf / .ttc 格式（单文件最大 50MB）。上传后会自动应用到电视中文字幕，在播放页【字幕样式】中随时可切换。" else "Supports .ttf / .otf / .ttc (max 50MB). Automatically applied on TV and selectable in Subtitle Style."
        val btnPickFont = if (zh) "选择字体文件并上传" else "Choose Font & Upload"
        val hFontList = if (zh) "已安装的自定义字体（可切换或删除）" else "Installed Custom Fonts (Apply or Delete)"
        val curFontPre = if (zh) "当前中文字体：" else "Active CN Font: "
        val emptyFontTxt = if (zh) "暂未上传自定义字体（当前使用系统默认字体）" else "No custom fonts uploaded yet (using system default)"
        val btnUse = if (zh) "使用" else "Use"
        val activeTag = if (zh) "使用中" else "Active"
        val btnSysFont = if (zh) "切回系统默认字体" else "Reset to System Font"
        val errFontExt = if (zh) "请选择 .ttf / .otf / .ttc 格式的字体文件" else "Please select a .ttf / .otf / .ttc font file"
        val errFontSize = if (zh) "文件超过 50MB 上限" else "File exceeds 50MB limit"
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
*{box-sizing:border-box}
body{background:#0f1115;color:#f5f7fa;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;margin:0;padding:16px;max-width:560px;margin:0 auto}
.top-tabs{display:flex;gap:10px;margin-bottom:14px;background:#161a22;padding:6px;border-radius:11px;border:1px solid #2a303c}
.top-tab{flex:1;padding:11px 10px;border:1px solid transparent;border-radius:8px;background:transparent;color:#9aa4b2;font-size:15px;font-weight:600;cursor:pointer;-webkit-tap-highlight-color:transparent;transition:background .15s,color .15s,border-color .15s}
.top-tab.active{background:#2979ff;color:#fff;border-color:#448aff;box-shadow:0 2px 8px rgba(41,121,255,.32)}
.pane{display:none}
.pane.active{display:block}
.card{background:#1b1f27;border:1px solid #2a303c;border-radius:10px;padding:16px;margin-bottom:14px}
h2{margin:0 0 12px;font-size:17px;color:#fff}
label{display:block;font-size:13px;color:#9aa4b2;margin:10px 0 5px}
input[type=text],input[type=number],input[type=password],input:not([type]){width:100%;padding:10px;border-radius:6px;border:1px solid #333b4a;background:#12151c;color:#fff;font-size:15px}
input[type=file]{display:none}
.seg-row{display:flex;gap:8px;margin-top:2px}
.seg-tab{flex:1;display:flex;align-items:center;justify-content:center;gap:5px;padding:10px 6px;border-radius:7px;border:1px solid #333b4a;background:#12151c;color:#9aa4b2;font-size:14px;font-weight:500;cursor:pointer;white-space:nowrap;-webkit-tap-highlight-color:transparent;transition:background .15s,border-color .15s,color .15s}
.seg-tab.active{background:#1d3557;border-color:#2979ff;color:#fff;box-shadow:inset 0 0 0 1px rgba(41,121,255,.35)}
.seg-chk{display:none;width:14px;height:14px;color:#80d8ff;flex-shrink:0}
.seg-tab.active .seg-chk{display:inline-block}
.proto-desc{font-size:12px;color:#9aa4b2;margin:6px 0 4px;line-height:1.4}
.row{display:flex;gap:10px;margin-top:14px}
button.primary{width:100%;padding:11px;border:none;border-radius:7px;font-size:15px;font-weight:500;color:#fff;background:#2979ff;cursor:pointer}
button.secondary{width:100%;margin-top:10px;padding:10px;border:1px solid #333b4a;border-radius:7px;font-size:14px;color:#cfd8dc;background:#12151c;cursor:pointer}
button.use{flex:0 0 auto;border:none;border-radius:6px;background:#2e7d32;color:#fff;padding:6px 11px;font-size:13px;cursor:pointer}
button.del{flex:0 0 auto;border:none;border-radius:6px;background:#c62828;color:#fff;padding:6px 11px;font-size:13px;cursor:pointer}
#msg,#fontMsg{margin-top:10px;font-size:14px;color:#80cbc4;white-space:pre-wrap}
.tip{font-size:12px;color:#9aa4b2;margin-top:8px;line-height:1.5}
.item{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:10px 0;border-bottom:1px solid #2a303c}
.item:last-child{border-bottom:none}
.info{min-width:0;flex:1}
.name{font-size:15px;color:#fff;word-break:break-all}
.sub{font-size:12px;color:#9aa4b2;word-break:break-all;margin-top:2px}
.badge{display:inline-block;font-size:11px;padding:2px 6px;border-radius:4px;background:#1d3557;color:#80d8ff;margin-left:6px;vertical-align:middle}
.actions{display:flex;gap:6px;flex-shrink:0}
.prog-wrap{display:none;margin-top:12px;background:#12151c;border-radius:6px;overflow:hidden;height:8px;border:1px solid #2a303c}
.prog-bar{height:100%;width:0%;background:#2979ff;transition:width .1s}
.cur-font{font-size:13px;color:#80d8ff;margin-bottom:10px;padding:8px 10px;border-radius:6px;background:#12151c;border:1px solid #262e3d}
</style>
</head>
<body>
<div class="top-tabs" role="tablist">
  <button type="button" class="top-tab active" data-main="network" onclick="switchMainTab('network')">$mainTabNetwork</button>
  <button type="button" class="top-tab" data-main="fonts" onclick="switchMainTab('fonts')">$mainTabFonts</button>
</div>

<div id="pane-network" class="pane active">
  <div class="card">
    <h2>$hConnect</h2>
    <label>$lProto</label>
    <div class="seg-row" role="tablist">
      <button type="button" class="seg-tab active" data-proto="SMB" onclick="selectProto('SMB')">
        <svg class="seg-chk" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 8.5l3.2 3.2L13 4.8"/></svg>
        <span>$tabSmb</span>
      </button>
      <button type="button" class="seg-tab" data-proto="FTP" onclick="selectProto('FTP')">
        <svg class="seg-chk" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 8.5l3.2 3.2L13 4.8"/></svg>
        <span>$tabFtp</span>
      </button>
      <button type="button" class="seg-tab" data-proto="WEBDAV" onclick="selectProto('WEBDAV')">
        <svg class="seg-chk" viewBox="0 0 16 16" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 8.5l3.2 3.2L13 4.8"/></svg>
        <span>$tabDav</span>
      </button>
    </div>
    <div id="protoDesc" class="proto-desc">$descSmb</div>
    <label id="hostLabel">$lHostSmb</label>
    <input id="host" placeholder="192.168.1.9">
    <div id="portWrap">
      <label>$lPort</label>
      <input id="port" type="number" value="445">
    </div>
    <label>$lUser</label><input id="username">
    <label>$lPass</label><input id="password" type="password">
    <div class="row">
      <button type="button" class="primary" onclick="testAndOpen()">$btnTest</button>
    </div>
    <div class="tip">$tipConnect</div>
    <div id="msg"></div>
  </div>

  <div class="card">
    <h2>$hShortcuts</h2>
    <div id="list">$loadingTxt</div>
  </div>
</div>

<div id="pane-fonts" class="pane">
  <div class="card">
    <h2>$hFontUpload</h2>
    <div class="tip" style="margin-top:0;margin-bottom:14px">$tipFontFmt</div>
    <input id="fontFile" type="file" onchange="onFontFilePicked(this)">
    <button type="button" class="primary" onclick="document.getElementById('fontFile').click()">$btnPickFont</button>
    <div id="progWrap" class="prog-wrap"><div id="progBar" class="prog-bar"></div></div>
    <div id="fontMsg"></div>
  </div>

  <div class="card">
    <h2>$hFontList</h2>
    <div id="curFontBar" class="cur-font">$curFontPre-</div>
    <div id="fontList">$loadingTxt</div>
    <button type="button" class="secondary" onclick="applyFont('')">$btnSysFont</button>
  </div>
</div>

<script>
let currentProto = 'SMB';
function esc(s){
  return String(s||'').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
}
function switchMainTab(tab){
  document.querySelectorAll('.top-tab').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.main === tab);
  });
  document.getElementById('pane-network').classList.toggle('active', tab === 'network');
  document.getElementById('pane-fonts').classList.toggle('active', tab === 'fonts');
  if(tab === 'fonts'){ loadFonts(); } else { loadState(); }
}
function selectProto(p){
  currentProto = p;
  document.querySelectorAll('.seg-tab').forEach(btn => {
    btn.classList.toggle('active', btn.dataset.proto === p);
  });
  const desc = document.getElementById('protoDesc');
  const hl = document.getElementById('hostLabel');
  const h = document.getElementById('host');
  const pw = document.getElementById('portWrap');
  const pt = document.getElementById('port');
  if(p === 'SMB'){
    desc.innerText = '$descSmb';
    hl.innerText = '$lHostSmb';
    h.placeholder = '192.168.1.9';
    pw.style.display = 'block';
    pt.value = '445';
  } else if(p === 'FTP'){
    desc.innerText = '$descFtp';
    hl.innerText = '$lHostFtp';
    h.placeholder = '192.168.1.9';
    pw.style.display = 'block';
    pt.value = '21';
  } else {
    desc.innerText = '$descDav';
    hl.innerText = '$lHostDav';
    h.placeholder = 'http://192.168.1.9:5244/dav';
    pw.style.display = 'none';
  }
}
async function testAndOpen(){
  const p = currentProto;
  document.getElementById('msg').style.color = '#ffa726';
  document.getElementById('msg').innerText = '$testingPre' + p + '$testingPost';
  const r = await fetch('/api/test-and-open',{
    method:'POST',
    body:JSON.stringify({
      type: p,
      host: document.getElementById('host').value,
      port: parseInt(document.getElementById('port').value || '0'),
      username: document.getElementById('username').value,
      password: document.getElementById('password').value
    })
  });
  const d = await r.json();
  document.getElementById('msg').style.color = d.success ? '#80cbc4' : '#ef9a9a';
  document.getElementById('msg').innerText = d.success ? (d.message + '$openedMsg') : d.message;
}
async function delItemBtn(btn){
  const id = btn.getAttribute('data-id') || '';
  if(!id) return;
  await fetch('/api/delete',{method:'POST',body:JSON.stringify({id})});
  loadState();
}
async function loadState(){
  const r = await fetch('/api/state');
  const d = await r.json();
  const el = document.getElementById('list');
  if(!d.shortcuts || !d.shortcuts.length){ el.innerText = '$emptyTxt'; return; }
  el.innerHTML = d.shortcuts.map(x =>
    '<div class="item"><div class="info"><div class="name">' + esc(x.name) + '</div><div class="sub">' + esc(x.type) + ' · ' + esc(x.displaySubtitle || x.path) + '</div></div>' +
    '<div class="actions"><button type="button" class="del" data-id="' + esc(x.id) + '" onclick="delItemBtn(this)">$delTxt</button></div></div>'
  ).join('');
}

function setFontMsg(text, color){
  const el = document.getElementById('fontMsg');
  el.style.color = color || '#80cbc4';
  el.innerText = text;
}
function onFontFilePicked(input){
  const file = input.files && input.files[0];
  if(!file) return;
  input.value = '';
  const lower = file.name.toLowerCase();
  if(!lower.endsWith('.ttf') && !lower.endsWith('.otf') && !lower.endsWith('.ttc')){
    setFontMsg('$errFontExt', '#ef9a9a');
    return;
  }
  if(file.size > 50 * 1024 * 1024){
    setFontMsg('$errFontSize', '#ef9a9a');
    return;
  }
  const progWrap = document.getElementById('progWrap');
  const progBar = document.getElementById('progBar');
  progWrap.style.display = 'block';
  progBar.style.width = '0%';
  setFontMsg('$uploadingTxt' + file.name + ' (0%)', '#ffa726');

  const xhr = new XMLHttpRequest();
  xhr.open('POST', '/api/font-upload?name=' + encodeURIComponent(file.name), true);
  xhr.setRequestHeader('Content-Type', 'application/octet-stream');
  xhr.upload.onprogress = function(e){
    if(e.lengthComputable){
      const pct = Math.round((e.loaded / e.total) * 100);
      progBar.style.width = pct + '%';
      setFontMsg('$uploadingTxt' + file.name + ' (' + pct + '%)', '#ffa726');
    }
  };
  xhr.onload = function(){
    progWrap.style.display = 'none';
    try{
      const d = JSON.parse(xhr.responseText);
      setFontMsg(d.message, d.success ? '#80cbc4' : '#ef9a9a');
    }catch(e){
      setFontMsg('HTTP ' + xhr.status, '#ef9a9a');
    }
    loadFonts();
  };
  xhr.onerror = function(){
    progWrap.style.display = 'none';
    setFontMsg('$errNet', '#ef9a9a');
  };
  xhr.send(file);
}
async function applyFont(fileName){
  const r = await fetch('/api/font-apply', {
    method: 'POST',
    body: JSON.stringify({ fileName: fileName, target: 'CN' })
  });
  const d = await r.json();
  setFontMsg(d.message, d.success ? '#80cbc4' : '#ef9a9a');
  loadFonts();
}
function applyFontBtn(btn){
  applyFont(btn.getAttribute('data-name') || '');
}
async function deleteFontBtn(btn){
  const fileName = btn.getAttribute('data-name') || '';
  if(!fileName) return;
  const r = await fetch('/api/font-delete', {
    method: 'POST',
    body: JSON.stringify({ fileName: fileName })
  });
  const d = await r.json();
  setFontMsg(d.message, '#80cbc4');
  loadFonts();
}
async function loadFonts(){
  const r = await fetch('/api/fonts');
  const d = await r.json();
  document.getElementById('curFontBar').innerText = '$curFontPre' + (d.cnActiveLabel || '-');
  const el = document.getElementById('fontList');
  if(!d.fonts || !d.fonts.length){
    el.innerText = '$emptyFontTxt';
    return;
  }
  el.innerHTML = d.fonts.map(f => {
    const badge = f.isCnActive ? '<span class="badge">$activeTag</span>' : '';
    const useBtn = f.isCnActive ? '' : '<button type="button" class="use" data-name="' + esc(f.fileName) + '" onclick="applyFontBtn(this)">$btnUse</button>';
    return '<div class="item"><div class="info"><div class="name">' + esc(f.displayName) + badge + '</div><div class="sub">' + esc(f.fileName) + ' · ' + esc(f.sizeText) + '</div></div>' +
      '<div class="actions">' + useBtn + '<button type="button" class="del" data-name="' + esc(f.fileName) + '" onclick="deleteFontBtn(this)">$delTxt</button></div></div>';
  }).join('');
}
loadState();
</script>
</body>
</html>
""".trimIndent()
    }

    companion object {
        fun getLocalLanIp(): String? {
            return try {
                val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
                var fallback: String? = null
                while (ifaces.hasMoreElements()) {
                    val ni = ifaces.nextElement()
                    if (!ni.isUp || ni.isLoopback) continue
                    val addrs = ni.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            val ip = addr.hostAddress ?: continue
                            if (ip.startsWith("192.168.") || ip.startsWith("10.")) return ip
                            fallback = ip
                        }
                    }
                }
                fallback
            } catch (_: Exception) {
                null
            }
        }

        fun generateQrBitmap(content: String, sizePx: Int): Bitmap {
            return AppAboutManager.renderUniformQrBitmap(content, sizePx)
        }
    }
}
