package app.nestbox.engine.rom

import android.content.Context
import android.net.Uri
import app.nestbox.vm.Catalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Downloaded system images, shared by every machine that uses them: filesDir/roms/<romId>.
 * Runs in the machine's process, where the foreground service keeps long downloads alive.
 */
class RomStore(private val context: Context) {
    private val dir = File(context.filesDir, "roms").apply { mkdirs() }

    fun fileFor(rom: Catalog.Rom, vmId: String): File = when (rom.source) {
        // Imports belong to one machine.
        Catalog.Source.Import -> File(dir, "import-$vmId.vrom")
        else -> File(dir, rom.id + ".vrom")
    }

    /** Makes sure the ROM file is on disk and returns it. [progress] gets 0..1 and a status line. */
    suspend fun ensure(rom: Catalog.Rom, vmId: String, importUri: String?, progress: (Float, String) -> Unit): File =
        withContext(Dispatchers.IO) {
            val out = fileFor(rom, vmId)
            if (out.isFile && out.length() > 0) return@withContext out
            when (val src = rom.source) {
                is Catalog.Source.File -> {
                    // Copied to the phone by USB: read it where it is instead of downloading
                    findLocal(src.bytes, src.sha256, progress)?.let { return@withContext it }
                    download(src, out, "Downloading system", progress)
                }
                is Catalog.Source.Waydroid -> throw IOException("Waydroid ROMs are fetched with ensureWaydroid")
                Catalog.Source.Import -> copyImport(importUri ?: throw IOException("No ROM file was chosen"), out, progress)
            }
            out
        }

    /**
     * A download the user already copied to the phone (by USB): any file of the exact size in
     * /sdcard/VMEngine/roms or /sdcard/Download whose SHA-256 matches. Read in place, not copied.
     */
    private fun findLocal(bytes: Long, sha256: String, progress: (Float, String) -> Unit): File? {
        @Suppress("DEPRECATION")
        val sd = android.os.Environment.getExternalStorageDirectory()
        val dirs = listOf(File(sd, "VMEngine/roms"), File(sd, "Download"), File(sd, "VMEngine"))
        for (d in dirs) {
            val files = runCatching { d.listFiles() }.getOrNull() ?: continue
            for (f in files) {
                if (!f.isFile || f.length() != bytes) continue
                progress(0f, "Checking ${f.name}")
                if (runCatching { sha256(f) }.getOrNull().equals(sha256, ignoreCase = true)) return f
            }
        }
        return null
    }

    fun delete(rom: Catalog.Rom, vmId: String) {
        if (rom.source == Catalog.Source.Import) fileFor(rom, vmId).delete()
    }

    /** Both zips of a Waydroid ROM (system, vendor), kept for every machine that uses them. */
    suspend fun ensureWaydroid(rom: Catalog.Rom, progress: (Float, String) -> Unit): Pair<File, File> =
        withContext(Dispatchers.IO) {
            val src = rom.source as Catalog.Source.Waydroid
            val share = src.system.bytes.toFloat() / src.bytes
            val system = ensureFile(src.system, File(dir, zipName(src.system.url)), "Downloading system") { p, t -> progress(p * share, t) }
            val vendor = ensureFile(src.vendor, File(dir, zipName(src.vendor.url)), "Downloading vendor") { p, t -> progress(share + p * (1 - share), t) }
            system to vendor
        }

    /** "…/lineage-…-vendor.zip/download" -> "lineage-…-vendor.zip": systems sharing a vendor share its download. */
    private fun zipName(url: String) = url.removeSuffix("/download").substringAfterLast('/')

    private suspend fun ensureFile(src: Catalog.Source.File, out: File, label: String, progress: (Float, String) -> Unit): File {
        if (out.isFile && out.length() == src.bytes) return out
        findLocal(src.bytes, src.sha256, progress)?.let { return it }
        download(src, out, label, progress)
        return out
    }

    private suspend fun download(src: Catalog.Source.File, out: File, label: String, progress: (Float, String) -> Unit) {
        val part = File(out.path + ".part")
        if (src.bytes < PARALLEL_MIN || !parallelDownload(src, part, label, progress)) {
            File(part.path + ".seg").delete()
            val conn = open(src.url, part.length())
            val resumed = conn.responseCode == HttpURLConnection.HTTP_PARTIAL
            if (!resumed) part.delete()
            conn.inputStream.use { input ->
                java.io.FileOutputStream(part, resumed).use { os ->
                    copy(input, os, part.length(), src.bytes, label, progress)
                }
            }
        }
        progress(1f, "Checking download")
        val sha = sha256(part)
        if (!sha.equals(src.sha256, ignoreCase = true)) {
            part.delete()
            throw IOException("The download is damaged (checksum mismatch). Start the machine again to retry.")
        }
        if (!part.renameTo(out)) throw IOException("Could not save the system file")
    }

    /**
     * Downloads [src] as [SEGMENTS] byte ranges at once: file hosts (SourceForge) cap each connection,
     * so one stream can be 20 times slower than several. Each range's progress is kept in
     * <part>.seg, so a stopped download resumes where every range left off. Returns false, with
     * nothing written, when the server does not answer range requests.
     */
    private suspend fun parallelDownload(src: Catalog.Source.File, part: File, label: String, progress: (Float, String) -> Unit): Boolean {
        val total = src.bytes
        val segFile = File(part.path + ".seg")
        val saved = runCatching {
            segFile.readLines().filter { it.isNotBlank() }.map { l -> l.trim().split(' ').map { it.toLong() } }
        }.getOrNull()?.takeIf { s -> s.isNotEmpty() && s.all { it.size == 3 } && part.length() == total }
        val segs: List<LongArray> = saved?.map { longArrayOf(it[0], it[1], it[2]) } ?: run {
            // Probe once: a server without ranges answers 200 with the whole file.
            val probe = runCatching { open(src.url, 0, 0) }.getOrNull() ?: run {
                if (segFile.exists()) part.delete()
                return false
            }
            val ok = probe.responseCode == HttpURLConnection.HTTP_PARTIAL
            probe.disconnect()
            if (!ok) {
                // A pre-sized file from an earlier parallel try cannot be resumed as one stream.
                if (segFile.exists()) part.delete()
                return false
            }
            java.io.RandomAccessFile(part, "rw").use { it.setLength(total) }
            val size = (total + SEGMENTS - 1) / SEGMENTS
            (0 until SEGMENTS).map { i -> longArrayOf(i * size, minOf(total, (i + 1) * size) - 1, 0L) }
        }
        val lock = Any()
        fun save() = synchronized(lock) { segFile.writeText(segs.joinToString("\n") { "${it[0]} ${it[1]} ${it[2]}" }) }
        save()
        val done = java.util.concurrent.atomic.AtomicLong(segs.sumOf { it[2] })
        var lastShown = 0L
        kotlinx.coroutines.coroutineScope {
            segs.map { seg ->
                launch(Dispatchers.IO) {
                    var attempt = 0
                    while (seg[0] + seg[2] <= seg[1]) {
                        try {
                            val conn = open(src.url, seg[0] + seg[2], seg[1])
                            if (conn.responseCode != HttpURLConnection.HTTP_PARTIAL) throw IOException("Download failed (no range support)")
                            java.io.RandomAccessFile(part, "rw").use { raf ->
                                raf.seek(seg[0] + seg[2])
                                conn.inputStream.use { input ->
                                    val buf = ByteArray(1 shl 16)
                                    var sinceSave = 0L
                                    while (seg[0] + seg[2] <= seg[1]) {
                                        val n = input.read(buf, 0, minOf(buf.size.toLong(), seg[1] - seg[0] - seg[2] + 1).toInt())
                                        if (n < 0) break
                                        raf.write(buf, 0, n)
                                        synchronized(lock) { seg[2] += n }
                                        sinceSave += n
                                        val d = done.addAndGet(n.toLong())
                                        if (sinceSave > 8_000_000) {
                                            sinceSave = 0
                                            save()
                                            coroutineContext.ensureActive()
                                        }
                                        synchronized(lock) {
                                            if (d - lastShown > 4_000_000) {
                                                lastShown = d
                                                progress((d.toFloat() / total).coerceAtMost(0.99f), "$label · ${mb(d)} / ${mb(total)}")
                                            }
                                        }
                                    }
                                }
                            }
                            save()
                        } catch (e: IOException) {
                            save()
                            if (++attempt >= 5) throw e
                            kotlinx.coroutines.delay(2_000L * attempt)
                        }
                    }
                }
            }
        }
        segFile.delete()
        return true
    }

    private suspend fun copyImport(uri: String, out: File, progress: (Float, String) -> Unit) {
        val part = File(out.path + ".part")
        val cr = context.contentResolver
        val size = runCatching { cr.openFileDescriptor(Uri.parse(uri), "r")?.use { it.statSize } }.getOrNull() ?: -1L
        (cr.openInputStream(Uri.parse(uri)) ?: throw IOException("The chosen file can no longer be read")).use { input ->
            part.outputStream().use { os -> copy(input, os, 0, size, "Copying ROM file", progress) }
        }
        if (!part.renameTo(out)) throw IOException("Could not save the ROM file")
    }

    private suspend fun copy(input: java.io.InputStream, os: java.io.OutputStream, start: Long, total: Long, label: String, progress: (Float, String) -> Unit) {
        val buf = ByteArray(1 shl 16)
        var done = start
        var last = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            os.write(buf, 0, n)
            done += n
            if (done - last > 4_000_000) {
                last = done
                coroutineContext.ensureActive()
                val f = if (total > 0) (done.toFloat() / total).coerceAtMost(0.99f) else 0f
                progress(f, if (total > 0) "$label · ${mb(done)} / ${mb(total)}" else "$label · ${mb(done)}")
            }
        }
    }

    /**
     * NestBox's GitHub copy (roms release) first when there is one: GitHub's CDN is much faster
     * than SourceForge's mirrors. The original host if the copy fails.
     */
    private fun open(url: String, from: Long, to: Long = -1): HttpURLConnection {
        val mirror = Catalog.mirrorOf(url) ?: return connect(url, from, to)
        return try {
            connect(mirror, from, to)
        } catch (_: IOException) {
            connect(url, from, to)
        }
    }

    private fun connect(url: String, from: Long, to: Long = -1): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.instanceFollowRedirects = true
        // SourceForge serves an HTML page instead of the file to browser-like clients.
        c.setRequestProperty("User-Agent", "curl/8.5.0")
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        if (to >= 0) c.setRequestProperty("Range", "bytes=$from-$to")
        else if (from > 0) c.setRequestProperty("Range", "bytes=$from-")
        val code = c.responseCode
        if (code !in 200..299) throw IOException("Download failed (HTTP $code)")
        return c
    }

    companion object {
        private const val SEGMENTS = 6
        /** Smaller files are not worth splitting. */
        private const val PARALLEL_MIN = 32_000_000L

        fun mb(b: Long) = if (b >= 1_000_000_000) String.format(java.util.Locale.US, "%.2f GB", b / 1e9) else "${b / 1_000_000} MB"

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { i ->
                val buf = ByteArray(1 shl 20)
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
