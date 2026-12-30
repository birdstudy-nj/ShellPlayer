package com.mytv.player

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class WebConfigServer(
    private val context: Context,
    private val onDataChanged: () -> Unit,
    private val onOpenRemoteOnTv: (ShortcutItem) -> Unit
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
            socket.soTimeout = 15_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0 && line.substring(0, colon).trim().equals("content-length", true)) {
                    contentLength = line.substring(colon + 1).trim().toIntOrNull() ?: 0
                }
            }

            val bodyStr = if (contentLength > 0 && contentLength < 256 * 1024) {
                val buf = ByteArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = input.read(buf, read, contentLength - read)
                    if (n <= 0) break
                    read += n
                }
                String(buf, 0, read, Charsets.UTF_8)
            } else ""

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
                    val id = JSONObject(bodyStr).optString("id")
                    if (id.isNotBlank()) {
                        AppStore.deleteShortcut(context, id)
                        onDataChanged()
                    }
                    sendResponse(output, "200 OK", "application/json; charset=utf-8", """{"ok":true}""")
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
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun renderHtml(): String {
        val zh = I18n.isChinese()
        val htmlLang = if (zh) "zh-CN" else "en"
        val title = if (zh) "外壳播放器 · 手机配置" else "ShellPlayer · Mobile Config"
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
h2{margin:0 0 12px;font-size:18px;color:#fff}
label{display:block;font-size:13px;color:#9aa4b2;margin:10px 0 5px}
input{width:100%;box-sizing:border-box;padding:10px;border-radius:6px;border:1px solid #333b4a;background:#12151c;color:#fff;font-size:15px}
.seg-row{display:flex;gap:8px;margin-top:2px}
.seg-tab{flex:1;display:flex;align-items:center;justify-content:center;gap:5px;padding:10px 6px;border-radius:7px;border:1px solid #333b4a;background:#12151c;color:#9aa4b2;font-size:14px;font-weight:500;cursor:pointer;white-space:nowrap;-webkit-tap-highlight-color:transparent;transition:background .15s,border-color .15s,color .15s}
.seg-tab.active{background:#1d3557;border-color:#2979ff;color:#fff;box-shadow:inset 0 0 0 1px rgba(41,121,255,.35)}
.seg-chk{display:none;width:14px;height:14px;color:#80d8ff;flex-shrink:0}
.seg-tab.active .seg-chk{display:inline-block}
.proto-desc{font-size:12px;color:#9aa4b2;margin:6px 0 4px;line-height:1.4}
.row{display:flex;gap:10px;margin-top:14px}
button.primary{flex:1;padding:11px;border:none;border-radius:6px;font-size:15px;color:#fff;background:#2979ff;cursor:pointer}
button.del{flex:0 0 auto;border:none;border-radius:6px;background:#c62828;color:#fff;padding:6px 12px;font-size:13px;cursor:pointer}
#msg{margin-top:10px;font-size:14px;color:#80cbc4;white-space:pre-wrap}
.tip{font-size:12px;color:#9aa4b2;margin-top:8px;line-height:1.45}
.item{display:flex;align-items:center;justify-content:space-between;padding:8px 0;border-bottom:1px solid #2a303c}
.sub{font-size:12px;color:#9aa4b2;word-break:break-all}
</style>
</head>
<body>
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

<script>
let currentProto = 'SMB';
function esc(s){
  return String(s||'').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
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
async function delItem(id){
  await fetch('/api/delete',{method:'POST',body:JSON.stringify({id})});
  loadState();
}
async function loadState(){
  const r = await fetch('/api/state');
  const d = await r.json();
  const el = document.getElementById('list');
  if(!d.shortcuts.length){ el.innerText = '$emptyTxt'; return; }
  el.innerHTML = d.shortcuts.map(x =>
    '<div class="item"><div><div>' + esc(x.name) + '</div><div class="sub">' + esc(x.type) + ' · ' + esc(x.displaySubtitle || x.path) + '</div></div>' +
    '<button type="button" class="del" onclick="delItem(\'' + esc(x.id) + '\')">$delTxt</button></div>'
  ).join('');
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
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
            val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.RGB_565)
            for (x in 0 until sizePx) {
                for (y in 0 until sizePx) {
                    bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
                }
            }
            return bmp
        }
    }
}
