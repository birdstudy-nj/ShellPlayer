package com.mytv.player

import android.content.Context
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object AdaptiveCacheProxy {

    private const val CHUNK_SIZE = 512 * 1024       // 保持 512KB 块大小（1MB = 2 块）
    private const val STREAM_SUB_READ = 32 * 1024   // 32KB 渐进吐出，Seek 后首批数据毫秒级返回
    private const val MAX_CONSECUTIVE_ZERO_READS = 10
    private const val SOFT_PREEMPT_ABORT_MS = 350L  // 软抢占宽限期：超时未响应才强行 abort 断连

    private data class RangeParseResult(
        val isRangeRequest: Boolean,
        val valid: Boolean,
        val start: Long,
        val end: Long
    )

    private var serverSocket: ServerSocket? = null
    private var port: Int = -1
    private val running = AtomicBoolean(false)
    private val clientPool = Executors.newCachedThreadPool()

    @Volatile
    private var activeSession: StreamSession? = null

    @Volatile
    private var lastHttpExchange: String = ""

    @Synchronized
    fun ensureStarted(): Int {
        if (running.get() && port > 0) return port
        val ss = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        serverSocket = ss
        port = ss.localPort
        running.set(true)
        Thread({
            while (running.get()) {
                try {
                    val client = ss.accept()
                    clientPool.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!running.get()) break
                }
            }
        }, "ShellProxyAccept").start()
        return port
    }

    fun startSession(
        context: Context,
        source: MediaSource,
        filePath: String,
        fileName: String,
        fileLength: Long,
        sniffer: MkvLiveSubtitleSniffer? = null,
        initialLowPrefetch: Boolean = false,
        onAlert: (String) -> Unit
    ): String {
        stopCurrentSession()
        lastHttpExchange = ""
        val p = ensureStarted()
        val token = UUID.randomUUID().toString().replace("-", "")
        val settings = AppStore.getSettings(context)
        val t1Mb = CacheConfigHelper.effectiveTier1Mb(settings)
        val t2Mb = CacheConfigHelper.effectiveTier2Mb(settings)
        val t3Mb = CacheConfigHelper.effectiveTier3Mb(settings)

        val session = StreamSession(
            token = token,
            context = context.applicationContext,
            source = source,
            filePath = filePath,
            fileName = fileName,
            totalLength = fileLength,
            configuredUsbPath = settings.usbCachePath,
            tier1TargetMb = t1Mb,
            tier2TargetMb = t2Mb,
            tier3TargetMb = t3Mb,
            initialSniffer = sniffer,
            initialLowPrefetch = initialLowPrefetch,
            onAlert = onAlert
        )
        activeSession = session
        session.startPrefetch()
        PlaybackDebugRecorder.log(
            "PROXY_START",
            "len=${fileLength / (1024L * 1024L)}M T1=${t1Mb}M T2=${t2Mb}M T3=${t3Mb}M lp=$initialLowPrefetch"
        )
        val encoded = try {
            URLEncoder.encode(fileName, "UTF-8")
        } catch (_: Exception) {
            "video.mkv"
        }
        return "http://127.0.0.1:$p/stream/$token/$encoded"
    }

    fun setLowPrefetchMode(enabled: Boolean) {
        activeSession?.setLowPrefetchMode(enabled)
    }

    fun setLiveSubtitleSniffer(sniffer: MkvLiveSubtitleSniffer?, replayCached: Boolean = true) {
        activeSession?.setSniffer(sniffer, replayCached)
    }

    fun stopCurrentSession() {
        activeSession?.close()
        activeSession = null
    }

    fun reportPlayerBufferingStall() {
        activeSession?.triggerStallUpgrade("播放器缓冲等待")
    }

    fun currentStats(): CacheStats? = activeSession?.snapshotStats()

    fun totalDeliveredBytes(): Long = activeSession?.totalDeliveredBytes() ?: 0L

    fun lastHttpDiag(): String = lastHttpExchange

    fun debugDiag(): String = activeSession?.debugDiag() ?: "Proxy:Idle"

    private fun parseRangeHeader(rangeHeader: String?, total: Long): RangeParseResult {
        if (rangeHeader.isNullOrBlank()) {
            return RangeParseResult(isRangeRequest = false, valid = true, start = 0L, end = total - 1)
        }
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            return RangeParseResult(isRangeRequest = false, valid = true, start = 0L, end = total - 1)
        }
        val spec = trimmed.substring(6).substringBefore(",").trim()
        val dash = spec.indexOf('-')
        if (dash < 0) {
            return RangeParseResult(isRangeRequest = true, valid = false, start = 0L, end = 0L)
        }

        val sPart = spec.substring(0, dash).trim()
        val ePart = spec.substring(dash + 1).trim()

        if (sPart.isEmpty() && ePart.isEmpty()) {
            return RangeParseResult(isRangeRequest = true, valid = false, start = 0L, end = 0L)
        }

        return if (sPart.isNotEmpty()) {
            val parsedStart = sPart.toLongOrNull()
            if (parsedStart == null || parsedStart < 0L || parsedStart >= total) {
                RangeParseResult(isRangeRequest = true, valid = false, start = 0L, end = 0L)
            } else if (ePart.isEmpty()) {
                RangeParseResult(isRangeRequest = true, valid = true, start = parsedStart, end = total - 1)
            } else {
                val parsedEnd = ePart.toLongOrNull()
                if (parsedEnd == null || parsedEnd < parsedStart) {
                    RangeParseResult(isRangeRequest = true, valid = false, start = 0L, end = 0L)
                } else {
                    val clampedEnd = parsedEnd.coerceAtMost(total - 1)
                    RangeParseResult(isRangeRequest = true, valid = true, start = parsedStart, end = clampedEnd)
                }
            }
        } else {
            val suffixLen = ePart.toLongOrNull()
            if (suffixLen == null || suffixLen <= 0L) {
                RangeParseResult(isRangeRequest = true, valid = false, start = 0L, end = 0L)
            } else {
                val start = (total - suffixLen).coerceAtLeast(0L)
                RangeParseResult(isRangeRequest = true, valid = true, start = start, end = total - 1)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var attachedSession: StreamSession? = null
        var myGen = -1L
        try {
            socket.soTimeout = 30_000
            val input = socket.getInputStream()
            val output = socket.getOutputStream()

            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val uriPath = parts[1]

            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }

            val session = activeSession
            if (session == null || !uriPath.startsWith("/stream/${session.token}/")) {
                writeSimpleResponse(output, "404 Not Found", "No active stream")
                return
            }

            val total = session.totalLength
            if (total <= 0L) {
                writeSimpleResponse(output, "500 Internal Server Error", "Invalid media length")
                return
            }

            val rangeHeader = headers["range"]
            val parsedRange = parseRangeHeader(rangeHeader, total)
            if (!parsedRange.valid) {
                lastHttpExchange = "$method(${rangeHeader ?: ""})->416"
                session.recordHttpExchange(method, 416, 0L, isTail = false)
                writeRangeNotSatisfiable(output, total)
                return
            }

            val rangeStart = parsedRange.start
            val rangeEnd = parsedRange.end
            val contentLen = (rangeEnd - rangeStart + 1).coerceAtLeast(0L)
            val mime = MediaFormats.mimeType(session.fileName)

            val forcePartialForLargeFile =
                !parsedRange.isRangeRequest &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                total > Int.MAX_VALUE.toLong()
            val usePartial = parsedRange.isRangeRequest || forcePartialForLargeFile
            val statusCode = if (usePartial) 206 else 200
            lastHttpExchange = "$method(${rangeHeader ?: "no-Range"})->$statusCode@${rangeStart / (1024 * 1024)}M"

            val respHeader = StringBuilder()
            if (usePartial) {
                respHeader.append("HTTP/1.1 206 Partial Content\r\n")
                respHeader.append("Content-Range: bytes $rangeStart-$rangeEnd/$total\r\n")
            } else {
                respHeader.append("HTTP/1.1 200 OK\r\n")
            }
            respHeader.append("Content-Type: $mime\r\n")
            respHeader.append("Accept-Ranges: bytes\r\n")
            respHeader.append("Content-Length: $contentLen\r\n")
            respHeader.append("Connection: close\r\n\r\n")
            output.write(respHeader.toString().toByteArray(Charsets.US_ASCII))
            output.flush()

            if (method == "HEAD") {
                session.recordHttpExchange(method, statusCode, rangeStart, isTail = false)
                return
            }

            if (session.isTailProbe(rangeStart, contentLen)) {
                session.recordHttpExchange(method, statusCode, rangeStart, isTail = true)
                session.serveTailDirectly(rangeStart, contentLen, output)
                return
            }

            session.recordHttpExchange(method, statusCode, rangeStart, isTail = false)
            attachedSession = session
            myGen = session.activateMainClient(socket, rangeStart)

            val buf = ByteArray(64 * 1024)
            var pos = rangeStart
            var remaining = contentLen
            while (remaining > 0 && !session.isClosed() && session.isCurrentMainClient(myGen)) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = session.readAt(myGen, pos, buf, 0, toRead)
                if (n <= 0) break
                output.write(buf, 0, n)
                session.recordClientDelivered(n)
                pos += n
                remaining -= n
            }
            output.flush()
        } catch (_: Exception) {
        } finally {
            if (attachedSession != null && myGen >= 0L) {
                attachedSession.clearMainClient(socket, myGen)
            }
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

    private fun writeSimpleResponse(output: OutputStream, status: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun writeRangeNotSatisfiable(output: OutputStream, total: Long) {
        val header = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
            "Content-Range: bytes */$total\r\n" +
            "Content-Length: 0\r\n" +
            "Connection: close\r\n\r\n"
        output.write(header.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private class StreamSession(
        val token: String,
        private val context: Context,
        private val source: MediaSource,
        private val filePath: String,
        val fileName: String,
        val totalLength: Long,
        private val configuredUsbPath: String,
        private val tier1TargetMb: Int,
        private val tier2TargetMb: Int,
        private val tier3TargetMb: Int,
        initialSniffer: MkvLiveSubtitleSniffer?,
        initialLowPrefetch: Boolean,
        private val onAlert: (String) -> Unit
    ) {
        private val lock = Object()
        private val diskLock = Any()
        private val clientLock = Any()
        private val historyLock = Any()
        private val closed = AtomicBoolean(false)

        private val abortScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "ShellAbortWatch").apply { isDaemon = true }
        }

        @Volatile private var lowPrefetchMode: Boolean = initialLowPrefetch
        private val httpReqCount = AtomicInteger(0)
        private val tailProbeCount = AtomicInteger(0)
        private val netErrorCount = AtomicInteger(0)
        private val streamReuseCount = AtomicInteger(0)
        private val totalDelivered = AtomicLong(0L)
        private val httpHistory = ArrayDeque<String>()
        @Volatile private var lastReadWaitMs: Long = 0L

        @Volatile private var clientSpeedBytesPerSec: Long = 0L
        @Volatile private var clientLastDeliveryMs: Long = 0L
        private var clientWindowBytes: Long = 0L
        private var clientWindowStartMs: Long = System.currentTimeMillis()

        @Volatile private var currentMainGen: Long = 0L
        private var activeMainSocket: Socket? = null

        private var seekGeneration: Long = 0L
        private var fetchingChunkIdx: Long = -1L
        private var activeFetchStream: RandomAccessStream? = null
        private var activeFetchGen: Long = -1L
        private var abortedFetchStream: RandomAccessStream? = null
        private var activeChunkIdx: Long = -1L
        private var activeChunkBuf: ByteArray? = null
        private var activeChunkExpected: Int = 0
        private var activeChunkFilled: Int = 0
        @Volatile private var lastSeekTimeMs: Long = 0L

        private val totalChunks: Long = (totalLength + CHUNK_SIZE - 1) / CHUNK_SIZE

        @Volatile private var sniffer: MkvLiveSubtitleSniffer? = initialSniffer
        private val snifferExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ShellSubSniff").apply { isDaemon = true }
        }

        private val tier1Chunks: Int = (tier1TargetMb * 2).coerceAtLeast(8)
        private val tier2Chunks: Int = (tier2TargetMb * 2).coerceAtLeast(tier1Chunks)

        @Volatile private var tier: Int = 1
        @Volatile private var maxChunks: Int = tier1Chunks
        @Volatile private var lastUpgradeTimeMs: Long = System.currentTimeMillis()
        @Volatile private var playbackStarted: Boolean = false
        @Volatile private var lastAlert: String = ""

        @Volatile private var readChunkCursor: Long = 0L
        @Volatile private var lastReadOffset: Long = 0L

        private val ramChunks = LinkedHashMap<Long, ByteArray>(64, 0.75f, false)

        private var usbFile: File? = null
        private var usbRaf: RandomAccessFile? = null
        private var usbSlotCount: Int = (tier3TargetMb * 2).coerceAtLeast(0)
        private val usbChunkToSlot = LinkedHashMap<Long, Int>(600, 0.75f, false)
        private val usbChunkLen = HashMap<Long, Int>(600)
        private val freeUsbSlots = ArrayDeque<Int>()
        private val pinnedUsbSlots = HashMap<Int, Int>()
        private var nextFreeSlot: Int = 0

        @Volatile private var speedBytesPerSec: Long = 0L
        private var speedWindowBytes: Long = 0L
        private var speedWindowStartMs: Long = System.currentTimeMillis()

        private val tailLock = Any()
        private var tailCacheStart: Long = -1L
        private var tailCacheBytes: ByteArray? = null

        fun isClosed(): Boolean = closed.get()

        fun isCurrentMainClient(gen: Long): Boolean = currentMainGen == gen

        fun totalDeliveredBytes(): Long = totalDelivered.get()

        fun setLowPrefetchMode(enabled: Boolean) {
            synchronized(lock) {
                if (lowPrefetchMode != enabled) {
                    lowPrefetchMode = enabled
                    lock.notifyAll()
                    PlaybackDebugRecorder.log("PROXY_LP", "enabled=$enabled")
                }
            }
        }

        fun recordHttpExchange(method: String, statusCode: Int, rangeStart: Long, isTail: Boolean) {
            val mb = rangeStart / (1024L * 1024L)
            val tag = when {
                isTail -> {
                    tailProbeCount.incrementAndGet()
                    "T${mb}M"
                }
                method == "HEAD" -> {
                    httpReqCount.incrementAndGet()
                    "H:$statusCode"
                }
                else -> {
                    val n = httpReqCount.incrementAndGet()
                    "#$n:${mb}M($statusCode)"
                }
            }
            synchronized(historyLock) {
                httpHistory.addLast(tag)
                while (httpHistory.size > 4) httpHistory.removeFirst()
            }
            PlaybackDebugRecorder.log("HTTP", "$method $statusCode @${mb}M${if (isTail) " [TAIL]" else ""}")
        }

        fun recordClientDelivered(bytes: Int) {
            val now = System.currentTimeMillis()
            totalDelivered.addAndGet(bytes.toLong())
            clientLastDeliveryMs = now
            clientWindowBytes += bytes
            val elapsed = now - clientWindowStartMs
            if (elapsed >= 600) {
                clientSpeedBytesPerSec = (clientWindowBytes * 1000L) / elapsed
                clientWindowBytes = 0L
                clientWindowStartMs = now
            }
        }

        private fun formatCompactRate(bps: Long): String {
            return when {
                bps <= 0L -> "0"
                bps >= 1024L * 1024L -> String.format(Locale.US, "%.1fM/s", bps / (1024.0 * 1024.0))
                else -> String.format(Locale.US, "%.0fK/s", bps / 1024.0)
            }
        }

        fun debugDiag(): String {
            val readMb = lastReadOffset / (1024L * 1024L)
            val totalMb = (totalLength / (1024L * 1024L)).coerceAtLeast(1L)
            val now = System.currentTimeMillis()
            val pullBps = if (now - clientLastDeliveryMs > 1500L) 0L else clientSpeedBytesPerSec
            val lpTag = if (lowPrefetchMode) ",LP" else ""

            val (sGen, fetchStr, cachedChunks, capChunks) = synchronized(lock) {
                val fStr = if (fetchingChunkIdx >= 0) {
                    val kb = if (activeChunkIdx == fetchingChunkIdx) activeChunkFilled / 1024 else 0
                    "C$fetchingChunkIdx(${kb}K)"
                } else {
                    "IDLE"
                }
                val cnt = if (tier == 3 && usbRaf != null) usbChunkToSlot.size else ramChunks.size
                Quad(seekGeneration, fStr, cnt, maxChunks)
            }

            val hist = synchronized(historyLock) {
                if (httpHistory.isEmpty()) "-" else httpHistory.joinToString(">")
            }

            return "Read:${readMb}/${totalMb}M(+${formatCompactRate(pullBps)}) | Fetch:$fetchStr | Buf:$cachedChunks/${capChunks}c | W:${lastReadWaitMs}ms | #${httpReqCount.get()}(T${tailProbeCount.get()},S$sGen,R${streamReuseCount.get()},E${netErrorCount.get()}$lpTag) [$hist]"
        }

        private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

        fun activateMainClient(socket: Socket, rangeStart: Long): Long {
            val gen: Long
            val prev: Socket?
            synchronized(clientLock) {
                gen = currentMainGen + 1L
                currentMainGen = gen
                prev = activeMainSocket
                activeMainSocket = socket
            }
            if (prev != null && prev !== socket) {
                try { prev.close() } catch (_: Exception) {}
            }
            val watchTarget = synchronized(lock) {
                scheduleTargetPositionLocked(rangeStart, forcePreempt = true)
            }
            scheduleSoftPreemptAbort(watchTarget)
            return gen
        }

        fun clearMainClient(socket: Socket, gen: Long) {
            synchronized(clientLock) {
                if (currentMainGen == gen && activeMainSocket === socket) {
                    activeMainSocket = null
                }
            }
        }

        /**
         * 软抢占：递增 seekGeneration 通知后台线程尽快切到新目标位置，
         * 优先等待当前 32KB 子块读完后直接复用原连接 seek()；仅在超时阻塞时由看门狗兜底 abort()。
         */
        private fun scheduleTargetPositionLocked(offset: Long, forcePreempt: Boolean): Pair<RandomAccessStream, Long>? {
            val targetChunk = (offset / CHUNK_SIZE).coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            val prevCursor = readChunkCursor
            readChunkCursor = targetChunk
            lastReadOffset = offset
            if (targetChunk >= 4) playbackStarted = true

            val alreadyCached = hasChunkLocked(targetChunk)
            val isFetchingTarget = (fetchingChunkIdx == targetChunk)

            var watchTarget: Pair<RandomAccessStream, Long>? = null
            if (!alreadyCached && !isFetchingTarget) {
                val fetchingOther = (fetchingChunkIdx != -1L)
                val jumpedFar = fetchingOther &&
                    (targetChunk < fetchingChunkIdx || targetChunk > fetchingChunkIdx + 1)

                if (forcePreempt || jumpedFar) {
                    if (fetchingOther || targetChunk != prevCursor || forcePreempt) {
                        seekGeneration++
                        lastSeekTimeMs = System.currentTimeMillis()
                        PlaybackDebugRecorder.log(
                            "PROXY_PREEMPT",
                            "gen=$seekGeneration targetC=$targetChunk(${offset / (1024L * 1024L)}M) force=$forcePreempt"
                        )
                        val curStream = activeFetchStream
                        if (curStream != null) {
                            watchTarget = curStream to seekGeneration
                        }
                        fetchingChunkIdx = -1L
                        clearActiveChunkLocked()
                    }
                }
            }
            lock.notifyAll()
            return watchTarget
        }

        private fun scheduleSoftPreemptAbort(watchTarget: Pair<RandomAccessStream, Long>?) {
            if (watchTarget == null || closed.get()) return
            val (streamToWatch, targetGen) = watchTarget
            try {
                abortScheduler.schedule({
                    val shouldAbort = synchronized(lock) {
                        val stuck = !closed.get() &&
                            activeFetchStream === streamToWatch &&
                            activeFetchGen < targetGen
                        if (stuck) {
                            abortedFetchStream = streamToWatch
                        }
                        stuck
                    }
                    if (shouldAbort) {
                        PlaybackDebugRecorder.log("PROXY_ABORT", "timeout=${SOFT_PREEMPT_ABORT_MS}ms gen=$targetGen")
                        streamToWatch.abort()
                    }
                }, SOFT_PREEMPT_ABORT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Exception) {
            }
        }

        private fun clearActiveChunkLocked() {
            activeChunkIdx = -1L
            activeChunkBuf = null
            activeChunkExpected = 0
            activeChunkFilled = 0
        }

        private fun pinUsbSlotLocked(slot: Int) {
            pinnedUsbSlots[slot] = (pinnedUsbSlots[slot] ?: 0) + 1
        }

        private fun unpinUsbSlotLocked(slot: Int) {
            val cur = pinnedUsbSlots[slot] ?: return
            if (cur <= 1) pinnedUsbSlots.remove(slot) else pinnedUsbSlots[slot] = cur - 1
        }

        private fun unpinUsbSlot(slot: Int) {
            synchronized(lock) {
                unpinUsbSlotLocked(slot)
            }
        }

        fun setSniffer(newSniffer: MkvLiveSubtitleSniffer?, replayCached: Boolean) {
            sniffer = newSniffer
            if (newSniffer != null && newSniffer.hasTargetTracks() && replayCached && !closed.get()) {
                snifferExecutor.execute { replayCachedChunks(newSniffer) }
            }
        }

        private fun feedSnifferAsync(chunkIdx: Long, data: ByteArray) {
            val s = sniffer ?: return
            if (!s.hasTargetTracks() || closed.get()) return
            val offset = chunkIdx * CHUNK_SIZE
            val copy = data.copyOf()
            snifferExecutor.execute {
                if (!closed.get() && sniffer === s) {
                    try {
                        s.onChunk(offset, copy)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        private fun replayCachedChunks(target: MkvLiveSubtitleSniffer) {
            try {
                val ramSnap: List<Pair<Long, ByteArray>>
                val usbKeys: List<Long>
                synchronized(lock) {
                    if (tier == 3 && usbRaf != null) {
                        ramSnap = emptyList()
                        usbKeys = usbChunkToSlot.keys.sorted()
                    } else {
                        ramSnap = ramChunks.entries
                            .sortedBy { it.key }
                            .map { it.key to it.value.copyOf() }
                        usbKeys = emptyList()
                    }
                }

                for ((idx, bytes) in ramSnap) {
                    if (closed.get() || sniffer !== target) return
                    try { target.onChunk(idx * CHUNK_SIZE, bytes) } catch (_: Exception) {}
                }

                for (idx in usbKeys) {
                    if (closed.get() || sniffer !== target) return
                    var pinnedSlot = -1
                    var len = 0
                    synchronized(lock) {
                        val s = usbChunkToSlot[idx]
                        if (s != null) {
                            val l = usbChunkLen[idx] ?: 0
                            if (l > 0) {
                                pinnedSlot = s
                                len = l
                                pinUsbSlotLocked(s)
                            }
                        }
                    }
                    if (pinnedSlot < 0) continue
                    val buf = ByteArray(len)
                    val ok = try {
                        synchronized(diskLock) {
                            val raf = usbRaf ?: return@synchronized false
                            try {
                                raf.seek(pinnedSlot.toLong() * CHUNK_SIZE)
                                raf.readFully(buf, 0, len)
                                true
                            } catch (_: Exception) {
                                false
                            }
                        }
                    } finally {
                        unpinUsbSlot(pinnedSlot)
                    }
                    if (ok) {
                        try { target.onChunk(idx * CHUNK_SIZE, buf) } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
            }
        }

        fun isTailProbe(start: Long, length: Long): Boolean {
            if (totalLength < 16L * 1024 * 1024) return false
            val nearEnd = start >= totalLength - 8L * 1024 * 1024
            val farAhead = start > lastReadOffset + 12L * 1024 * 1024
            return nearEnd && farAhead && length <= 8L * 1024 * 1024
        }

        fun serveTailDirectly(start: Long, length: Long, output: OutputStream) {
            synchronized(tailLock) {
                val cached = tailCacheBytes
                if (cached != null && start >= tailCacheStart &&
                    start + length <= tailCacheStart + cached.size
                ) {
                    val off = (start - tailCacheStart).toInt()
                    output.write(cached, off, length.toInt())
                    output.flush()
                    return
                }
            }

            var stream: RandomAccessStream? = null
            try {
                stream = source.openRandomAccess(filePath, totalLength)
                val tailRem = totalLength - start
                if (tailRem in 1L..(2L * 1024 * 1024)) {
                    val fetchLen = tailRem.toInt()
                    stream.seek(start)
                    val data = ByteArray(fetchLen)
                    var got = 0
                    while (got < fetchLen && !closed.get()) {
                        val n = stream.read(data, got, fetchLen - got)
                        if (n <= 0) break
                        got += n
                    }
                    val trimmed = if (got == fetchLen) data else data.copyOf(got)
                    synchronized(tailLock) {
                        tailCacheStart = start
                        tailCacheBytes = trimmed
                    }
                    val toWrite = minOf(length.toInt(), trimmed.size)
                    if (toWrite > 0) {
                        output.write(trimmed, 0, toWrite)
                        output.flush()
                    }
                } else {
                    stream.seek(start)
                    val buf = ByteArray(64 * 1024)
                    var rem = length
                    while (rem > 0L && !closed.get()) {
                        val toRead = minOf(buf.size.toLong(), rem).toInt()
                        val n = stream.read(buf, 0, toRead)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        rem -= n
                    }
                    output.flush()
                }
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        fun startPrefetch() {
            Thread({ prefetchLoop() }, "ShellPrefetch").start()
        }

        private fun prefetchLoop() {
            var stream: RandomAccessStream? = null
            var streamPos = -1L
            var consecutiveErrors = 0

            try {
                while (!closed.get()) {
                    Thread.interrupted()

                    val targetChunk: Long
                    val mySeekGen: Long
                    synchronized(lock) {
                        mySeekGen = seekGeneration
                        targetChunk = findNextChunkToFetchLocked()
                        if (targetChunk >= 0) {
                            fetchingChunkIdx = targetChunk
                        } else {
                            fetchingChunkIdx = -1L
                        }
                    }

                    if (targetChunk < 0) {
                        synchronized(lock) {
                            if (!closed.get() && seekGeneration == mySeekGen) {
                                try { lock.wait(150) } catch (_: InterruptedException) {}
                            }
                        }
                        continue
                    }

                    val chunkOffset = targetChunk * CHUNK_SIZE
                    val expectedLen = minOf(CHUNK_SIZE.toLong(), totalLength - chunkOffset).toInt()
                    if (expectedLen <= 0) {
                        synchronized(lock) {
                            if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                        }
                        break
                    }

                    val buf: ByteArray = try {
                        ByteArray(expectedLen)
                    } catch (_: OutOfMemoryError) {
                        synchronized(lock) {
                            val shrinkTo = (ramChunks.size / 2).coerceAtLeast(8)
                            maxChunks = shrinkTo
                            evictRamIfNeededLocked()
                            if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                        }
                        PlaybackDebugRecorder.log("PROXY_OOM", "shrunkMaxChunks=$maxChunks")
                        emitAlert(
                            I18n.t(
                                "内存占用过高，已自动安全缩减纯内存缓存至 ${maxChunks / 2}MB",
                                "High memory usage; RAM cache auto-reduced to ${maxChunks / 2}MB"
                            )
                        )
                        try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                        continue
                    }

                    try {
                        if (stream == null) {
                            val opened = source.openRandomAccess(filePath, totalLength)
                            val openAction = synchronized(lock) {
                                if (closed.get()) {
                                    fetchingChunkIdx = -1L
                                    try { opened.close() } catch (_: Exception) {}
                                    -1
                                } else {
                                    stream = opened
                                    streamPos = 0L
                                    if (seekGeneration != mySeekGen) {
                                        if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                                        streamReuseCount.incrementAndGet()
                                        PlaybackDebugRecorder.log("PROXY_REUSE", "count=${streamReuseCount.get()} stage=open")
                                        0
                                    } else {
                                        activeFetchStream = opened
                                        activeFetchGen = mySeekGen
                                        1
                                    }
                                }
                            }
                            if (openAction < 0) break
                            if (openAction == 0) continue
                        } else {
                            val stillValid = synchronized(lock) {
                                if (seekGeneration != mySeekGen) {
                                    if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                                    streamReuseCount.incrementAndGet()
                                    PlaybackDebugRecorder.log("PROXY_REUSE", "count=${streamReuseCount.get()} stage=pre")
                                    false
                                } else {
                                    activeFetchStream = stream
                                    activeFetchGen = mySeekGen
                                    true
                                }
                            }
                            if (!stillValid) continue
                        }

                        val curStream = stream!!
                        if (streamPos != chunkOffset) {
                            curStream.seek(chunkOffset)
                            streamPos = chunkOffset
                        }

                        val readyToRead = synchronized(lock) {
                            if (seekGeneration != mySeekGen) {
                                if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                                if (activeFetchStream === curStream) {
                                    activeFetchStream = null
                                    activeFetchGen = -1L
                                }
                                streamReuseCount.incrementAndGet()
                                PlaybackDebugRecorder.log("PROXY_REUSE", "count=${streamReuseCount.get()} stage=seek")
                                false
                            } else {
                                activeChunkIdx = targetChunk
                                activeChunkBuf = buf
                                activeChunkExpected = expectedLen
                                activeChunkFilled = 0
                                true
                            }
                        }
                        if (!readyToRead) continue

                        var readTotal = 0
                        var zeroReads = 0
                        var hitEof = false
                        while (readTotal < expectedLen && !closed.get()) {
                            val preempted = synchronized(lock) { seekGeneration != mySeekGen }
                            if (preempted) break

                            val step = minOf(STREAM_SUB_READ, expectedLen - readTotal)
                            val n = curStream.read(buf, readTotal, step)
                            if (n < 0) {
                                hitEof = true
                                break
                            }
                            if (n == 0) {
                                zeroReads++
                                if (zeroReads >= MAX_CONSECUTIVE_ZERO_READS) {
                                    throw IOException("远程流连续返回 0 字节")
                                }
                                try { Thread.sleep(20) } catch (_: InterruptedException) { break }
                                continue
                            }
                            zeroReads = 0

                            readTotal += n
                            streamPos += n
                            recordSpeed(n)

                            synchronized(lock) {
                                if (seekGeneration == mySeekGen && activeChunkIdx == targetChunk && activeChunkBuf === buf) {
                                    activeChunkFilled = readTotal
                                    lock.notifyAll()
                                }
                            }
                        }

                        if (closed.get()) break

                        val (wasPreempted, wasAborted) = synchronized(lock) {
                            if (activeFetchStream === curStream) {
                                activeFetchStream = null
                                activeFetchGen = -1L
                            }
                            if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                            val ab = (abortedFetchStream === curStream)
                            if (ab) abortedFetchStream = null
                            (seekGeneration != mySeekGen) to ab
                        }
                        if (wasPreempted) {
                            synchronized(lock) {
                                if (activeChunkBuf === buf) clearActiveChunkLocked()
                            }
                            if (hitEof || wasAborted) {
                                try { curStream.close() } catch (_: Exception) {}
                                stream = null
                                streamPos = -1L
                            } else {
                                // 软抢占成功：保留已建立的 SMB/远端连接，下一轮直接 seek() 复用
                                streamReuseCount.incrementAndGet()
                                PlaybackDebugRecorder.log("PROXY_REUSE", "count=${streamReuseCount.get()} stage=read")
                            }
                            consecutiveErrors = 0
                            continue
                        }

                        if (readTotal != expectedLen) {
                            synchronized(lock) {
                                if (activeChunkBuf === buf) clearActiveChunkLocked()
                            }
                            throw IOException("远程块读取不完整 ($readTotal/$expectedLen)")
                        }

                        consecutiveErrors = 0
                        if (commitCompleteChunk(targetChunk, buf, mySeekGen)) {
                            feedSnifferAsync(targetChunk, buf)
                        }
                    } catch (e: Exception) {
                        Thread.interrupted()
                        val wasPreempted = synchronized(lock) {
                            if (activeChunkBuf === buf) clearActiveChunkLocked()
                            if (activeFetchStream === stream) {
                                activeFetchStream = null
                                activeFetchGen = -1L
                            }
                            if (abortedFetchStream === stream) abortedFetchStream = null
                            if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                            seekGeneration != mySeekGen
                        }
                        try { stream?.close() } catch (_: Exception) {}
                        stream = null
                        streamPos = -1L

                        if (closed.get()) break
                        if (wasPreempted) {
                            consecutiveErrors = 0
                            continue
                        }

                        netErrorCount.incrementAndGet()
                        PlaybackDebugRecorder.log("PROXY_ERR", "chunk=$targetChunk err=${e.javaClass.simpleName}:${e.message}")
                        consecutiveErrors++
                        if (consecutiveErrors == 1) {
                            emitAlert(I18n.t("网络波动，后台正在自动重连...", "Network jitter, reconnecting in background..."))
                        }
                        val backoffMs = (consecutiveErrors * 600L).coerceAtMost(3000L)
                        synchronized(lock) {
                            if (!closed.get() && seekGeneration == mySeekGen) {
                                try { lock.wait(backoffMs) } catch (_: InterruptedException) {}
                            }
                        }
                    }
                }
            } finally {
                synchronized(lock) {
                    fetchingChunkIdx = -1L
                    clearActiveChunkLocked()
                    activeFetchStream = null
                    activeFetchGen = -1L
                    abortedFetchStream = null
                }
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        private fun findNextChunkToFetchLocked(): Long {
            val base = readChunkCursor.coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            val aheadChunks = if (lowPrefetchMode) 1L else (maxChunks - 4).coerceAtLeast(4).toLong()
            val lookAheadLimit = (base + aheadChunks).coerceAtMost(totalChunks - 1)
            for (c in base..lookAheadLimit) {
                if (!hasChunkLocked(c)) return c
            }
            return -1L
        }

        private fun hasChunkLocked(chunkIdx: Long): Boolean {
            return if (tier == 3 && usbRaf != null) {
                usbChunkToSlot.containsKey(chunkIdx)
            } else {
                ramChunks.containsKey(chunkIdx)
            }
        }

        private fun commitCompleteChunk(chunkIdx: Long, completeData: ByteArray, expectedSeekGen: Long): Boolean {
            val useDisk = synchronized(lock) {
                if (closed.get() || seekGeneration != expectedSeekGen) {
                    if (activeChunkBuf === completeData) clearActiveChunkLocked()
                    return false
                }
                tier == 3 && usbRaf != null
            }

            if (!useDisk) {
                synchronized(lock) {
                    if (closed.get() || seekGeneration != expectedSeekGen) {
                        if (activeChunkBuf === completeData) clearActiveChunkLocked()
                        return false
                    }
                    evictRamIfNeededLocked()
                    ramChunks[chunkIdx] = completeData
                    if (activeChunkBuf === completeData) clearActiveChunkLocked()
                    lock.notifyAll()
                    return true
                }
            }

            val slot: Int = synchronized(lock) {
                if (closed.get() || seekGeneration != expectedSeekGen || tier != 3 || usbRaf == null) {
                    if (activeChunkBuf === completeData) clearActiveChunkLocked()
                    return false
                }
                val allocated = usbChunkToSlot[chunkIdx] ?: allocateUsbSlotLocked()
                if (allocated >= 0) {
                    pinUsbSlotLocked(allocated)
                }
                allocated
            }

            if (slot < 0) {
                synchronized(lock) {
                    if (closed.get() || seekGeneration != expectedSeekGen) {
                        if (activeChunkBuf === completeData) clearActiveChunkLocked()
                        return false
                    }
                    evictRamIfNeededLocked()
                    ramChunks[chunkIdx] = completeData
                    if (activeChunkBuf === completeData) clearActiveChunkLocked()
                    lock.notifyAll()
                    return true
                }
            }

            var pinned = true
            var committed = false
            try {
                val wroteOk = synchronized(diskLock) {
                    val raf = usbRaf ?: return@synchronized false
                    try {
                        raf.seek(slot.toLong() * CHUNK_SIZE)
                        raf.write(completeData)
                        true
                    } catch (_: Exception) {
                        false
                    }
                }
                synchronized(lock) {
                    unpinUsbSlotLocked(slot)
                    pinned = false
                    val stillValid = !closed.get() && seekGeneration == expectedSeekGen && tier == 3 && usbRaf != null
                    if (wroteOk && stillValid) {
                        usbChunkToSlot[chunkIdx] = slot
                        usbChunkLen[chunkIdx] = completeData.size
                        committed = true
                    } else if (!usbChunkToSlot.containsValue(slot)) {
                        freeUsbSlots.addLast(slot)
                    }
                    if (activeChunkBuf === completeData) clearActiveChunkLocked()
                    lock.notifyAll()
                }
            } finally {
                if (pinned) {
                    synchronized(lock) {
                        unpinUsbSlotLocked(slot)
                        if (!usbChunkToSlot.containsValue(slot)) {
                            freeUsbSlots.addLast(slot)
                        }
                    }
                }
            }
            return committed
        }

        private fun allocateUsbSlotLocked(): Int {
            if (freeUsbSlots.isNotEmpty()) {
                return freeUsbSlots.removeFirst()
            }
            if (nextFreeSlot < usbSlotCount) {
                return nextFreeSlot++
            }
            val victim = pickEvictionCandidateLocked(usbChunkToSlot.keys, isUsb = true) ?: return -1
            val slot = usbChunkToSlot.remove(victim) ?: return -1
            usbChunkLen.remove(victim)
            return slot
        }

        private fun evictRamIfNeededLocked() {
            val keepBehind = 4L
            val iter = ramChunks.entries.iterator()
            while (iter.hasNext() && ramChunks.size >= maxChunks) {
                val key = iter.next().key
                if (key < readChunkCursor - keepBehind) {
                    iter.remove()
                }
            }
            while (ramChunks.size >= maxChunks && ramChunks.isNotEmpty()) {
                val victim = pickEvictionCandidateLocked(ramChunks.keys, isUsb = false) ?: break
                ramChunks.remove(victim)
            }
        }

        private fun pickEvictionCandidateLocked(keys: Set<Long>, isUsb: Boolean): Long? {
            var bestKey: Long? = null
            var bestScore = Long.MIN_VALUE
            for (k in keys) {
                if (isUsb) {
                    val slot = usbChunkToSlot[k]
                    if (slot != null && (pinnedUsbSlots[slot] ?: 0) > 0) continue
                }
                val score = if (k < readChunkCursor) {
                    1_000_000L + (readChunkCursor - k)
                } else {
                    k - readChunkCursor
                }
                if (score > bestScore) {
                    bestScore = score
                    bestKey = k
                }
            }
            return bestKey
        }

        fun readAt(streamGen: Long, offset: Long, dest: ByteArray, destOff: Int, len: Int): Int {
            if (offset >= totalLength) return -1
            val chunkIdx = offset / CHUNK_SIZE
            val inChunkOff = (offset % CHUNK_SIZE).toInt()

            val waitStart = System.currentTimeMillis()
            var stalledNotified = false

            while (!closed.get() && currentMainGen == streamGen) {
                var ramHit: ByteArray? = null
                var activeBufHit: ByteArray? = null
                var activeAvail = 0
                var pinnedUsbSlot = -1
                var usbLen = 0
                var watchTarget: Pair<RandomAccessStream, Long>? = null

                synchronized(lock) {
                    if (currentMainGen != streamGen) return -1
                    lastReadOffset = offset
                    if (chunkIdx >= 4) playbackStarted = true

                    if (tier == 3 && usbRaf != null) {
                        val s = usbChunkToSlot[chunkIdx]
                        if (s != null) {
                            val l = usbChunkLen[chunkIdx] ?: 0
                            if (l > inChunkOff) {
                                pinnedUsbSlot = s
                                usbLen = l
                                pinUsbSlotLocked(s)
                            }
                        }
                    } else {
                        ramHit = ramChunks[chunkIdx]
                    }

                    if (ramHit == null && pinnedUsbSlot < 0 &&
                        activeChunkIdx == chunkIdx &&
                        activeChunkBuf != null &&
                        activeChunkFilled > inChunkOff
                    ) {
                        activeBufHit = activeChunkBuf
                        activeAvail = activeChunkFilled - inChunkOff
                    }

                    if (ramHit != null || pinnedUsbSlot >= 0 || activeBufHit != null) {
                        if (readChunkCursor != chunkIdx) {
                            readChunkCursor = chunkIdx
                            lock.notifyAll()
                        }
                    } else {
                        watchTarget = scheduleTargetPositionLocked(offset, forcePreempt = false)
                    }
                }

                scheduleSoftPreemptAbort(watchTarget)

                val localRam = ramHit
                if (localRam != null) {
                    val avail = (localRam.size - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    System.arraycopy(localRam, inChunkOff, dest, destOff, toCopy)
                    lastReadWaitMs = System.currentTimeMillis() - waitStart
                    return toCopy
                }

                if (pinnedUsbSlot >= 0 && usbLen > 0) {
                    return try {
                        val avail = (usbLen - inChunkOff).coerceAtLeast(0)
                        if (avail == 0) return -1
                        val toCopy = minOf(len, avail)
                        synchronized(diskLock) {
                            val raf = usbRaf ?: return -1
                            raf.seek(pinnedUsbSlot.toLong() * CHUNK_SIZE + inChunkOff)
                            raf.readFully(dest, destOff, toCopy)
                        }
                        lastReadWaitMs = System.currentTimeMillis() - waitStart
                        toCopy
                    } finally {
                        unpinUsbSlot(pinnedUsbSlot)
                    }
                }

                val localActive = activeBufHit
                if (localActive != null && activeAvail > 0) {
                    val toCopy = minOf(len, activeAvail)
                    System.arraycopy(localActive, inChunkOff, dest, destOff, toCopy)
                    lastReadWaitMs = System.currentTimeMillis() - waitStart
                    return toCopy
                }

                val now = System.currentTimeMillis()
                val waited = now - waitStart
                val sinceSeek = now - lastSeekTimeMs
                if (playbackStarted && !lowPrefetchMode && !stalledNotified && waited >= 600 && sinceSeek >= 2500) {
                    stalledNotified = true
                    triggerStallUpgrade("代理缓冲见底")
                }
                if (waited > 35_000) return -1

                synchronized(lock) {
                    if (!closed.get() && currentMainGen == streamGen) {
                        try { lock.wait(120) } catch (_: InterruptedException) {}
                    }
                }
            }
            return -1
        }

        fun triggerStallUpgrade(reason: String) {
            synchronized(lock) {
                if (lowPrefetchMode) return
                val now = System.currentTimeMillis()
                if (now - lastUpgradeTimeMs < 15_000) return

                if (tier == 1) {
                    tier = 2
                    lastUpgradeTimeMs = now
                    if (tier2Chunks > maxChunks + 2) {
                        maxChunks = tier2Chunks
                        PlaybackDebugRecorder.log("PROXY_TIER", "tier=2 maxMb=$tier2TargetMb reason=$reason")
                        emitAlert(
                            I18n.t(
                                "检测到网络卡顿，纯内存缓存已扩容至 ${tier2TargetMb}MB",
                                "Network stall detected; RAM cache expanded to ${tier2TargetMb}MB"
                            )
                        )
                        lock.notifyAll()
                    } else if (tier3TargetMb > 0) {
                        val usbDir = resolveWritableUsbDir()
                        if (usbDir != null && switchToUsbTierLocked(usbDir)) {
                            PlaybackDebugRecorder.log("PROXY_TIER", "tier=3 usbMb=${usbSlotCount / 2} reason=$reason")
                            emitAlert(
                                I18n.t(
                                    "已自动启用外接 U 盘 ${usbSlotCount / 2}MB 缓存",
                                    "Switched to ${usbSlotCount / 2}MB external USB cache"
                                )
                            )
                            lock.notifyAll()
                        }
                    }
                } else if (tier == 2) {
                    lastUpgradeTimeMs = now
                    if (tier3TargetMb <= 0) {
                        emitAlert(
                            I18n.t(
                                "网络持续波动，当前已关闭外接 U 盘缓存，维持纯内存缓存",
                                "Network unstable; USB cache disabled, staying on RAM cache"
                            )
                        )
                        return
                    }
                    val usbDir = resolveWritableUsbDir()
                    if (usbDir != null) {
                        if (switchToUsbTierLocked(usbDir)) {
                            PlaybackDebugRecorder.log("PROXY_TIER", "tier=3 usbMb=${usbSlotCount / 2} reason=$reason")
                            emitAlert(
                                I18n.t(
                                    "网络持续波动，已切换至外接 U 盘 ${usbSlotCount / 2}MB 缓存（保护内置闪存）",
                                    "Switched to ${usbSlotCount / 2}MB USB cache (internal flash protected)"
                                )
                            )
                            lock.notifyAll()
                        }
                    } else {
                        emitAlert(
                            I18n.t(
                                "网络持续波动，但未插可写外接 U 盘；为保护电视寿命维持纯内存缓存",
                                "Network unstable; no writable USB found, staying on RAM cache"
                            )
                        )
                    }
                }
            }
        }

        private fun resolveWritableUsbDir(): File? {
            if (configuredUsbPath.isNotBlank()) {
                val f = File(configuredUsbPath)
                if (StorageHelper.isWritableUsbDir(f)) return f
            }
            return StorageHelper.detectWritableUsbCacheDirs(context).firstOrNull()
        }

        private fun switchToUsbTierLocked(usbRoot: File): Boolean {
            if (pinnedUsbSlots.isNotEmpty() || tier3TargetMb <= 0) return false
            val availMb = CacheConfigHelper.availableSpaceMb(usbRoot)
            val usableMb = minOf(tier3TargetMb, (availMb - 48).coerceAtLeast(0))
            if (usableMb < 32) return false
            val targetSlots = usableMb * 2

            return try {
                val cacheFolder = File(usbRoot, ".shellplayer_cache")
                if (!cacheFolder.exists()) cacheFolder.mkdirs()
                val f = File(cacheFolder, "stream_${token.take(8)}.tmp")
                val raf = RandomAccessFile(f, "rw")
                synchronized(diskLock) {
                    usbFile = f
                    usbRaf = raf
                }
                usbSlotCount = targetSlots
                nextFreeSlot = 0
                freeUsbSlots.clear()
                pinnedUsbSlots.clear()
                usbChunkToSlot.clear()
                usbChunkLen.clear()

                val snapshot = ramChunks.entries.toList()
                ramChunks.clear()
                for ((idx, bytes) in snapshot) {
                    if (idx >= readChunkCursor - 2 && nextFreeSlot < usbSlotCount) {
                        val slot = nextFreeSlot++
                        synchronized(diskLock) {
                            raf.seek(slot.toLong() * CHUNK_SIZE)
                            raf.write(bytes)
                        }
                        usbChunkToSlot[idx] = slot
                        usbChunkLen[idx] = bytes.size
                    }
                }
                tier = 3
                maxChunks = usbSlotCount
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun recordSpeed(bytes: Int) {
            val now = System.currentTimeMillis()
            speedWindowBytes += bytes
            val elapsed = now - speedWindowStartMs
            if (elapsed >= 800) {
                speedBytesPerSec = (speedWindowBytes * 1000L) / elapsed
                speedWindowBytes = 0L
                speedWindowStartMs = now
            }
        }

        private fun emitAlert(msg: String) {
            lastAlert = msg
            onAlert(msg)
        }

        fun snapshotStats(): CacheStats {
            return synchronized(lock) {
                var forwardBytes = 0L
                var c = readChunkCursor
                while (c < totalChunks) {
                    if (hasChunkLocked(c)) {
                        forwardBytes += minOf(CHUNK_SIZE.toLong(), totalLength - c * CHUNK_SIZE)
                        c++
                    } else if (c == activeChunkIdx && activeChunkFilled > 0) {
                        forwardBytes += activeChunkFilled.toLong()
                        break
                    } else {
                        break
                    }
                }
                val maxBytes = maxChunks.toLong() * CHUNK_SIZE
                val bufferedPos = (readChunkCursor * CHUNK_SIZE + forwardBytes).coerceAtMost(totalLength)
                val label = when (tier) {
                    1 -> I18n.t("T1 纯内存", "T1 RAM")
                    2 -> I18n.t("T2 扩容内存", "T2 Expanded")
                    else -> I18n.t("T3 外接U盘", "T3 USB")
                }
                CacheStats(
                    tier = tier,
                    tierLabel = label,
                    bufferedBytes = forwardBytes,
                    maxBytes = maxBytes,
                    speedBytesPerSec = speedBytesPerSec,
                    bufferedPosition = bufferedPos,
                    totalLength = totalLength,
                    alertMessage = lastAlert
                )
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            abortScheduler.shutdownNow()
            val mainSock: Socket?
            synchronized(clientLock) {
                currentMainGen++
                mainSock = activeMainSocket
                activeMainSocket = null
            }
            try { mainSock?.close() } catch (_: Exception) {}

            val fetchStream: RandomAccessStream?
            synchronized(lock) {
                seekGeneration++
                fetchingChunkIdx = -1L
                fetchStream = activeFetchStream
                activeFetchStream = null
                activeFetchGen = -1L
                abortedFetchStream = null
                clearActiveChunkLocked()
                ramChunks.clear()
                usbChunkToSlot.clear()
                usbChunkLen.clear()
                freeUsbSlots.clear()
                pinnedUsbSlots.clear()
                lock.notifyAll()
            }
            fetchStream?.abort()

            sniffer = null
            snifferExecutor.shutdownNow()
            synchronized(diskLock) {
                try { usbRaf?.close() } catch (_: Exception) {}
                usbRaf = null
                try { usbFile?.delete() } catch (_: Exception) {}
                usbFile = null
            }
        }
    }
}
