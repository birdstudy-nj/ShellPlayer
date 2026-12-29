package com.mytv.player

import android.os.Build
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object PlaybackDebugRecorder {

    private const val MAX_SESSIONS = 6
    private const val MAX_LINES_PER_SESSION = 800
    private const val AUTO_SMOOTH_PLAY_STOP_MS = 5_000L
    private const val AUTO_MAX_DURATION_MS = 60_000L
    private const val MANUAL_MAX_DURATION_MS = 5 * 60_000L

    data class StatusSnapshot(
        val isRecording: Boolean,
        val isManual: Boolean,
        val activeTrigger: String,
        val activeElapsedSec: Int,
        val activeLines: Int,
        val totalSessions: Int
    )

    private class DebugSession(
        val id: Int,
        val trigger: String,
        val isManual: Boolean,
        val startedAtWallMs: Long,
        val startedAtMonoMs: Long,
        val deviceInfo: String,
        @Volatile var mediaInfo: String
    ) {
        @Volatile var endedAtMonoMs: Long = -1L
        @Volatile var endReasonZh: String = ""
        @Volatile var endReasonEn: String = ""
        val lines = mutableListOf<String>()

        fun isActive(): Boolean = endedAtMonoMs < 0L

        fun endReason(zh: Boolean): String = if (zh) endReasonZh else endReasonEn

        fun elapsedMs(nowMono: Long = SystemClock.elapsedRealtime()): Long {
            val end = if (endedAtMonoMs >= 0L) endedAtMonoMs else nowMono
            return (end - startedAtMonoMs).coerceAtLeast(0L)
        }
    }

    private val lock = Any()
    private val sessions = ArrayDeque<DebugSession>()
    private val nextSessionId = AtomicInteger(1)
    private val wallFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    @Volatile private var activeSession: DebugSession? = null

    // 自动录制「正常播放满 5 秒」检测状态
    private var smoothAnchorMonoMs: Long = -1L
    private var smoothAnchorPosMs: Int = -1
    private var lastTickPosMs: Int = -1
    private var lastTickMonoMs: Long = -1L
    private var lastHeartbeatMonoMs: Long = 0L

    // 内置诊断网页服务器（仅在打开调试卡片时运行）
    private val serverLock = Any()
    private var serverSocket: ServerSocket? = null
    private val serverRunning = AtomicBoolean(false)
    private var serverPort: Int = 18088

    fun isRecording(): Boolean = activeSession != null

    fun isManualRecording(): Boolean = activeSession?.isManual == true

    fun startAutoSession(trigger: String, mediaInfo: String) {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = activeSession
            if (cur != null && cur.isManual) {
                appendLineLocked(cur, nowMono, "EVENT", "auto_trigger=$trigger")
                if (mediaInfo.isNotBlank()) cur.mediaInfo = mediaInfo
                return
            }
            if (cur != null) {
                finishSessionLocked(
                    cur,
                    nowMono,
                    reasonZh = "新事件覆盖($trigger)",
                    reasonEn = "Superseded by ($trigger)"
                )
            }
            val s = createSessionLocked(trigger, isManual = false, mediaInfo = mediaInfo, nowMono = nowMono)
            appendLineLocked(s, nowMono, "START", "mode=AUTO trigger=$trigger")
        }
    }

    fun startManualSession(mediaInfo: String) {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = activeSession
            if (cur != null) {
                finishSessionLocked(
                    cur,
                    nowMono,
                    reasonZh = "切换至手动录制",
                    reasonEn = "Switched to manual recording"
                )
            }
            val s = createSessionLocked(
                trigger = I18n.t("手动录制", "Manual"),
                isManual = true,
                mediaInfo = mediaInfo,
                nowMono = nowMono
            )
            appendLineLocked(s, nowMono, "START", "mode=MANUAL")
        }
    }

    fun stopManualSession(): Boolean {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = activeSession ?: return false
            if (!cur.isManual) return false
            finishSessionLocked(
                cur,
                nowMono,
                reasonZh = "手动结束",
                reasonEn = "Stopped manually"
            )
            return true
        }
    }

    fun stopActiveSession(reasonZh: String, reasonEn: String = reasonZh) {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = activeSession ?: return
            finishSessionLocked(cur, nowMono, reasonZh, reasonEn)
        }
    }

    fun updateMediaInfo(mediaInfo: String) {
        if (mediaInfo.isBlank()) return
        synchronized(lock) {
            activeSession?.mediaInfo = mediaInfo
        }
    }

    fun clearAll() {
        synchronized(lock) {
            activeSession = null
            sessions.clear()
            resetSmoothStateLocked()
        }
    }

    fun log(tag: String, detail: String = "") {
        val cur = activeSession ?: return
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (activeSession !== cur || !cur.isActive()) return
            appendLineLocked(cur, nowMono, tag, detail)
        }
    }

    fun resetSmoothTimer() {
        synchronized(lock) {
            smoothAnchorMonoMs = -1L
            smoothAnchorPosMs = -1
            lastTickPosMs = -1
            lastTickMonoMs = -1L
        }
    }

    /**
     * 播放器周期心跳（约每 500ms 调用一次）：
     * - 每 1 秒记录 1 条进度/缓冲/代理快照
     * - 自动录制模式下，持续监测播放进度顺畅推进满 5 秒后自动收尾；或超时 60 秒兜底结束
     */
    fun onPlaybackTick(
        posMs: Int,
        durMs: Int,
        playing: Boolean,
        canCountSmoothPlay: Boolean,
        resumeStateTag: String,
        tracksSummary: String,
        proxySummary: String
    ) {
        val cur = activeSession ?: return
        val nowMono = SystemClock.elapsedRealtime()

        synchronized(lock) {
            if (activeSession !== cur || !cur.isActive()) return

            if (nowMono - lastHeartbeatMonoMs >= 950L) {
                lastHeartbeatMonoMs = nowMono
                val posStr = if (posMs >= 0) MediaFormats.formatDuration(posMs.toLong()) else "--:--"
                val durStr = if (durMs > 0) MediaFormats.formatDuration(durMs.toLong()) else "--:--"
                val stTag = if (playing) "PLAY" else "PAUSE"
                appendLineLocked(
                    cur,
                    nowMono,
                    "TICK",
                    "pos=$posStr/$durStr[$stTag] $resumeStateTag trk=$tracksSummary | $proxySummary"
                )
            }

            val elapsed = nowMono - cur.startedAtMonoMs
            if (cur.isManual) {
                if (elapsed >= MANUAL_MAX_DURATION_MS) {
                    finishSessionLocked(
                        cur,
                        nowMono,
                        reasonZh = "达到5分钟上限自动结束",
                        reasonEn = "Auto-stopped at 5m limit"
                    )
                }
                return
            }

            if (elapsed >= AUTO_MAX_DURATION_MS) {
                finishSessionLocked(
                    cur,
                    nowMono,
                    reasonZh = "达到60秒上限自动结束(期间未满5秒顺畅播放)",
                    reasonEn = "Auto-stopped at 60s limit (no 5s smooth playback)"
                )
                return
            }

            if (playing && canCountSmoothPlay && posMs > 0) {
                if (lastTickPosMs < 0) {
                    lastTickPosMs = posMs
                    lastTickMonoMs = nowMono
                    smoothAnchorMonoMs = -1L
                    smoothAnchorPosMs = -1
                } else {
                    val deltaPos = posMs - lastTickPosMs
                    val deltaWall = nowMono - lastTickMonoMs
                    if (deltaPos in 1..2_500 && deltaWall <= 1_500L) {
                        if (smoothAnchorMonoMs < 0L) {
                            smoothAnchorMonoMs = lastTickMonoMs
                            smoothAnchorPosMs = lastTickPosMs
                        }
                        lastTickPosMs = posMs
                        lastTickMonoMs = nowMono
                        val smoothWallMs = nowMono - smoothAnchorMonoMs
                        val smoothMediaMs = posMs - smoothAnchorPosMs
                        if (smoothWallMs >= AUTO_SMOOTH_PLAY_STOP_MS && smoothMediaMs >= 4_000) {
                            finishSessionLocked(
                                cur,
                                nowMono,
                                reasonZh = "正常播放满5秒自动结束",
                                reasonEn = "Auto-stopped after 5s smooth playback"
                            )
                        }
                    } else if (deltaPos != 0) {
                        // 发生跳转，或停滞超时后的首次推进：重新起算，绝不把卡顿时间算进顺畅时长
                        lastTickPosMs = posMs
                        lastTickMonoMs = nowMono
                        smoothAnchorMonoMs = -1L
                        smoothAnchorPosMs = -1
                    } else if (deltaWall >= 1_500L) {
                        // 进度停滞超过 1.5 秒：打断顺畅计时并推进基准时间戳
                        smoothAnchorMonoMs = -1L
                        smoothAnchorPosMs = -1
                        lastTickMonoMs = nowMono
                    }
                }
            } else {
                smoothAnchorMonoMs = -1L
                smoothAnchorPosMs = -1
                lastTickPosMs = -1
                lastTickMonoMs = -1L
            }
        }
    }

    fun statusSnapshot(): StatusSnapshot {
        val nowMono = SystemClock.elapsedRealtime()
        synchronized(lock) {
            val cur = activeSession
            return StatusSnapshot(
                isRecording = cur != null,
                isManual = cur?.isManual == true,
                activeTrigger = cur?.trigger ?: "",
                activeElapsedSec = if (cur != null) (cur.elapsedMs(nowMono) / 1000L).toInt() else 0,
                activeLines = cur?.lines?.size ?: 0,
                totalSessions = sessions.size
            )
        }
    }

    private fun createSessionLocked(
        trigger: String,
        isManual: Boolean,
        mediaInfo: String,
        nowMono: Long
    ): DebugSession {
        resetSmoothStateLocked()
        val s = DebugSession(
            id = nextSessionId.getAndIncrement(),
            trigger = trigger,
            isManual = isManual,
            startedAtWallMs = System.currentTimeMillis(),
            startedAtMonoMs = nowMono,
            deviceInfo = buildDeviceInfo(),
            mediaInfo = mediaInfo
        )
        sessions.addFirst(s)
        while (sessions.size > MAX_SESSIONS) {
            sessions.removeLast()
        }
        activeSession = s
        return s
    }

    private fun resetSmoothStateLocked() {
        smoothAnchorMonoMs = -1L
        smoothAnchorPosMs = -1
        lastTickPosMs = -1
        lastTickMonoMs = -1L
        lastHeartbeatMonoMs = 0L
    }

    private fun appendLineLocked(session: DebugSession, nowMono: Long, tag: String, detail: String) {
        if (session.lines.size >= MAX_LINES_PER_SESSION) {
            if (session.lines.size == MAX_LINES_PER_SESSION) {
                session.lines.add("[MAX_LINES_REACHED]")
            }
            return
        }
        val sec = (nowMono - session.startedAtMonoMs).coerceAtLeast(0L) / 1000.0
        val line = if (detail.isBlank()) {
            String.format(Locale.US, "[+%06.2fs] %s", sec, tag)
        } else {
            String.format(Locale.US, "[+%06.2fs] %s | %s", sec, tag, detail)
        }
        session.lines.add(line)
    }

    private fun finishSessionLocked(
        session: DebugSession,
        nowMono: Long,
        reasonZh: String,
        reasonEn: String
    ) {
        if (!session.isActive()) return
        appendLineLocked(session, nowMono, "STOP", reasonEn)
        session.endedAtMonoMs = nowMono
        session.endReasonZh = reasonZh
        session.endReasonEn = reasonEn
        if (activeSession === session) {
            activeSession = null
        }
        resetSmoothStateLocked()
    }

    private fun buildDeviceInfo(): String {
        val heapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        return "App=v${BuildConfig.VERSION_NAME} | Device=${Build.MANUFACTURER} ${Build.MODEL} | Android=${Build.VERSION.RELEASE}(API ${Build.VERSION.SDK_INT}) | Heap=${heapMb}MB"
    }

    fun exportAllPlainText(zh: Boolean = I18n.isChinese()): String {
        val nowMono = SystemClock.elapsedRealtime()
        val snap = synchronized(lock) {
            sessions.map { s ->
                val stateStr = if (s.isActive()) {
                    if (zh) "录制中(进行中)" else "Recording (Active)"
                } else {
                    s.endReason(zh)
                }
                val wallStr = wallFmt.format(Date(s.startedAtWallMs))
                val durSec = s.elapsedMs(nowMono) / 1000.0
                val header = buildString {
                    append("========== Session #").append(s.id)
                    append(" [").append(s.trigger).append("] ==========\n")
                    append("Time: ").append(wallStr)
                    append(" | Duration: ").append(String.format(Locale.US, "%.1fs", durSec))
                    append(" | Status: ").append(stateStr).append("\n")
                    append("Env: ").append(s.deviceInfo).append("\n")
                    append("Media: ").append(s.mediaInfo).append("\n")
                }
                header + s.lines.joinToString("\n")
            }
        }
        if (snap.isEmpty()) {
            val emptyMsg = if (zh) "(暂无录制记录)" else "(No diagnostic logs recorded yet)"
            return "ShellPlayer Debug Log\n${buildDeviceInfo()}\n$emptyMsg"
        }
        return snap.joinToString("\n\n")
    }

    // ==================== 局域网诊断网页服务器 ====================

    fun startWebServer(): String? {
        synchronized(serverLock) {
            if (serverRunning.get() && serverSocket != null) {
                return buildDebugUrl()
            }
            return try {
                val ss = try {
                    ServerSocket(18088)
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
                            Thread({ handleHttpClient(client) }, "ShellDebugHttp").start()
                        } catch (_: Exception) {
                            if (!serverRunning.get()) break
                        }
                    }
                }, "ShellDebugAccept").start()
                buildDebugUrl()
            } catch (_: Exception) {
                null
            }
        }
    }

    fun stopWebServer() {
        synchronized(serverLock) {
            serverRunning.set(false)
            try { serverSocket?.close() } catch (_: Exception) {}
            serverSocket = null
        }
    }

    private fun buildDebugUrl(): String {
        val ip = WebConfigServer.getLocalLanIp() ?: "127.0.0.1"
        return "http://$ip:$serverPort/debug"
    }

    private fun handleHttpClient(socket: Socket) {
        try {
            socket.soTimeout = 12_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase(Locale.ROOT)
            val rawTarget = parts[1]
            val path = rawTarget.substringBefore("?")
            val query = rawTarget.substringAfter("?", "")

            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
            }

            if (method != "GET") {
                sendResponse(output, "405 Method Not Allowed", "text/plain; charset=utf-8", "Method Not Allowed")
                return
            }

            val zh = when {
                query.contains("lang=en", ignoreCase = true) -> false
                query.contains("lang=zh", ignoreCase = true) -> true
                else -> I18n.isChinese()
            }

            when (path) {
                "/", "/debug" -> {
                    sendResponse(output, "200 OK", "text/html; charset=utf-8", renderDebugHtml(zh))
                }
                "/debug.txt" -> {
                    val txt = exportAllPlainText(zh)
                    sendResponse(
                        output,
                        "200 OK",
                        "text/plain; charset=utf-8",
                        txt,
                        extraHeaders = "Content-Disposition: attachment; filename=\"shellplayer_debug.txt\"\r\n"
                    )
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

    private fun readAsciiLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) return if (baos.size() == 0) null else baos.toString("ISO-8859-1")
            if (b == '\n'.code) break
            if (b != '\r'.code) baos.write(b)
        }
        return baos.toString("ISO-8859-1")
    }

    private fun sendResponse(
        output: OutputStream,
        status: String,
        contentType: String,
        body: String,
        extraHeaders: String = ""
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Cache-Control: no-store\r\n" +
            extraHeaders +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun escapeHtml(raw: String): String {
        val sb = StringBuilder(raw.length + 16)
        for (c in raw) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&#39;")
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun renderDebugHtml(zh: Boolean): String {
        val htmlLang = if (zh) "zh-CN" else "en"
        val curLangParam = if (zh) "zh" else "en"
        val altLangHref = if (zh) "/debug?lang=en" else "/debug?lang=zh"
        val altLangLabel = if (zh) "English" else "中文"

        val title = if (zh) "外壳播放器 · 播放诊断日志" else "ShellPlayer · Playback Diagnostics"
        val btnCopy = if (zh) "一键复制全部日志" else "Copy All Logs"
        val btnDownload = if (zh) "下载 .txt" else "Download .txt"
        val btnRefresh = if (zh) "刷新" else "Refresh"
        val copiedMsg = if (zh) "已复制到剪贴板，直接粘贴发送即可！" else "Copied to clipboard! Paste to share."
        val copyFailMsg = if (zh) "自动复制受限，请长按下方日志全选复制。" else "Auto-copy blocked; please select and copy the log below."
        val tipTxt = if (zh) {
            "可将复制的日志发送给开发者，快速定位黑屏、卡顿或 Seek 异常原因。"
        } else {
            "Share these diagnostic logs to troubleshoot black screens, stalls, or seek issues."
        }
        val logSectionTitle = if (zh) "诊断时间轴（最新记录在前）" else "Diagnostic Timeline (Newest First)"

        val allText = exportAllPlainText(zh)
        val escapedAll = escapeHtml(allText)
        val snap = statusSnapshot()
        val badgeText = if (snap.isRecording) {
            if (zh) {
                "● 正在录制 (${snap.activeTrigger} · ${snap.activeElapsedSec}s)"
            } else {
                "● Recording (${snap.activeTrigger} · ${snap.activeElapsedSec}s)"
            }
        } else {
            if (zh) {
                "共保存 ${snap.totalSessions} 段记录"
            } else {
                "${snap.totalSessions} session(s) saved"
            }
        }

        return """
<!DOCTYPE html>
<html lang="$htmlLang">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>$title</title>
<style>
body{background:#0f1115;color:#f5f7fa;font-family:-apple-system,BlinkMacSystemFont,sans-serif;margin:0;padding:14px}
.card{background:#1b1f27;border:1px solid #2a303c;border-radius:10px;padding:14px;margin-bottom:12px}
.hdr{display:flex;align-items:center;justify-content:space-between;gap:10px;margin-bottom:8px}
h2{margin:0;font-size:18px;color:#fff}
a.lang{flex:0 0 auto;padding:5px 10px;border-radius:6px;border:1px solid #334155;background:#12161f;color:#90caf9;font-size:12px;text-decoration:none}
.meta{font-size:12px;color:#9aa4b2;margin-bottom:10px;word-break:break-all}
.badge{display:inline-block;padding:3px 8px;border-radius:4px;font-size:12px;background:${if (snap.isRecording) "#2e7d32" else "#26354d"};color:#fff;margin-bottom:8px}
.row{display:flex;gap:8px;flex-wrap:wrap}
button,a.btn{flex:1;min-width:96px;text-align:center;text-decoration:none;padding:10px 12px;border:none;border-radius:6px;font-size:14px;color:#fff;background:#2979ff;cursor:pointer;box-sizing:border-box}
button.sec,a.sec{background:#2a3444}
#toast{margin-top:8px;font-size:13px;color:#80cbc4;min-height:18px}
.sec-title{font-size:13px;color:#9aa4b2;margin:0 0 8px}
pre{margin:0;padding:12px;background:#101319;border:1px solid #252b36;border-radius:8px;color:#cfd8dc;font-size:11.5px;line-height:1.45;overflow-x:auto;white-space:pre-wrap;word-break:break-all;font-family:ui-monospace,SFMono-Regular,Menlo,monospace}
</style>
</head>
<body>
<div class="card">
  <div class="hdr">
    <h2>$title</h2>
    <a class="lang" href="$altLangHref">$altLangLabel</a>
  </div>
  <div class="badge">${escapeHtml(badgeText)}</div>
  <div class="meta">${escapeHtml(buildDeviceInfo())}</div>
  <div class="row">
    <button onclick="copyAll()">$btnCopy</button>
    <a class="btn sec" href="/debug.txt?lang=$curLangParam">$btnDownload</a>
    <button class="sec" onclick="location.reload()">$btnRefresh</button>
  </div>
  <div id="toast">$tipTxt</div>
</div>
<div class="card">
  <div class="sec-title">$logSectionTitle</div>
  <pre id="logBox">$escapedAll</pre>
</div>
<script>
function copyAll(){
  const text = document.getElementById('logBox').innerText;
  const toast = document.getElementById('toast');
  function fallbackCopy(){
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.top = '-9999px';
    document.body.appendChild(ta);
    ta.focus();
    ta.select();
    let ok = false;
    try { ok = document.execCommand('copy'); } catch(e) {}
    document.body.removeChild(ta);
    toast.style.color = ok ? '#80cbc4' : '#ffa726';
    toast.innerText = ok ? '$copiedMsg' : '$copyFailMsg';
  }
  if (navigator.clipboard && navigator.clipboard.writeText) {
    navigator.clipboard.writeText(text).then(function(){
      toast.style.color = '#80cbc4';
      toast.innerText = '$copiedMsg';
    }).catch(fallbackCopy);
  } else {
    fallbackCopy();
  }
}
</script>
</body>
</html>
""".trimIndent()
    }
}
