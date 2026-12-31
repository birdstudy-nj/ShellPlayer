package com.mytv.player

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.util.Xml
import jcifs.CIFSContext
import jcifs.config.PropertyConfiguration
import jcifs.context.BaseContext
import jcifs.smb.NtlmPasswordAuthenticator
import jcifs.smb.SmbAuthException
import jcifs.smb.SmbFile
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.io.StringReader
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.Properties
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

interface RandomAccessStream : Closeable {
    fun length(): Long
    fun seek(position: Long)
    fun read(buffer: ByteArray, offset: Int, length: Int): Int

    /**
     * 线程安全、非阻塞地中断当前阻塞中的远程网络读取（供 Seek 抢占与退出播放使用）
     */
    fun abort() {
        try { close() } catch (_: Exception) {}
    }
}

interface MediaSource {
    fun listDirectory(path: String): List<MediaEntry>
    fun listFoldersAndFonts(path: String): List<MediaEntry>
    fun listSubtitles(dirPath: String): List<MediaEntry>
    fun getFileLength(path: String): Long
    fun openRandomAccess(path: String, knownLength: Long = -1L): RandomAccessStream
    fun readSmallFile(path: String, maxBytes: Int = 8 * 1024 * 1024): ByteArray

    /**
     * 流式拷贝文件到本地目标文件（供从本地/U盘/SMB/FTP/WebDAV 导入字体使用）
     */
    fun copyFileTo(
        path: String,
        destFile: File,
        maxBytes: Long = SubtitleFontManager.MAX_FONT_BYTES,
        knownLength: Long = -1L
    ): Long {
        openRandomAccess(path, knownLength).use { stream ->
            val len = stream.length()
            if (len > maxBytes) {
                throw IOException(
                    I18n.t(
                        "文件超过 ${maxBytes / (1024L * 1024L)}MB 上限",
                        "File exceeds ${maxBytes / (1024L * 1024L)}MB limit"
                    )
                )
            }
            stream.seek(0L)
            var total = 0L
            val buf = ByteArray(32 * 1024)
            FileOutputStream(destFile).use { fos ->
                while (true) {
                    val n = stream.read(buf, 0, buf.size)
                    if (n <= 0) break
                    total += n
                    if (total > maxBytes) {
                        throw IOException(
                            I18n.t(
                                "文件超过 ${maxBytes / (1024L * 1024L)}MB 上限",
                                "File exceeds ${maxBytes / (1024L * 1024L)}MB limit"
                            )
                        )
                    }
                    fos.write(buf, 0, n)
                }
                fos.flush()
            }
            return total
        }
    }
}

private object StreamAbortPool {
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "ShellStreamAbort").apply { isDaemon = true }
    }

    fun run(task: () -> Unit) {
        try {
            executor.execute(task)
        } catch (_: Exception) {
        }
    }
}

data class SourceTestResult(
    val success: Boolean,
    val negotiatedDialect: SmbDialect? = null,
    val message: String,
    val shares: List<String> = emptyList()
)

object MediaSourceFactory {
    fun create(shortcut: ShortcutItem): MediaSource {
        return when (shortcut.type) {
            SourceType.LOCAL -> LocalMediaSource()
            SourceType.SMB -> SmbMediaSource(shortcut)
            SourceType.FTP -> FtpMediaSource(shortcut)
            SourceType.WEBDAV -> WebDavMediaSource(shortcut)
        }
    }

    fun testConnection(shortcut: ShortcutItem): SourceTestResult {
        return when (shortcut.type) {
            SourceType.SMB -> SmbMediaSource.testConnection(shortcut)
            SourceType.FTP -> FtpMediaSource.testConnection(shortcut)
            SourceType.WEBDAV -> WebDavMediaSource.testConnection(shortcut)
            SourceType.LOCAL -> {
                val ok = File(shortcut.path).let { it.exists() && it.canRead() }
                SourceTestResult(
                    ok,
                    null,
                    if (ok) I18n.t("本地目录可访问", "Local folder accessible")
                    else I18n.t("目录不存在或无权限", "Folder not found or no permission")
                )
            }
        }
    }
}

object MediaPathHelper {
    fun parentDir(type: SourceType, filePath: String): String {
        return when (type) {
            SourceType.LOCAL -> File(filePath).parent ?: ""
            SourceType.SMB, SourceType.FTP, SourceType.WEBDAV -> {
                val clean = filePath.trim('/')
                val slash = clean.lastIndexOf('/')
                if (slash > 0) clean.substring(0, slash) else ""
            }
        }
    }
}

object StorageHelper {
    data class StorageRoot(
        val label: String,
        val path: String,
        val isExternalUsb: Boolean
    )

    private data class MountEntry(
        val device: String,
        val mountPoint: String,
        val fsType: String
    )

    // Linux SCSI/USB 块设备与 Android vold 主设备号 8（USB 大容量存储）
    private val USB_BLOCK_DEV_REGEX = Regex(
        """^/dev/block/(?:sd[a-z]\d*|vold/(?:public:|disk:)?8[:,]\d+)$"""
    )

    fun isInternalPath(canonicalPath: String): Boolean {
        val internal = try {
            Environment.getExternalStorageDirectory().canonicalPath
        } catch (_: Exception) {
            "/storage/emulated/0"
        }
        return canonicalPath == internal ||
            canonicalPath.startsWith("$internal/") ||
            canonicalPath.startsWith("/storage/emulated") ||
            canonicalPath.startsWith("/storage/sdcard0") ||
            canonicalPath.startsWith("/storage/nand") ||
            canonicalPath.startsWith("/mnt/internal_sd") ||
            canonicalPath.startsWith("/mnt/sdcard") ||
            canonicalPath.startsWith("/mnt/flash") ||
            canonicalPath.startsWith("/sdcard") ||
            canonicalPath.startsWith("/data")
    }

    private fun readProcMounts(): List<MountEntry> {
        val list = mutableListOf<MountEntry>()
        try {
            File("/proc/mounts").forEachLine { line ->
                val parts = line.trim().split(' ')
                if (parts.size >= 3) {
                    val dev = parts[0]
                    val mp = parts[1].replace("\\040", " ")
                    val fs = parts[2].lowercase(Locale.ROOT)
                    list.add(MountEntry(dev, mp, fs))
                }
            }
        } catch (_: Exception) {
        }
        return list
    }

    private fun isUsbBlockDevice(device: String): Boolean {
        if (USB_BLOCK_DEV_REGEX.matches(device)) return true
        val lower = device.lowercase(Locale.ROOT)
        if (lower.contains("mmcblk0") || lower.contains("nand") || lower.contains("mtdblock") ||
            lower.contains("loop") || lower.contains("dm-") || lower.contains("zram") ||
            lower.contains("tmpfs") || lower.contains("rootfs") || lower.contains("/data/media")
        ) {
            return false
        }
        return false
    }

    /**
     * 通过 /proc/mounts 内核挂载源鉴伪，彻底杜绝安卓 4.4.2 虚拟内置 Flash 被误判为外接 U 盘
     */
    fun isVerifiedExternalUsb(canonicalPath: String): Boolean {
        if (isInternalPath(canonicalPath)) return false
        val mounts = readProcMounts()
        if (mounts.isEmpty()) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                try { Environment.isExternalStorageRemovable(File(canonicalPath)) } catch (_: Exception) { false }
            } else false
        }

        val best = mounts
            .filter { m ->
                m.mountPoint == "/" ||
                    canonicalPath == m.mountPoint ||
                    canonicalPath.startsWith("${m.mountPoint.trimEnd('/')}/")
            }
            .maxByOrNull { it.mountPoint.length }
            ?: return false

        if (best.mountPoint == "/") return false
        if (isUsbBlockDevice(best.device)) return true

        val isFuseWrapper = best.fsType == "fuse" || best.fsType == "sdcardfs" || best.device == "/dev/fuse"
        if (isFuseWrapper) {
            if (best.device.contains("/data/media", ignoreCase = true)) return false
            val volName = best.mountPoint.trimEnd('/').substringAfterLast('/')
            if (volName.isNotBlank() && volName != "emulated" && volName != "self" && volName != "sdcard0") {
                val backingMediaRw = mounts.firstOrNull { m ->
                    m.mountPoint == "/mnt/media_rw/$volName" ||
                        (m.mountPoint.endsWith("/$volName") && m.mountPoint != best.mountPoint)
                }
                if (backingMediaRw != null && isUsbBlockDevice(backingMediaRw.device)) {
                    return true
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                val removable = try {
                    Environment.isExternalStorageRemovable(File(canonicalPath))
                } catch (_: Exception) {
                    false
                }
                if (removable) return true
            }
        }
        return false
    }

    fun detectStorageRoots(context: Context): List<StorageRoot> {
        val map = linkedMapOf<String, StorageRoot>()
        val internalLabel = I18n.t("电视内置存储", "Internal Storage")
        val usbLabel = I18n.t("外接U盘", "USB Drive")

        fun addDir(dir: File?, labelPrefix: String, isUsb: Boolean) {
            if (dir == null || !dir.exists() || !dir.isDirectory || !dir.canRead()) return
            val canonical = try {
                dir.canonicalPath
            } catch (_: Exception) {
                dir.absolutePath
            }
            if (map.containsKey(canonical)) return
            val actualUsb = isUsb && isVerifiedExternalUsb(canonical)
            if (isUsb && !actualUsb) return
            val label = if (actualUsb) "$labelPrefix (${dir.name})" else labelPrefix
            map[canonical] = StorageRoot(label, canonical, actualUsb)
        }

        addDir(Environment.getExternalStorageDirectory(), internalLabel, false)

        context.getExternalFilesDirs(null)?.forEach { appDir ->
            val p = appDir?.absolutePath ?: return@forEach
            val idx = p.indexOf("/Android/")
            if (idx > 0) {
                val root = File(p.substring(0, idx))
                val c = try { root.canonicalPath } catch (_: Exception) { root.absolutePath }
                if (!isInternalPath(c)) addDir(root, usbLabel, true)
            }
        }

        File("/storage").listFiles()?.forEach { dir ->
            if (dir.isDirectory && dir.name != "self" && dir.name != "emulated") {
                addDir(dir, usbLabel, true)
            }
        }

        listOf("/mnt/usb", "/mnt/udisk", "/mnt/usbotg", "/mnt/usbhost", "/mnt/media_rw").forEach { base ->
            val baseDir = File(base)
            if (baseDir.exists() && baseDir.isDirectory) {
                val subs = baseDir.listFiles()?.filter { it.isDirectory && it.canRead() }.orEmpty()
                if (subs.isEmpty()) {
                    addDir(baseDir, usbLabel, true)
                } else {
                    subs.forEach { sub -> addDir(sub, usbLabel, true) }
                }
            }
        }
        File("/mnt").listFiles()?.forEach { dir ->
            val lower = dir.name.lowercase(Locale.ROOT)
            if (dir.isDirectory && (lower.startsWith("usb") || lower.startsWith("udisk"))) {
                addDir(dir, usbLabel, true)
            }
        }

        return map.values.toList()
    }

    fun detectWritableUsbCacheDirs(context: Context): List<File> {
        val result = mutableListOf<File>()
        val candidates = mutableListOf<File>()

        context.getExternalFilesDirs(null)?.drop(1)?.forEach { dir ->
            if (dir != null) candidates.add(dir)
        }
        detectStorageRoots(context).filter { it.isExternalUsb }.forEach { root ->
            candidates.add(File(root.path))
        }

        val seen = mutableSetOf<String>()
        for (dir in candidates) {
            val canonical = try { dir.canonicalPath } catch (_: Exception) { dir.absolutePath }
            if (!seen.add(canonical)) continue
            if (isWritableUsbDir(dir)) {
                result.add(dir)
            }
        }
        return result
    }

    fun isWritableUsbDir(dir: File): Boolean {
        return try {
            val canonical = dir.canonicalPath
            if (!isVerifiedExternalUsb(canonical)) return false
            if (!dir.exists() || !dir.isDirectory) return false
            val stat = StatFs(canonical)
            if (stat.availableBytes < 350L * 1024 * 1024) return false
            val cacheDir = File(dir, ".shellplayer_cache")
            if (!cacheDir.exists()) cacheDir.mkdirs()
            val probe = File(cacheDir, ".write_probe")
            probe.writeText("ok")
            val ok = probe.exists()
            probe.delete()
            ok
        } catch (_: Exception) {
            false
        }
    }

    fun cleanAllTempCaches(context: Context): Int {
        var count = 0
        detectStorageRoots(context).filter { it.isExternalUsb }.forEach { root ->
            count += deleteCacheFolder(File(root.path, ".shellplayer_cache"))
        }
        context.getExternalFilesDirs(null)?.forEach { dir ->
            if (dir != null) count += deleteCacheFolder(File(dir, ".shellplayer_cache"))
        }
        count += deleteCacheFolder(File(context.cacheDir, "shell_temp"))
        return count
    }

    private fun deleteCacheFolder(folder: File): Int {
        if (!folder.exists() || !folder.isDirectory) return 0
        var removed = 0
        folder.listFiles()?.forEach { f ->
            if (f.isFile && f.delete()) removed++
        }
        return removed
    }
}

// ==================== 本地 / U 盘驱动 ====================

class LocalMediaSource : MediaSource {
    override fun listDirectory(path: String): List<MediaEntry> {
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) {
            throw IllegalStateException(
                I18n.t("目录不可读或外接 U 盘未连接：$path", "Folder unreadable or USB not connected: $path")
            )
        }
        val files = dir.listFiles() ?: return emptyList()
        val subtitleBases = files
            .filter { it.isFile && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val entries = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory) {
                entries.add(MediaEntry(f.name, f.absolutePath, true, 0L, f.lastModified()))
            } else if (MediaFormats.isVideo(f.name)) {
                val base = MediaFormats.baseNameOf(f.name).lowercase(Locale.ROOT)
                val hasSub = subtitleBases.any { it == base || it.startsWith("$base.") }
                entries.add(MediaEntry(f.name, f.absolutePath, false, f.length(), f.lastModified(), hasSub))
            }
        }
        return entries
    }

    override fun listFoldersAndFonts(path: String): List<MediaEntry> {
        val dir = File(path)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) {
            throw IllegalStateException(
                I18n.t("目录不可读或外接 U 盘未连接：$path", "Folder unreadable or USB not connected: $path")
            )
        }
        val files = dir.listFiles() ?: return emptyList()
        val entries = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f.name.startsWith(".")) continue
            if (f.isDirectory && f.canRead()) {
                entries.add(MediaEntry(f.name, f.absolutePath, true, 0L, f.lastModified()))
            } else if (f.isFile && SubtitleFontManager.isSupportedFontExt(f.name)) {
                entries.add(MediaEntry(f.name, f.absolutePath, false, f.length(), f.lastModified()))
            }
        }
        return entries
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        val dir = File(dirPath)
        if (!dir.exists() || !dir.isDirectory || !dir.canRead()) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.startsWith(".") && MediaFormats.isSubtitle(it.name) }
            ?.map { MediaEntry(it.name, it.absolutePath, false, it.length(), it.lastModified()) }
            ?.sortedWith(compareBy(NaturalOrderComparator) { it.name })
            .orEmpty()
    }

    override fun getFileLength(path: String): Long = File(path).length()

    override fun openRandomAccess(path: String, knownLength: Long): RandomAccessStream {
        val raf = RandomAccessFile(File(path), "r")
        val len = if (knownLength > 0L) knownLength else raf.length()
        return object : RandomAccessStream {
            @Volatile private var aborted = false
            override fun length(): Long = len
            override fun seek(position: Long) {
                if (aborted) throw IOException("Local stream aborted")
                raf.seek(position)
            }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (aborted) throw IOException("Local stream aborted")
                return raf.read(buffer, offset, length)
            }
            override fun abort() {
                aborted = true
                try { raf.close() } catch (_: Exception) {}
            }
            override fun close() {
                aborted = true
                raf.close()
            }
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        val f = File(path)
        val len = f.length().coerceAtMost(maxBytes.toLong()).toInt().coerceAtLeast(0)
        val out = ByteArray(len)
        f.inputStream().use { ins ->
            var off = 0
            while (off < len) {
                val n = ins.read(out, off, len - off)
                if (n <= 0) break
                off += n
            }
            return if (off == len) out else out.copyOf(off)
        }
    }
}

// ==================== SMB 3.0 / 2.0 / 1.0 自动探测驱动（非阻塞 abort() 中断） ====================

class SmbMediaSource(private val config: ShortcutItem) : MediaSource {

    @Volatile
    private var preferredDialect: SmbDialect? = resolvePreferredDialect()

    private fun resolvePreferredDialect(): SmbDialect? {
        if (config.negotiatedDialect.isNotBlank()) {
            val d = SmbDialect.fromName(config.negotiatedDialect)
            if (d != SmbDialect.AUTO) return d
        }
        return if (config.dialect != SmbDialect.AUTO) config.dialect else null
    }

    private fun buildContext(dialect: SmbDialect): CIFSContext {
        val props = Properties().apply {
            setProperty("jcifs.smb.client.connTimeout", "5000")
            setProperty("jcifs.smb.client.responseTimeout", "12000")
            setProperty("jcifs.smb.client.soTimeout", "15000")
            setProperty("jcifs.smb.client.dfs.disabled", "true")
            setProperty("jcifs.resolveOrder", "DNS")
            when (dialect) {
                SmbDialect.SMB3 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB300")
                    setProperty("jcifs.smb.client.maxVersion", "SMB311")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
                }
                SmbDialect.SMB2 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB202")
                    setProperty("jcifs.smb.client.maxVersion", "SMB210")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "true")
                }
                SmbDialect.SMB1 -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB1")
                    setProperty("jcifs.smb.client.maxVersion", "SMB1")
                    setProperty("jcifs.smb.client.useSMB2Negotiation", "false")
                }
                SmbDialect.AUTO -> {
                    setProperty("jcifs.smb.client.minVersion", "SMB1")
                    setProperty("jcifs.smb.client.maxVersion", "SMB311")
                }
            }
        }
        val base = BaseContext(PropertyConfiguration(props))
        return if (config.username.isBlank()) {
            base.withAnonymousCredentials()
        } else {
            base.withCredentials(NtlmPasswordAuthenticator(null, config.username, config.password))
        }
    }

    private fun buildSmbUrl(relativePath: String, isDir: Boolean): String {
        val hostPart = if (config.port != 445 && config.port > 0) "${config.host}:${config.port}" else config.host
        val cleanShare = config.share.trim('/')
        val cleanPath = relativePath.trim('/')
        val sb = StringBuilder("smb://").append(hostPart).append("/")
        if (cleanShare.isNotBlank()) {
            sb.append(cleanShare).append("/")
        }
        if (cleanPath.isNotBlank()) {
            sb.append(cleanPath)
            if (isDir) sb.append("/")
        }
        return sb.toString()
    }

    private fun <T> executeWithAutoDialect(block: (CIFSContext, SmbDialect) -> T): T {
        val order = linkedSetOf<SmbDialect>()
        preferredDialect?.let { order.add(it) }
        order.add(SmbDialect.SMB3)
        order.add(SmbDialect.SMB2)
        order.add(SmbDialect.SMB1)

        var lastError: Exception? = null
        for (dialect in order) {
            try {
                val ctx = buildContext(dialect)
                val result = block(ctx, dialect)
                preferredDialect = dialect
                return result
            } catch (e: SmbAuthException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (isNetworkUnreachable(e)) throw e
            }
        }
        throw lastError ?: IllegalStateException(I18n.t("SMB 连接失败", "SMB connection failed"))
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        return executeWithAutoDialect { ctx, _ ->
            val url = buildSmbUrl(path, true)
            val dir = SmbFile(url, ctx)
            val children = dir.listFiles() ?: return@executeWithAutoDialect emptyList()

            val subBases = children
                .filter {
                    val isDir = try { it.isDirectory } catch (_: Exception) { true }
                    !isDir && MediaFormats.isSubtitle(it.name.trimEnd('/'))
                }
                .map { MediaFormats.baseNameOf(it.name.trimEnd('/')).lowercase(Locale.ROOT) }
                .toSet()

            val result = mutableListOf<MediaEntry>()
            val baseRel = path.trim('/')
            for (child in children) {
                val rawName = child.name.trimEnd('/')
                if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                val isDir = try { child.isDirectory } catch (_: Exception) { true }
                val mtime = try { child.lastModified() } catch (_: Exception) { 0L }
                if (isDir) {
                    result.add(MediaEntry(rawName, childRel, true, 0L, mtime))
                } else if (MediaFormats.isVideo(rawName)) {
                    val baseName = MediaFormats.baseNameOf(rawName).lowercase(Locale.ROOT)
                    val hasSub = subBases.any { it == baseName || it.startsWith("$baseName.") }
                    val len = try { child.length() } catch (_: Exception) { 0L }
                    result.add(MediaEntry(rawName, childRel, false, len, mtime, hasSub))
                }
            }
            result
        }
    }

    override fun listFoldersAndFonts(path: String): List<MediaEntry> {
        return executeWithAutoDialect { ctx, _ ->
            val url = buildSmbUrl(path, true)
            val dir = SmbFile(url, ctx)
            val children = dir.listFiles() ?: return@executeWithAutoDialect emptyList()

            val result = mutableListOf<MediaEntry>()
            val baseRel = path.trim('/')
            for (child in children) {
                val rawName = child.name.trimEnd('/')
                if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                val isDir = try { child.isDirectory } catch (_: Exception) { true }
                val mtime = try { child.lastModified() } catch (_: Exception) { 0L }
                if (isDir) {
                    result.add(MediaEntry(rawName, childRel, true, 0L, mtime))
                } else if (SubtitleFontManager.isSupportedFontExt(rawName)) {
                    val len = try { child.length() } catch (_: Exception) { 0L }
                    result.add(MediaEntry(rawName, childRel, false, len, mtime))
                }
            }
            result
        }
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            executeWithAutoDialect { ctx, _ ->
                val url = buildSmbUrl(dirPath, true)
                val children = SmbFile(url, ctx).listFiles() ?: return@executeWithAutoDialect emptyList()
                val baseRel = dirPath.trim('/')
                val result = mutableListOf<MediaEntry>()
                for (child in children) {
                    val rawName = child.name.trimEnd('/')
                    if (rawName.startsWith(".") || rawName.endsWith("$")) continue
                    val isDir = try { child.isDirectory } catch (_: Exception) { true }
                    if (!isDir && MediaFormats.isSubtitle(rawName)) {
                        val childRel = if (baseRel.isEmpty()) rawName else "$baseRel/$rawName"
                        val len = try { child.length() } catch (_: Exception) { 0L }
                        val mtime = try { child.lastModified() } catch (_: Exception) { 0L }
                        result.add(MediaEntry(rawName, childRel, false, len, mtime))
                    }
                }
                result.sortedWith(compareBy(NaturalOrderComparator) { it.name })
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getFileLength(path: String): Long {
        return executeWithAutoDialect { ctx, _ ->
            SmbFile(buildSmbUrl(path, false), ctx).length()
        }
    }

    override fun openRandomAccess(path: String, knownLength: Long): RandomAccessStream {
        return executeWithAutoDialect { ctx, _ ->
            val smbFile = SmbFile(buildSmbUrl(path, false), ctx)
            val raf = smbFile.openRandomAccess("r")
            val len = if (knownLength > 0L) knownLength else raf.length()
            object : RandomAccessStream {
                private val stateLock = Any()
                @Volatile private var aborted = false
                private var readerThread: Thread? = null

                override fun length(): Long = len

                override fun seek(position: Long) {
                    if (aborted) throw IOException("SMB stream aborted")
                    raf.seek(position)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    synchronized(stateLock) {
                        if (aborted) throw IOException("SMB stream aborted")
                        readerThread = Thread.currentThread()
                    }
                    return try {
                        raf.read(buffer, offset, length)
                    } finally {
                        synchronized(stateLock) {
                            readerThread = null
                        }
                    }
                }

                override fun abort() {
                    aborted = true
                    val t = synchronized(stateLock) { readerThread }
                    t?.interrupt()
                    StreamAbortPool.run {
                        try { raf.close() } catch (_: Exception) {}
                    }
                }

                override fun close() {
                    aborted = true
                    try { raf.close() } catch (_: Exception) {}
                }
            }
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        return executeWithAutoDialect { ctx, _ ->
            val smbFile = SmbFile(buildSmbUrl(path, false), ctx)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(32 * 1024)
            var total = 0
            smbFile.openInputStream().use { ins ->
                while (total < maxBytes) {
                    val toRead = minOf(buf.size, maxBytes - total)
                    val n = ins.read(buf, 0, toRead)
                    if (n <= 0) break
                    baos.write(buf, 0, n)
                    total += n
                }
            }
            baos.toByteArray()
        }
    }

    companion object {
        private fun isNetworkUnreachable(e: Throwable): Boolean {
            var cur: Throwable? = e
            while (cur != null) {
                if (cur is ConnectException || cur is UnknownHostException || cur is SocketTimeoutException) {
                    return true
                }
                cur = cur.cause
            }
            return false
        }

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(
                    false,
                    null,
                    I18n.t("请填写服务器 IP 或主机名", "Please enter server IP or host")
                )
            }
            val tryOrder = listOf(SmbDialect.SMB3, SmbDialect.SMB2, SmbDialect.SMB1)
            val errors = mutableListOf<String>()

            for (dialect in tryOrder) {
                try {
                    val probeConfig = config.copy(dialect = dialect, negotiatedDialect = dialect.name)
                    val source = SmbMediaSource(probeConfig)
                    val entries = source.listDirectory(config.path)
                    val shares = if (config.share.isBlank() && config.path.isBlank()) {
                        entries.filter { it.isDirectory }.map { it.name }
                    } else emptyList()
                    return SourceTestResult(
                        success = true,
                        negotiatedDialect = dialect,
                        message = I18n.t(
                            "连接成功 · 已自动探测为 ${dialect.label}（共 ${entries.size} 项）",
                            "Connected · ${dialect.label} (${entries.size} items)"
                        ),
                        shares = shares
                    )
                } catch (e: SmbAuthException) {
                    return SourceTestResult(
                        false,
                        null,
                        I18n.t("认证失败：账号或密码不正确", "Auth failed: invalid username or password")
                    )
                } catch (e: Exception) {
                    if (isNetworkUnreachable(e)) {
                        return SourceTestResult(
                            false,
                            null,
                            I18n.t(
                                "网络不通或端口超时：请检查 IP、端口或网络状态",
                                "Network unreachable or timeout: check IP, port or network"
                            )
                        )
                    }
                    errors.add("${dialect.name}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            return SourceTestResult(
                false,
                null,
                I18n.t(
                    "SMB 3.0/2.0/1.0 均探测失败：${errors.lastOrNull() ?: "未知错误"}",
                    "SMB 3.0/2.0/1.0 all failed: ${errors.lastOrNull() ?: "Unknown error"}"
                )
            )
        }
    }
}

// ==================== FTP 驱动（64 位大文件 / UTF-8 & GB18030 自动探测 / 免重复查长度 + 异步 abort） ====================

class FtpMediaSource(private val config: ShortcutItem) : MediaSource {

    private fun serverKey(): String = "${config.host.trim()}:${if (config.port > 0) config.port else 21}"

    private fun openClient(encoding: String): FTPClient {
        val ftp = FTPClient()
        ftp.controlEncoding = encoding
        ftp.connectTimeout = 6000
        ftp.defaultTimeout = 12000
        val p = if (config.port > 0) config.port else 21
        ftp.connect(config.host.trim(), p)
        if (!FTPReply.isPositiveCompletion(ftp.replyCode)) {
            ftp.disconnect()
            throw IOException(
                I18n.t("FTP 服务器拒绝连接 (${ftp.replyCode})", "FTP server refused connection (${ftp.replyCode})")
            )
        }
        ftp.soTimeout = 15000
        val user = config.username.ifBlank { "anonymous" }
        val pass = if (config.username.isBlank()) "anonymous@" else config.password
        if (!ftp.login(user, pass)) {
            ftp.disconnect()
            throw IOException(
                I18n.t("FTP 登录认证失败：请检查用户名或密码", "FTP login failed: check username or password")
            )
        }
        ftp.enterLocalPassiveMode()
        ftp.setFileType(FTP.BINARY_FILE_TYPE)
        if (encoding.equals("UTF-8", ignoreCase = true)) {
            try {
                ftp.sendCommand("OPTS UTF8 ON")
            } catch (_: Exception) {
            }
        }
        return ftp
    }

    private fun closeQuietly(ftp: FTPClient?) {
        if (ftp == null) return
        try { if (ftp.isConnected) ftp.logout() } catch (_: Exception) {}
        try { if (ftp.isConnected) ftp.disconnect() } catch (_: Exception) {}
    }

    private fun remotePath(path: String): String {
        val clean = path.trim('/')
        return if (clean.isEmpty()) "/" else "/$clean"
    }

    private fun splitParentAndLeaf(path: String): Pair<String, String> {
        val clean = path.trim('/')
        val slash = clean.lastIndexOf('/')
        return if (slash > 0) {
            "/${clean.substring(0, slash)}" to clean.substring(slash + 1)
        } else {
            "/" to clean
        }
    }

    private fun hasNonAscii(text: String): Boolean = text.any { it.code > 127 }

    private fun looksGarbledInUtf8(files: Array<FTPFile>): Boolean {
        return files.any { f ->
            val name = f?.name ?: return@any false
            name.indexOf('\uFFFD') >= 0 || name.any { it in '\u0080'..'\u009F' }
        }
    }

    private fun hasValidCjk(files: Array<FTPFile>): Boolean {
        return files.any { f ->
            val name = f?.name ?: return@any false
            name.any { it in '\u4E00'..'\u9FFF' }
        }
    }

    private fun changeDirectorySafely(ftp: FTPClient, dir: String): Boolean {
        if (dir == "/" || dir.isEmpty()) {
            try { ftp.changeWorkingDirectory("/") } catch (_: Exception) {}
            return true
        }
        if (ftp.changeWorkingDirectory(dir)) return true
        try { ftp.changeWorkingDirectory("/") } catch (_: Exception) {}
        for (seg in dir.trim('/').split('/').filter { it.isNotEmpty() }) {
            if (!ftp.changeWorkingDirectory(seg)) return false
        }
        return true
    }

    private fun listInCurrentDir(ftp: FTPClient): Array<FTPFile> {
        val hasMlsd = try { ftp.hasFeature("MLSD") } catch (_: Exception) { false }
        if (hasMlsd) {
            val mlsd = try {
                ftp.mlistDir()?.filter { f ->
                    val n = f?.name?.trimEnd('/') ?: ""
                    n.isNotEmpty() && n != "." && n != ".."
                }
            } catch (_: Exception) {
                null
            }
            if (!mlsd.isNullOrEmpty()) return mlsd.toTypedArray()
        }
        return ftp.listFiles()
            ?.filter { f ->
                val n = f?.name?.trimEnd('/') ?: ""
                n.isNotEmpty() && n != "." && n != ".."
            }
            ?.toTypedArray()
            ?: emptyArray()
    }

    private fun listRawInCurrentEncoding(ftp: FTPClient, dir: String): Array<FTPFile> {
        if (!changeDirectorySafely(ftp, dir)) {
            throw IOException(I18n.t("无法进入 FTP 目录：$dir", "Cannot enter FTP folder: $dir"))
        }
        return listInCurrentDir(ftp)
    }

    private fun listRawWithAutoEncoding(path: String): Array<FTPFile> {
        val key = serverKey()
        val dir = remotePath(path)
        val cached = encodingCache[key]
        val gb = chineseFallbackCharset()

        if (cached != null) {
            val ftp = openClient(cached)
            try {
                val files = listRawInCurrentEncoding(ftp, dir)
                if (cached.equals("UTF-8", true) && looksGarbledInUtf8(files)) {
                    encodingCache[key] = gb
                } else {
                    return files
                }
            } catch (e: IOException) {
                if (hasNonAscii(dir)) {
                    val alt = if (cached.equals("UTF-8", true)) gb else "UTF-8"
                    closeQuietly(ftp)
                    val ftp2 = openClient(alt)
                    return try {
                        val files2 = listRawInCurrentEncoding(ftp2, dir)
                        encodingCache[key] = alt
                        files2
                    } finally {
                        closeQuietly(ftp2)
                    }
                }
                throw e
            } finally {
                closeQuietly(ftp)
            }
            val ftpGb = openClient(gb)
            return try {
                listRawInCurrentEncoding(ftpGb, dir)
            } finally {
                closeQuietly(ftpGb)
            }
        }

        var utf8Error: IOException? = null
        val ftpUtf8 = openClient("UTF-8")
        try {
            val files = listRawInCurrentEncoding(ftpUtf8, dir)
            if (!looksGarbledInUtf8(files)) {
                if (hasValidCjk(files)) encodingCache[key] = "UTF-8"
                return files
            }
        } catch (e: IOException) {
            if (!hasNonAscii(dir)) throw e
            utf8Error = e
        } finally {
            closeQuietly(ftpUtf8)
        }

        val ftpGb = openClient(gb)
        return try {
            val filesGb = listRawInCurrentEncoding(ftpGb, dir)
            encodingCache[key] = gb
            filesGb
        } catch (e: IOException) {
            throw utf8Error ?: e
        } finally {
            closeQuietly(ftpGb)
        }
    }

    private fun encodingTryOrder(path: String): List<String> {
        val gb = chineseFallbackCharset()
        val cached = encodingCache[serverKey()]
        if (cached != null) {
            return if (hasNonAscii(path)) {
                val other = if (cached.equals("UTF-8", true)) gb else "UTF-8"
                listOf(cached, other)
            } else {
                listOf(cached)
            }
        }
        return if (hasNonAscii(path)) listOf("UTF-8", gb) else listOf("UTF-8")
    }

    private fun openFileStream(ftp: FTPClient, path: String, restartOffset: Long = 0L): InputStream? {
        val (parent, leaf) = splitParentAndLeaf(path)
        if (leaf.isNotEmpty() && changeDirectorySafely(ftp, parent)) {
            if (restartOffset > 0L) ftp.restartOffset = restartOffset
            ftp.retrieveFileStream(leaf)?.let { return it }
        }
        val rp = remotePath(path)
        if (restartOffset > 0L) ftp.restartOffset = restartOffset
        return ftp.retrieveFileStream(rp)
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        val files = listRawWithAutoEncoding(path)
        val subBases = files
            .filter { it != null && !it.isDirectory && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val baseRel = path.trim('/')
        val out = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f == null) continue
            val name = f.name?.trimEnd('/') ?: continue
            if (name.isEmpty() || name == "." || name == ".." || name.startsWith(".")) continue
            val rel = if (baseRel.isEmpty()) name else "$baseRel/$name"
            val mtime = f.timestamp?.timeInMillis ?: 0L
            when {
                f.isDirectory -> out.add(MediaEntry(name, rel, true, 0L, mtime))
                MediaFormats.isVideo(name) -> {
                    val base = MediaFormats.baseNameOf(name).lowercase(Locale.ROOT)
                    val hasSub = subBases.any { it == base || it.startsWith("$base.") }
                    out.add(MediaEntry(name, rel, false, f.size.coerceAtLeast(0L), mtime, hasSub))
                }
                f.isSymbolicLink && MediaFormats.extOf(name).isEmpty() -> {
                    out.add(MediaEntry(name, rel, true, 0L, mtime))
                }
            }
        }
        return out
    }

    override fun listFoldersAndFonts(path: String): List<MediaEntry> {
        val files = listRawWithAutoEncoding(path)
        val baseRel = path.trim('/')
        val out = mutableListOf<MediaEntry>()
        for (f in files) {
            if (f == null) continue
            val name = f.name?.trimEnd('/') ?: continue
            if (name.isEmpty() || name == "." || name == ".." || name.startsWith(".")) continue
            val rel = if (baseRel.isEmpty()) name else "$baseRel/$name"
            val mtime = f.timestamp?.timeInMillis ?: 0L
            when {
                f.isDirectory -> out.add(MediaEntry(name, rel, true, 0L, mtime))
                SubtitleFontManager.isSupportedFontExt(name) -> {
                    out.add(MediaEntry(name, rel, false, f.size.coerceAtLeast(0L), mtime))
                }
                f.isSymbolicLink && MediaFormats.extOf(name).isEmpty() -> {
                    out.add(MediaEntry(name, rel, true, 0L, mtime))
                }
            }
        }
        return out
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            val files = listRawWithAutoEncoding(dirPath)
            val baseRel = dirPath.trim('/')
            files.filter { it != null && !it.isDirectory && !it.name.startsWith(".") && MediaFormats.isSubtitle(it.name) }
                .map { f ->
                    val rel = if (baseRel.isEmpty()) f.name else "$baseRel/${f.name}"
                    MediaEntry(f.name, rel, false, f.size.coerceAtLeast(0L), f.timestamp?.timeInMillis ?: 0L)
                }
                .sortedWith(compareBy(NaturalOrderComparator) { it.name })
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getFileLength(path: String): Long {
        val rp = remotePath(path)
        val (parent, leaf) = splitParentAndLeaf(path)
        for (enc in encodingTryOrder(path)) {
            val ftp = openClient(enc)
            try {
                if (leaf.isNotEmpty() && changeDirectorySafely(ftp, parent)) {
                    val szLeaf = try { ftp.getSize(leaf)?.trim()?.toLongOrNull() } catch (_: Exception) { null }
                    if (szLeaf != null && szLeaf > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        return szLeaf
                    }
                    val mlstLeaf = try { ftp.mlistFile(leaf)?.size } catch (_: Exception) { null }
                    if (mlstLeaf != null && mlstLeaf > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        return mlstLeaf
                    }
                    val found = listInCurrentDir(ftp).firstOrNull { it.name?.trimEnd('/') == leaf }
                    if (found != null && found.size > 0L) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        return found.size
                    }
                }
                val sz = try { ftp.getSize(rp)?.trim()?.toLongOrNull() } catch (_: Exception) { null }
                if (sz != null && sz > 0L) {
                    if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                    return sz
                }
            } catch (_: Exception) {
            } finally {
                closeQuietly(ftp)
            }
        }
        return 0L
    }

    override fun openRandomAccess(path: String, knownLength: Long): RandomAccessStream {
        val totalLen = if (knownLength > 0L) knownLength else getFileLength(path)
        return object : RandomAccessStream {
            private val stateLock = Any()
            @Volatile private var aborted = false
            private var client: FTPClient? = null
            private var ins: InputStream? = null
            private var cursor: Long = 0L
            private var streamPos: Long = -1L

            override fun length(): Long = totalLen

            override fun seek(position: Long) {
                if (aborted) throw IOException("FTP stream aborted")
                cursor = position.coerceAtLeast(0L)
            }

            private fun ensureStream(): InputStream {
                synchronized(stateLock) {
                    if (aborted) throw IOException("FTP stream aborted")
                    val existing = ins
                    if (existing != null && streamPos == cursor) return existing
                }
                closeStreamOnly(async = false)
                var lastErr = I18n.t("无法打开文件流", "Unable to open file stream")
                for (enc in encodingTryOrder(path)) {
                    if (aborted) throw IOException("FTP stream aborted")
                    val ftp = openClient(enc)
                    val s = openFileStream(ftp, path, cursor)
                    if (s != null) {
                        if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                        val killed: Boolean
                        synchronized(stateLock) {
                            if (aborted) {
                                killed = true
                            } else {
                                client = ftp
                                ins = s
                                streamPos = cursor
                                killed = false
                            }
                        }
                        if (killed) {
                            StreamAbortPool.run {
                                try { s.close() } catch (_: Exception) {}
                                try { ftp.disconnect() } catch (_: Exception) {}
                            }
                            throw IOException("FTP stream aborted")
                        }
                        return s
                    }
                    lastErr = ftp.replyString?.trim() ?: lastErr
                    closeQuietly(ftp)
                }
                throw IOException(I18n.t("FTP 打开视频流失败：$lastErr", "FTP open stream failed: $lastErr"))
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (aborted) throw IOException("FTP stream aborted")
                val localIns = ensureStream()
                val n = localIns.read(buffer, offset, length)
                if (n > 0) {
                    synchronized(stateLock) {
                        cursor += n
                        streamPos += n
                    }
                }
                return n
            }

            private fun closeStreamOnly(async: Boolean) {
                val s: InputStream?
                val c: FTPClient?
                synchronized(stateLock) {
                    s = ins
                    ins = null
                    c = client
                    client = null
                    streamPos = -1L
                }
                val action: () -> Unit = {
                    try { s?.close() } catch (_: Exception) {}
                    try { c?.disconnect() } catch (_: Exception) {}
                }
                if (async) StreamAbortPool.run(action) else action()
            }

            override fun abort() {
                aborted = true
                closeStreamOnly(async = true)
            }

            override fun close() {
                aborted = true
                closeStreamOnly(async = false)
            }
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        var lastErr = I18n.t("无法读取 FTP 文件", "Unable to read FTP file")
        for (enc in encodingTryOrder(path)) {
            val ftp = openClient(enc)
            try {
                val s = openFileStream(ftp, path, 0L)
                if (s != null) {
                    if (hasNonAscii(path)) encodingCache[serverKey()] = enc
                    val baos = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    s.use { ins ->
                        while (total < maxBytes) {
                            val n = ins.read(buf, 0, minOf(buf.size, maxBytes - total))
                            if (n <= 0) break
                            baos.write(buf, 0, n)
                            total += n
                        }
                    }
                    return baos.toByteArray()
                }
                lastErr = ftp.replyString?.trim() ?: lastErr
            } finally {
                closeQuietly(ftp)
            }
        }
        throw IOException(I18n.t("无法读取 FTP 文件：$lastErr", "Unable to read FTP file: $lastErr"))
    }

    companion object {
        private val encodingCache = ConcurrentHashMap<String, String>()

        private fun chineseFallbackCharset(): String {
            return when {
                Charset.isSupported("GB18030") -> "GB18030"
                Charset.isSupported("GBK") -> "GBK"
                else -> "GB2312"
            }
        }

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(
                    false,
                    null,
                    I18n.t("请填写 FTP 服务器 IP 或主机名", "Please enter FTP server IP or host")
                )
            }
            return try {
                val key = "${config.host.trim()}:${if (config.port > 0) config.port else 21}"
                encodingCache.remove(key)
                val entries = FtpMediaSource(config).listDirectory(config.path)
                val encLabel = encodingCache[key] ?: I18n.t("UTF-8/自动", "UTF-8/Auto")
                SourceTestResult(
                    true,
                    null,
                    I18n.t(
                        "FTP 连接成功 · 编码 $encLabel（共 ${entries.size} 项）",
                        "FTP connected · Encoding $encLabel (${entries.size} items)"
                    )
                )
            } catch (e: Exception) {
                SourceTestResult(
                    false,
                    null,
                    I18n.t(
                        "FTP 连接失败：${e.message ?: e.javaClass.simpleName}",
                        "FTP connection failed: ${e.message ?: e.javaClass.simpleName}"
                    )
                )
            }
        }
    }
}

// ==================== WebDAV 驱动（OkHttp 3.12.13 + TLS 1.2 + 免重复 HEAD + Call.cancel() 即时中断） ====================

class WebDavMediaSource(private val config: ShortcutItem) : MediaSource {

    private val baseUrl: String = normalizeBaseUrl(config.host)
    private val basePathDecoded: String = extractDecodedPath(baseUrl).trimEnd('/')
    private val authHeader: String? = if (config.username.isNotBlank()) {
        Credentials.basic(config.username, config.password, Charsets.UTF_8)
    } else null

    private fun buildUrl(relativePath: String, isDir: Boolean): String {
        val clean = relativePath.trim('/')
        if (clean.isEmpty()) return if (isDir) "$baseUrl/" else baseUrl
        val encoded = clean.split("/")
            .filter { it.isNotEmpty() }
            .joinToString("/") { seg ->
                URLEncoder.encode(seg, "UTF-8").replace("+", "%20")
            }
        return if (isDir) "$baseUrl/$encoded/" else "$baseUrl/$encoded"
    }

    private fun reqBuilder(url: String): Request.Builder {
        val b = Request.Builder().url(url)
        if (authHeader != null) b.header("Authorization", authHeader)
        return b
    }

    private data class DavItem(
        val name: String,
        val relPath: String,
        val isDir: Boolean,
        val size: Long,
        val lastModified: Long
    )

    private fun propfind(relativePath: String): List<DavItem> {
        val url = buildUrl(relativePath, true)
        val xmlMediaType = MediaType.parse("application/xml; charset=utf-8")
        val body = RequestBody.create(
            xmlMediaType,
            """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:allprop/></d:propfind>"""
        )

        val req = reqBuilder(url)
            .method("PROPFIND", body)
            .header("Depth", "1")
            .build()

        val xmlText = sharedClient.newCall(req).execute().use { resp ->
            val code = resp.code()
            when (code) {
                401, 403 -> throw IOException(
                    I18n.t("WebDAV 认证失败 ($code)：请检查账号密码", "WebDAV auth failed ($code): check credentials")
                )
                404 -> throw IOException(
                    I18n.t("WebDAV 目录不存在 (404)", "WebDAV folder not found (404)")
                )
            }
            if (code !in 200..299) {
                throw IOException(I18n.t("WebDAV 请求失败 (HTTP $code)", "WebDAV request failed (HTTP $code)"))
            }
            resp.body()?.string() ?: ""
        }

        val currentFullDecoded = listOf(basePathDecoded, relativePath.trim('/'))
            .filter { it.isNotBlank() }
            .joinToString("/")
            .trim('/')

        return parsePropfindXml(xmlText, currentFullDecoded)
    }

    private fun parsePropfindXml(xmlText: String, currentFullDecoded: String): List<DavItem> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
        parser.setInput(StringReader(xmlText))

        val items = mutableListOf<DavItem>()
        var inResponse = false
        var inResourceType = false
        var curHref = ""
        var curIsDir = false
        var curSize = 0L
        var curModified = 0L
        var curTag = ""

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name?.lowercase(Locale.ROOT) ?: ""
                    curTag = name
                    when (name) {
                        "response" -> {
                            inResponse = true
                            curHref = ""
                            curIsDir = false
                            curSize = 0L
                            curModified = 0L
                        }
                        "resourcetype" -> if (inResponse) inResourceType = true
                        "collection" -> if (inResponse && inResourceType) curIsDir = true
                    }
                }
                XmlPullParser.TEXT -> {
                    if (inResponse) {
                        val txt = parser.text?.trim() ?: ""
                        if (txt.isNotEmpty()) {
                            when (curTag) {
                                "href" -> curHref += txt
                                "getcontentlength" -> curSize = txt.toLongOrNull() ?: curSize
                                "getlastmodified" -> curModified = parseHttpDate(txt)
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val name = parser.name?.lowercase(Locale.ROOT) ?: ""
                    curTag = ""
                    when (name) {
                        "resourcetype" -> inResourceType = false
                        "response" -> {
                            inResponse = false
                            if (curHref.isNotBlank()) {
                                val decodedFull = extractDecodedPath(curHref).trim('/')
                                if (decodedFull != currentFullDecoded) {
                                    val basePrefix = basePathDecoded.trim('/')
                                    val rel = when {
                                        basePrefix.isEmpty() -> decodedFull
                                        decodedFull.startsWith("$basePrefix/") -> decodedFull.removePrefix("$basePrefix/")
                                        decodedFull == basePrefix -> ""
                                        else -> decodedFull
                                    }.trim('/')
                                    val leafName = rel.substringAfterLast('/')
                                    if (leafName.isNotBlank() && !leafName.startsWith(".")) {
                                        val isDirectory = curIsDir || curHref.endsWith("/")
                                        items.add(DavItem(leafName, rel, isDirectory, curSize, curModified))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            event = parser.next()
        }
        return items
    }

    override fun listDirectory(path: String): List<MediaEntry> {
        val raw = propfind(path)
        val subBases = raw
            .filter { !it.isDir && MediaFormats.isSubtitle(it.name) }
            .map { MediaFormats.baseNameOf(it.name).lowercase(Locale.ROOT) }
            .toSet()

        val out = mutableListOf<MediaEntry>()
        for (item in raw) {
            if (item.isDir) {
                out.add(MediaEntry(item.name, item.relPath, true, 0L, item.lastModified))
            } else if (MediaFormats.isVideo(item.name)) {
                val base = MediaFormats.baseNameOf(item.name).lowercase(Locale.ROOT)
                val hasSub = subBases.any { it == base || it.startsWith("$base.") }
                out.add(MediaEntry(item.name, item.relPath, false, item.size, item.lastModified, hasSub))
            }
        }
        return out
    }

    override fun listFoldersAndFonts(path: String): List<MediaEntry> {
        val raw = propfind(path)
        val out = mutableListOf<MediaEntry>()
        for (item in raw) {
            if (item.isDir) {
                out.add(MediaEntry(item.name, item.relPath, true, 0L, item.lastModified))
            } else if (SubtitleFontManager.isSupportedFontExt(item.name)) {
                out.add(MediaEntry(item.name, item.relPath, false, item.size, item.lastModified))
            }
        }
        return out
    }

    override fun listSubtitles(dirPath: String): List<MediaEntry> {
        return try {
            propfind(dirPath)
                .filter { !it.isDir && MediaFormats.isSubtitle(it.name) }
                .map { MediaEntry(it.name, it.relPath, false, it.size, it.lastModified) }
                .sortedWith(compareBy(NaturalOrderComparator) { it.name })
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun getFileLength(path: String): Long {
        val url = buildUrl(path, false)
        val headReq = reqBuilder(url).head().build()
        try {
            sharedClient.newCall(headReq).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (resp.isSuccessful && len > 0L) return len
            }
        } catch (_: Exception) {
        }

        val probeReq = reqBuilder(url).header("Range", "bytes=0-0").get().build()
        sharedClient.newCall(probeReq).execute().use { resp ->
            val cr = resp.header("Content-Range")
            val total = cr?.substringAfterLast("/")?.toLongOrNull()
            if (total != null && total > 0L) return total
            return resp.header("Content-Length")?.toLongOrNull() ?: 0L
        }
    }

    override fun openRandomAccess(path: String, knownLength: Long): RandomAccessStream {
        val totalLen = if (knownLength > 0L) knownLength else getFileLength(path)
        val url = buildUrl(path, false)
        return object : RandomAccessStream {
            private val stateLock = Any()
            @Volatile private var aborted = false
            private var activeCall: Call? = null
            private var activeResp: Response? = null
            private var ins: InputStream? = null
            private var cursor: Long = 0L
            private var streamPos: Long = -1L

            override fun length(): Long = totalLen

            override fun seek(position: Long) {
                if (aborted) throw IOException("WebDAV stream aborted")
                cursor = position.coerceAtLeast(0L)
            }

            private fun ensureStream(): InputStream {
                synchronized(stateLock) {
                    if (aborted) throw IOException("WebDAV stream aborted")
                    val existing = ins
                    if (existing != null && streamPos == cursor) return existing
                }
                closeStreamOnly(async = false)
                if (aborted) throw IOException("WebDAV stream aborted")

                val targetOffset = cursor
                val req = reqBuilder(url)
                    .header("Range", "bytes=$targetOffset-")
                    .get()
                    .build()
                val call = sharedClient.newCall(req)
                synchronized(stateLock) {
                    if (aborted) {
                        call.cancel()
                        throw IOException("WebDAV stream aborted")
                    }
                    activeCall = call
                }

                val resp = call.execute()
                val code = resp.code()
                if (!resp.isSuccessful && code != 206) {
                    resp.close()
                    throw IOException(I18n.t("WebDAV 读取流失败 (HTTP $code)", "WebDAV stream failed (HTTP $code)"))
                }
                val body = resp.body() ?: run {
                    resp.close()
                    throw IOException(I18n.t("WebDAV 响应体为空", "Empty WebDAV response"))
                }
                val stream = body.byteStream()
                val killed: Boolean
                synchronized(stateLock) {
                    if (aborted) {
                        killed = true
                    } else {
                        activeResp = resp
                        ins = stream
                        streamPos = targetOffset
                        killed = false
                    }
                }
                if (killed) {
                    StreamAbortPool.run {
                        try { stream.close() } catch (_: Exception) {}
                        try { resp.close() } catch (_: Exception) {}
                    }
                    throw IOException("WebDAV stream aborted")
                }

                if (code == 200 && targetOffset > 0L) {
                    var rem = targetOffset
                    val skipBuf = ByteArray(16 * 1024)
                    while (rem > 0L && !aborted) {
                        val n = stream.read(skipBuf, 0, minOf(skipBuf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        rem -= n
                    }
                    if (aborted) throw IOException("WebDAV stream aborted")
                }
                return stream
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (aborted) throw IOException("WebDAV stream aborted")
                val localIns = ensureStream()
                val n = localIns.read(buffer, offset, length)
                if (n > 0) {
                    synchronized(stateLock) {
                        cursor += n
                        streamPos += n
                    }
                }
                return n
            }

            private fun closeStreamOnly(async: Boolean) {
                val c: Call?
                val s: InputStream?
                val r: Response?
                synchronized(stateLock) {
                    c = activeCall
                    activeCall = null
                    s = ins
                    ins = null
                    r = activeResp
                    activeResp = null
                    streamPos = -1L
                }
                try { c?.cancel() } catch (_: Exception) {}
                val closeAction: () -> Unit = {
                    try { s?.close() } catch (_: Exception) {}
                    try { r?.close() } catch (_: Exception) {}
                }
                if (async) StreamAbortPool.run(closeAction) else closeAction()
            }

            override fun abort() {
                aborted = true
                closeStreamOnly(async = true)
            }

            override fun close() {
                aborted = true
                closeStreamOnly(async = false)
            }
        }
    }

    override fun readSmallFile(path: String, maxBytes: Int): ByteArray {
        val req = reqBuilder(buildUrl(path, false)).get().build()
        sharedClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw IOException(I18n.t("WebDAV 下载失败 (HTTP ${resp.code()})", "WebDAV download failed (HTTP ${resp.code()})"))
            }
            val stream = resp.body()?.byteStream() ?: return ByteArray(0)
            val baos = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (total < maxBytes) {
                val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                baos.write(buf, 0, n)
                total += n
            }
            return baos.toByteArray()
        }
    }

    companion object {
        private val sharedClient: OkHttpClient by lazy {
            val builder = OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true)
            Tls12Compat.configureOkHttp(builder, trustAllCerts = true).build()
        }

        fun normalizeBaseUrl(raw: String): String {
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty()) return ""
            return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }

        private fun extractDecodedPath(urlOrPath: String): String {
            val rawPath = try {
                if (urlOrPath.startsWith("http://", true) || urlOrPath.startsWith("https://", true)) {
                    URI.create(urlOrPath).rawPath ?: ""
                } else {
                    urlOrPath.substringBefore("?")
                }
            } catch (_: Exception) {
                urlOrPath.substringAfter("://", urlOrPath).substringAfter("/", "").let { "/$it" }
            }
            return try {
                URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                rawPath
            }
        }

        private fun parseHttpDate(raw: String): Long {
            val patterns = listOf(
                "EEE, dd MMM yyyy HH:mm:ss zzz",
                "yyyy-MM-dd'T'HH:mm:ss'Z'"
            )
            for (p in patterns) {
                try {
                    val fmt = SimpleDateFormat(p, Locale.US)
                    fmt.timeZone = TimeZone.getTimeZone("GMT")
                    val d = fmt.parse(raw)
                    if (d != null) return d.time
                } catch (_: Exception) {
                }
            }
            return 0L
        }

        fun testConnection(config: ShortcutItem): SourceTestResult {
            if (config.host.isBlank()) {
                return SourceTestResult(
                    false,
                    null,
                    I18n.t(
                        "请填写 WebDAV 服务地址（如 http://192.168.1.9:5244/dav）",
                        "Please enter WebDAV URL (e.g. http://192.168.1.9:5244/dav)"
                    )
                )
            }
            return try {
                val entries = WebDavMediaSource(config).listDirectory(config.path)
                SourceTestResult(
                    true,
                    null,
                    I18n.t("WebDAV 连接成功（共 ${entries.size} 项）", "WebDAV connected (${entries.size} items)")
                )
            } catch (e: Exception) {
                SourceTestResult(
                    false,
                    null,
                    I18n.t(
                        "WebDAV 连接失败：${e.message ?: e.javaClass.simpleName}",
                        "WebDAV connection failed: ${e.message ?: e.javaClass.simpleName}"
                    )
                )
            }
        }
    }
}
