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
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object AdaptiveCacheProxy {

    private const val CHUNK_SIZE = 512 * 1024       // 保持 512KB 块大小，兼顾 VPN 吞吐与定位粒度
    private const val STREAM_SUB_READ = 32 * 1024   // 32KB 渐进吐出，Seek 后首批数据毫秒级返回
    private const val MAX_CONSECUTIVE_ZERO_READS = 10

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
        onAlert: (String) -> Unit
    ): String {
        stopCurrentSession()
        val p = ensureStarted()
        val token = UUID.randomUUID().toString().replace("-", "")
        val settings = AppStore.getSettings(context)
        val session = StreamSession(
            token = token,
            context = context.applicationContext,
            source = source,
            filePath = filePath,
            fileName = fileName,
            totalLength = fileLength,
            configuredUsbPath = settings.usbCachePath,
            initialSniffer = sniffer,
            onAlert = onAlert
        )
        activeSession = session
        session.startPrefetch()
        val encoded = try {
            URLEncoder.encode(fileName, "UTF-8")
        } catch (_: Exception) {
            "video.mkv"
        }
        return "http://127.0.0.1:$p/stream/$token/$encoded"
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

    fun lastHttpDiag(): String = lastHttpExchange

    private fun parseRangeHeader(rangeHeader: String?, total: Long): RangeParseResult {
        if (rangeHeader.isNullOrBlank()) {
            return RangeParseResult(isRangeRequest = false, valid = true, start = 0L, end = total - 1)
        }
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) {
            // 非 bytes 单位按 RFC 7233 忽略 Range，回退完整文件响应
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
            // suffix-byte-range-spec: bytes=-500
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
                writeRangeNotSatisfiable(output, total)
                return
            }

            val rangeStart = parsedRange.start
            val rangeEnd = parsedRange.end
            val contentLen = (rangeEnd - rangeStart + 1).coerceAtLeast(0L)
            val mime = MediaFormats.mimeType(session.fileName)

            // Android 5.0+ MediaHTTPConnection 在 200 OK 时调用 32 位 getContentLength()，
            // 对 >2GB 文件会溢出返回 -1；强制返回 206 + Content-Range 触发 64 位 Long.parseLong 解析。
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

            if (method == "HEAD") return

            // 末尾索引探测（MKV Cues / MP4 moov）：独立通道直读，不扰动主预读游标
            if (session.isTailProbe(rangeStart, contentLen)) {
                session.serveTailDirectly(rangeStart, contentLen, output)
                return
            }

            // 原子抢占主播放连接，并经统一调度入口抢占底层过期预读任务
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
        initialSniffer: MkvLiveSubtitleSniffer?,
        private val onAlert: (String) -> Unit
    ) {
        private val lock = Object()
        private val diskLock = Any()
        private val clientLock = Any()
        private val closed = AtomicBoolean(false)

        // 主播放连接代数与 Socket 严格在同一把 clientLock 下原子更新
        @Volatile private var currentMainGen: Long = 0L
        private var activeMainSocket: Socket? = null

        // Seek 调度与底层远程流抢占状态（均在 lock 保护下读写）
        private var seekGeneration: Long = 0L
        private var fetchingChunkIdx: Long = -1L     // 进入远程 open/seek 前即登记，堵死 activeChunkIdx==-1 漏判窗口
        private var activeFetchStream: RandomAccessStream? = null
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

        // 兼容低内存安卓 4.4.2：按最大堆内存 20% 封顶（最低 6MB，常规设备保持 20MB）
        @Volatile private var tier: Int = 1
        @Volatile private var maxChunks: Int = computeInitialTier1Chunks()
        @Volatile private var lastUpgradeTimeMs: Long = System.currentTimeMillis()
        @Volatile private var playbackStarted: Boolean = false
        @Volatile private var lastAlert: String = ""

        @Volatile private var readChunkCursor: Long = 0L
        @Volatile private var lastReadOffset: Long = 0L

        private val ramChunks = LinkedHashMap<Long, ByteArray>(64, 0.75f, false)

        // T3 外接 U 盘环形缓存 + 槽位回收队列 + 原子 Pin 锁
        private var usbFile: File? = null
        private var usbRaf: RandomAccessFile? = null
        private var usbSlotCount: Int = 600 // 300MB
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

        private fun computeInitialTier1Chunks(): Int {
            val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(32L * 1024 * 1024)
            val safeBytes = (maxHeap * 20 / 100).coerceIn(6L * 1024 * 1024, 20L * 1024 * 1024)
            return (safeBytes / CHUNK_SIZE).toInt().coerceAtLeast(12)
        }

        fun isClosed(): Boolean = closed.get()

        fun isCurrentMainClient(gen: Long): Boolean = currentMainGen == gen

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
            val streamToAbort = synchronized(lock) {
                scheduleTargetPositionLocked(rangeStart, forcePreempt = true)
            }
            streamToAbort?.abort()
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
         * 统一 Seek / 位置调度入口（供 activateMainClient 与 readAt 共用）：
         * 返回需要在锁外立即 abort() 的过期远程流（若无需中断则返回 null）。
         */
        private fun scheduleTargetPositionLocked(offset: Long, forcePreempt: Boolean): RandomAccessStream? {
            val targetChunk = (offset / CHUNK_SIZE).coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            val prevCursor = readChunkCursor
            readChunkCursor = targetChunk
            lastReadOffset = offset
            if (targetChunk >= 4) playbackStarted = true

            val alreadyCached = hasChunkLocked(targetChunk)
            val isFetchingTarget = (fetchingChunkIdx == targetChunk)

            var streamToAbort: RandomAccessStream? = null
            if (!alreadyCached && !isFetchingTarget) {
                val fetchingOther = (fetchingChunkIdx != -1L)
                val jumpedFar = fetchingOther &&
                    (targetChunk < fetchingChunkIdx || targetChunk > fetchingChunkIdx + 1)

                if (forcePreempt || jumpedFar) {
                    if (fetchingOther || targetChunk != prevCursor || forcePreempt) {
                        seekGeneration++
                        lastSeekTimeMs = System.currentTimeMillis()
                        streamToAbort = activeFetchStream
                        activeFetchStream = null
                        fetchingChunkIdx = -1L
                        clearActiveChunkLocked()
                    }
                }
            }
            lock.notifyAll()
            return streamToAbort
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

                    val buf = ByteArray(expectedLen)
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
                                        // 建连期间发生新 Seek：复用刚建好的连接，免重连直接跳新目标块
                                        if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                                        0
                                    } else {
                                        activeFetchStream = opened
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
                                    false
                                } else {
                                    activeFetchStream = stream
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
                                if (activeFetchStream === curStream) activeFetchStream = null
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
                        while (readTotal < expectedLen && !closed.get()) {
                            val preempted = synchronized(lock) { seekGeneration != mySeekGen }
                            if (preempted) break

                            val step = minOf(STREAM_SUB_READ, expectedLen - readTotal)
                            val n = curStream.read(buf, readTotal, step)
                            if (n < 0) break // 提前 EOF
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

                        val wasPreempted = synchronized(lock) {
                            if (activeFetchStream === curStream) activeFetchStream = null
                            if (fetchingChunkIdx == targetChunk) fetchingChunkIdx = -1L
                            seekGeneration != mySeekGen
                        }
                        if (wasPreempted) {
                            synchronized(lock) {
                                if (activeChunkBuf === buf) clearActiveChunkLocked()
                            }
                            try { curStream.close() } catch (_: Exception) {}
                            stream = null
                            streamPos = -1L
                            consecutiveErrors = 0
                            continue
                        }

                        // 严格完整性校验：未读满 expectedLen 绝不写入完整缓存，防止假 EOF 黑屏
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
                            if (activeFetchStream === stream) activeFetchStream = null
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

                        consecutiveErrors++
                        if (consecutiveErrors == 1) {
                            emitAlert("网络波动，后台正在自动重连...")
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
                }
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        private fun findNextChunkToFetchLocked(): Long {
            val base = readChunkCursor.coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            val lookAheadLimit = (base + maxChunks - 4).coerceAtMost(totalChunks - 1)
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

        /**
         * 仅接受完整且未过期的 Chunk 提交：
         * - 校验 expectedSeekGen（写盘前 + 正式登记前双重核对）
         * - USB 槽位分配与 Pin 在同一锁块原子完成
         */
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

            // USB 模式：在同一把锁内原子完成代数检查、槽位分配与加 Pin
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
                var streamToAbort: RandomAccessStream? = null

                synchronized(lock) {
                    if (currentMainGen != streamGen) return -1
                    lastReadOffset = offset
                    if (chunkIdx >= 4) playbackStarted = true

                    // 1. 优先命中已完整缓存的 RAM / USB 块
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

                    // 2. 若未入库，检查正在下载中的活跃块（32KB 渐进直出）
                    if (ramHit == null && pinnedUsbSlot < 0 &&
                        activeChunkIdx == chunkIdx &&
                        activeChunkBuf != null &&
                        activeChunkFilled > inChunkOff
                    ) {
                        activeBufHit = activeChunkBuf
                        activeAvail = activeChunkFilled - inChunkOff
                    }

                    // 3. 命中则推进游标；未命中则统一经 scheduleTargetPositionLocked 调度并抢占
                    if (ramHit != null || pinnedUsbSlot >= 0 || activeBufHit != null) {
                        if (readChunkCursor != chunkIdx) {
                            readChunkCursor = chunkIdx
                            lock.notifyAll()
                        }
                    } else {
                        streamToAbort = scheduleTargetPositionLocked(offset, forcePreempt = false)
                    }
                }

                streamToAbort?.abort()

                val localRam = ramHit
                if (localRam != null) {
                    val avail = (localRam.size - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    System.arraycopy(localRam, inChunkOff, dest, destOff, toCopy)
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
                        toCopy
                    } finally {
                        unpinUsbSlot(pinnedUsbSlot)
                    }
                }

                val localActive = activeBufHit
                if (localActive != null && activeAvail > 0) {
                    val toCopy = minOf(len, activeAvail)
                    System.arraycopy(localActive, inChunkOff, dest, destOff, toCopy)
                    return toCopy
                }

                val now = System.currentTimeMillis()
                val waited = now - waitStart
                val sinceSeek = now - lastSeekTimeMs
                if (playbackStarted && !stalledNotified && waited >= 600 && sinceSeek >= 2500) {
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
                val now = System.currentTimeMillis()
                if (now - lastUpgradeTimeMs < 15_000) return

                if (tier == 1) {
                    val rt = Runtime.getRuntime()
                    val maxHeap = rt.maxMemory()
                    val used = rt.totalMemory() - rt.freeMemory()
                    val avail = (maxHeap - used).coerceAtLeast(0L)
                    val currentBytes = maxChunks.toLong() * CHUNK_SIZE
                    val hardCap = (maxHeap * 50 / 100).coerceAtMost(128L * 1024 * 1024)
                    val targetBytes = (currentBytes + avail * 35 / 100).coerceAtMost(hardCap)
                    val newChunks = (targetBytes / CHUNK_SIZE).toInt().coerceAtLeast(maxChunks)

                    tier = 2
                    lastUpgradeTimeMs = now
                    if (newChunks > maxChunks + 4) {
                        maxChunks = newChunks
                        val mb = (newChunks.toLong() * CHUNK_SIZE) / (1024 * 1024)
                        emitAlert("检测到网络卡顿，纯内存缓存已安全扩容至 ${mb}MB")
                        lock.notifyAll()
                    } else {
                        val usbDir = resolveWritableUsbDir()
                        if (usbDir != null && switchToUsbTierLocked(usbDir)) {
                            emitAlert("设备内存较小，已自动启用外接 U 盘 300MB 缓存")
                            lock.notifyAll()
                        }
                    }
                } else if (tier == 2) {
                    lastUpgradeTimeMs = now
                    val usbDir = resolveWritableUsbDir()
                    if (usbDir != null) {
                        if (switchToUsbTierLocked(usbDir)) {
                            emitAlert("网络持续波动，已切换至外接 U 盘 300MB 缓存（保护内置闪存）")
                            lock.notifyAll()
                        }
                    } else {
                        emitAlert("网络持续波动，但未插可写外接 U 盘；为保护电视寿命维持纯内存缓存")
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
            if (pinnedUsbSlots.isNotEmpty()) return false
            return try {
                val cacheFolder = File(usbRoot, ".shellplayer_cache")
                if (!cacheFolder.exists()) cacheFolder.mkdirs()
                val f = File(cacheFolder, "stream_${token.take(8)}.tmp")
                val raf = RandomAccessFile(f, "rw")
                synchronized(diskLock) {
                    usbFile = f
                    usbRaf = raf
                }
                usbSlotCount = 600 // 300MB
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
                    1 -> "T1 纯内存"
                    2 -> "T2 扩容内存"
                    else -> "T3 外接U盘"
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
