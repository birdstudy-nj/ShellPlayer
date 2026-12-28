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
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object AdaptiveCacheProxy {

    private const val CHUNK_SIZE = 512 * 1024 // 512KB 大块预读，对抗 VPN 高延迟

    private var serverSocket: ServerSocket? = null
    private var port: Int = -1
    private val running = AtomicBoolean(false)
    private val clientPool = Executors.newCachedThreadPool()

    @Volatile
    private var activeSession: StreamSession? = null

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

    private fun handleClient(socket: Socket) {
        var attachedSession: StreamSession? = null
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

            var rangeStart = 0L
            var rangeEnd = total - 1
            var isRangeRequest = false

            val rangeHeader = headers["range"]
            if (rangeHeader != null && rangeHeader.startsWith("bytes=")) {
                isRangeRequest = true
                val spec = rangeHeader.removePrefix("bytes=").substringBefore(",").trim()
                val dash = spec.indexOf('-')
                if (dash >= 0) {
                    val sPart = spec.substring(0, dash).trim()
                    val ePart = spec.substring(dash + 1).trim()
                    if (sPart.isNotEmpty()) {
                        rangeStart = sPart.toLongOrNull()?.coerceIn(0L, total - 1) ?: 0L
                        if (ePart.isNotEmpty()) {
                            rangeEnd = ePart.toLongOrNull()?.coerceIn(rangeStart, total - 1) ?: (total - 1)
                        }
                    } else if (ePart.isNotEmpty()) {
                        val suffixLen = ePart.toLongOrNull() ?: 0L
                        rangeStart = (total - suffixLen).coerceAtLeast(0L)
                    }
                }
            }

            val contentLen = (rangeEnd - rangeStart + 1).coerceAtLeast(0L)
            val mime = MediaFormats.mimeType(session.fileName)

            // 关键修复：Android 5.0+ MediaHTTPConnection 在 200 OK 时走 32 位 getContentLength()，
            // 对 >2GB 视频会溢出返回 -1，导致无法用 MKV Cues 跳转、拖动 1 小时变成从头线性硬扫。
            // 强制返回 206 + Content-Range 可触发系统 64 位 Long.parseLong 精确解析大文件长度。
            val forcePartialForLargeFile =
                !isRangeRequest &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                total > Int.MAX_VALUE.toLong()
            val usePartial = isRangeRequest || forcePartialForLargeFile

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

            // 末尾索引探测（MKV Cues / MP4 moov）：独立通道直读，不打断主预读游标
            if (session.isTailProbe(rangeStart, contentLen)) {
                session.serveTailDirectly(rangeStart, contentLen, output)
                return
            }

            // 新主连接抢占：立即断开残留旧连接，并立刻将预读游标切到目标 Seek 位置
            attachedSession = session
            val myGen = session.activateMainClient(socket, rangeStart)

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
            attachedSession?.clearMainClient(socket)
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
        private val activeMainGen = AtomicLong(0L)
        private var activeMainSocket: Socket? = null

        private val totalChunks: Long = (totalLength + CHUNK_SIZE - 1) / CHUNK_SIZE

        @Volatile private var sniffer: MkvLiveSubtitleSniffer? = initialSniffer
        private val snifferExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "ShellSubSniff").apply { isDaemon = true }
        }

        // 兼容低内存安卓 4.4.2 盒子：按最大堆内存 20% 封顶（最低 6MB，常规设备保持 20MB）
        @Volatile private var tier: Int = 1
        @Volatile private var maxChunks: Int = computeInitialTier1Chunks()
        @Volatile private var lastUpgradeTimeMs: Long = System.currentTimeMillis()
        @Volatile private var playbackStarted: Boolean = false
        @Volatile private var lastAlert: String = ""

        @Volatile private var readChunkCursor: Long = 0L
        @Volatile private var lastReadOffset: Long = 0L

        private val ramChunks = LinkedHashMap<Long, ByteArray>(64, 0.75f, false)

        private var usbFile: File? = null
        private var usbRaf: RandomAccessFile? = null
        private var usbSlotCount: Int = 600 // 300MB
        private val usbChunkToSlot = LinkedHashMap<Long, Int>(600, 0.75f, false)
        private val usbChunkLen = HashMap<Long, Int>(600)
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

        fun isCurrentMainClient(gen: Long): Boolean = activeMainGen.get() == gen

        fun activateMainClient(socket: Socket, rangeStart: Long): Long {
            val gen = activeMainGen.incrementAndGet()
            val prev: Socket?
            synchronized(clientLock) {
                prev = activeMainSocket
                activeMainSocket = socket
            }
            if (prev != null && prev !== socket) {
                try { prev.close() } catch (_: Exception) {}
            }
            val startChunk = (rangeStart / CHUNK_SIZE).coerceIn(0L, (totalChunks - 1).coerceAtLeast(0L))
            synchronized(lock) {
                readChunkCursor = startChunk
                lastReadOffset = rangeStart
                lock.notifyAll()
            }
            return gen
        }

        fun clearMainClient(socket: Socket) {
            synchronized(clientLock) {
                if (activeMainSocket === socket) {
                    activeMainSocket = null
                }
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
                val usbSnap: List<Triple<Long, Int, Int>>
                synchronized(lock) {
                    if (tier == 3 && usbRaf != null) {
                        ramSnap = emptyList()
                        usbSnap = usbChunkToSlot.entries
                            .sortedBy { it.key }
                            .map { Triple(it.key, it.value, usbChunkLen[it.key] ?: 0) }
                    } else {
                        ramSnap = ramChunks.entries
                            .sortedBy { it.key }
                            .map { it.key to it.value.copyOf() }
                        usbSnap = emptyList()
                    }
                }

                for ((idx, bytes) in ramSnap) {
                    if (closed.get() || sniffer !== target) return
                    try { target.onChunk(idx * CHUNK_SIZE, bytes) } catch (_: Exception) {}
                }

                for ((idx, slot, len) in usbSnap) {
                    if (closed.get() || sniffer !== target || len <= 0) return
                    val buf = ByteArray(len)
                    val ok = synchronized(diskLock) {
                        val raf = usbRaf ?: return@synchronized false
                        try {
                            raf.seek(slot.toLong() * CHUNK_SIZE)
                            raf.readFully(buf, 0, len)
                            true
                        } catch (_: Exception) {
                            false
                        }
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
                stream = source.openRandomAccess(filePath)
                val tailRem = totalLength - start
                if (tailRem in 1L..(2L * 1024 * 1024)) {
                    // 末尾 2MB 内：缓存下来以秒回后续重复的 MKV Cues 读取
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
                    // 2MB~8MB 末尾探测：直接 64KB 流式回写，不占用额外大内存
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
                    val targetChunk = synchronized(lock) {
                        findNextChunkToFetch()
                    }
                    if (targetChunk < 0) {
                        synchronized(lock) {
                            if (!closed.get()) lock.wait(150)
                        }
                        continue
                    }

                    val chunkOffset = targetChunk * CHUNK_SIZE
                    val expectedLen = minOf(CHUNK_SIZE.toLong(), totalLength - chunkOffset).toInt()
                    if (expectedLen <= 0) break

                    try {
                        if (stream == null) {
                            stream = source.openRandomAccess(filePath)
                            streamPos = 0L
                        }
                        if (streamPos != chunkOffset) {
                            stream.seek(chunkOffset)
                            streamPos = chunkOffset
                        }

                        val buf = ByteArray(expectedLen)
                        var readTotal = 0
                        while (readTotal < expectedLen && !closed.get()) {
                            val n = stream.read(buf, readTotal, expectedLen - readTotal)
                            if (n <= 0) break
                            readTotal += n
                            streamPos += n
                            recordSpeed(n)
                        }
                        if (closed.get()) break
                        if (readTotal <= 0) {
                            throw IOException("读取提前结束")
                        }

                        consecutiveErrors = 0
                        val finalData = if (readTotal == expectedLen) buf else buf.copyOf(readTotal)
                        storeChunk(targetChunk, finalData)
                        feedSnifferAsync(targetChunk, finalData)
                    } catch (e: Exception) {
                        try { stream?.close() } catch (_: Exception) {}
                        stream = null
                        streamPos = -1L
                        consecutiveErrors++
                        if (consecutiveErrors == 1) {
                            emitAlert("网络波动，后台正在自动重连...")
                        }
                        val backoffMs = (consecutiveErrors * 600L).coerceAtMost(3000L)
                        try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                    }
                }
            } finally {
                try { stream?.close() } catch (_: Exception) {}
            }
        }

        private fun findNextChunkToFetch(): Long {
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

        private fun storeChunk(chunkIdx: Long, data: ByteArray) {
            val useDisk = (tier == 3 && usbRaf != null)
            if (useDisk) {
                val slot: Int = synchronized(lock) {
                    evictIfNeededLocked()
                    usbChunkToSlot[chunkIdx] ?: allocateUsbSlotLocked()
                }
                synchronized(diskLock) {
                    val raf = usbRaf ?: return
                    raf.seek(slot.toLong() * CHUNK_SIZE)
                    raf.write(data)
                }
                synchronized(lock) {
                    usbChunkToSlot[chunkIdx] = slot
                    usbChunkLen[chunkIdx] = data.size
                    lock.notifyAll()
                }
            } else {
                synchronized(lock) {
                    evictIfNeededLocked()
                    ramChunks[chunkIdx] = data
                    lock.notifyAll()
                }
            }
        }

        private fun allocateUsbSlotLocked(): Int {
            if (nextFreeSlot < usbSlotCount) {
                return nextFreeSlot++
            }
            val victim = pickEvictionCandidateLocked(usbChunkToSlot.keys)
            val slot = usbChunkToSlot.remove(victim) ?: 0
            usbChunkLen.remove(victim)
            return slot
        }

        private fun evictIfNeededLocked() {
            val keepBehind = 4L
            if (tier == 3 && usbRaf != null) {
                while (usbChunkToSlot.size >= usbSlotCount) {
                    val victim = pickEvictionCandidateLocked(usbChunkToSlot.keys)
                    usbChunkToSlot.remove(victim)
                    usbChunkLen.remove(victim)
                }
            } else {
                val iter = ramChunks.entries.iterator()
                while (iter.hasNext() && ramChunks.size >= maxChunks) {
                    val key = iter.next().key
                    if (key < readChunkCursor - keepBehind) {
                        iter.remove()
                    }
                }
                while (ramChunks.size >= maxChunks && ramChunks.isNotEmpty()) {
                    val victim = pickEvictionCandidateLocked(ramChunks.keys)
                    ramChunks.remove(victim)
                }
            }
        }

        private fun pickEvictionCandidateLocked(keys: Set<Long>): Long {
            var bestKey = keys.first()
            var bestScore = Long.MIN_VALUE
            for (k in keys) {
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

            while (!closed.get() && activeMainGen.get() == streamGen) {
                var ramHit: ByteArray? = null
                var usbSlot = -1
                var usbLen = 0

                synchronized(lock) {
                    if (activeMainGen.get() != streamGen) return -1
                    lastReadOffset = offset
                    if (chunkIdx >= 4) playbackStarted = true
                    if (readChunkCursor != chunkIdx) {
                        readChunkCursor = chunkIdx
                        lock.notifyAll()
                    }
                    if (tier == 3 && usbRaf != null) {
                        val s = usbChunkToSlot[chunkIdx]
                        if (s != null) {
                            usbSlot = s
                            usbLen = usbChunkLen[chunkIdx] ?: 0
                        }
                    } else {
                        ramHit = ramChunks[chunkIdx]
                    }
                }

                if (ramHit != null) {
                    val avail = (ramHit!!.size - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    System.arraycopy(ramHit!!, inChunkOff, dest, destOff, toCopy)
                    return toCopy
                }

                if (usbSlot >= 0 && usbLen > 0) {
                    val avail = (usbLen - inChunkOff).coerceAtLeast(0)
                    if (avail == 0) return -1
                    val toCopy = minOf(len, avail)
                    synchronized(diskLock) {
                        val raf = usbRaf ?: return -1
                        raf.seek(usbSlot.toLong() * CHUNK_SIZE + inChunkOff)
                        raf.readFully(dest, destOff, toCopy)
                    }
                    return toCopy
                }

                val waited = System.currentTimeMillis() - waitStart
                if (playbackStarted && !stalledNotified && waited >= 600) {
                    stalledNotified = true
                    triggerStallUpgrade("代理缓冲见底")
                }
                if (waited > 35_000) return -1

                synchronized(lock) {
                    if (!closed.get() && activeMainGen.get() == streamGen) lock.wait(120)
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
                var forwardChunks = 0L
                var c = readChunkCursor
                while (c < totalChunks && hasChunkLocked(c)) {
                    forwardChunks++
                    c++
                }
                val bufferedBytes = forwardChunks * CHUNK_SIZE
                val maxBytes = maxChunks.toLong() * CHUNK_SIZE
                val bufferedPos = (c * CHUNK_SIZE).coerceAtMost(totalLength)
                val label = when (tier) {
                    1 -> "T1 纯内存"
                    2 -> "T2 扩容内存"
                    else -> "T3 外接U盘"
                }
                CacheStats(
                    tier = tier,
                    tierLabel = label,
                    bufferedBytes = bufferedBytes,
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
            activeMainGen.incrementAndGet()
            sniffer = null
            snifferExecutor.shutdownNow()
            synchronized(clientLock) {
                try { activeMainSocket?.close() } catch (_: Exception) {}
                activeMainSocket = null
            }
            synchronized(lock) {
                ramChunks.clear()
                usbChunkToSlot.clear()
                usbChunkLen.clear()
                lock.notifyAll()
            }
            synchronized(diskLock) {
                try { usbRaf?.close() } catch (_: Exception) {}
                usbRaf = null
                try { usbFile?.delete() } catch (_: Exception) {}
                usbFile = null
            }
        }
    }
}
