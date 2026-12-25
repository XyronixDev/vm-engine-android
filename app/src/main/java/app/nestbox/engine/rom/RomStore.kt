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
            // Slim ROM: core Google overlay zip, SHA-verified like the images,
            // extracted once to roms/<romId>-overlay (mirrors the guest tree).
            src.overlay?.let { ov ->
                val zip = ensureOverlay(ov) { p, t -> progress(p, t) }
                val outDir = File(dir, rom.id + "-overlay")
                if (!File(outDir, ".done").isFile) {
                    val tmp = File(dir, rom.id + "-overlay.tmp").apply { deleteRecursively(); mkdirs() }
                    java.util.zip.ZipFile(zip).use { z ->
                        val entries = z.entries().asSequence().toList().filter { !it.isDirectory }
                        if (entries.isEmpty()) throw IOException("Google core overlay is empty")
                        var done = 0L; val total = entries.sumOf { it.size }.coerceAtLeast(1)
                        for (e in entries) {
                            val out = File(tmp, e.name)
                            if (!out.canonicalPath.startsWith(tmp.canonicalPath)) throw IOException("Bad overlay entry ${e.name}")
                            out.parentFile?.mkdirs()
                            z.getInputStream(e).use { i -> out.outputStream().use { i.copyTo(it) } }
                            done += e.size
                            progress(done.toFloat() / total, "Unpacking Google core · ${mb(done)} / ${mb(total)}")
                        }
                    }
                    outDir.deleteRecursively()
                    if (!tmp.renameTo(outDir)) throw IOException("Could not save Google core overlay")
                    File(outDir, ".done").writeText("1")
                }
            }
            system to vendor
        }

    /**
     * Core Google overlay: built in CI from the official GAPPS image and
     * published with a .sha256 beside it in the same GitHub release. The zip
     * is verified against that SHA before use; a mismatch deletes it.
     */
    private suspend fun ensureOverlay(ov: Catalog.Source.File, progress: (Float, String) -> Unit): File {
        val out = File(dir, zipName(ov.url))
        val shaFile = File(dir, zipName(ov.url) + ".sha256")
        if (out.isFile && shaFile.isFile) {
            val want = shaFile.readText().trim().split(Regex("\\s+")).firstOrNull().orEmpty()
            if (want.isNotEmpty() && sha256(out).equals(want, true)) return out
            out.delete(); shaFile.delete()
        }
        val shaText = connect(ov.url + ".sha256", 0).inputStream.bufferedReader().use { it.readText() }
        val want = shaText.trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (want.length != 64) throw IOException("Google core checksum file is damaged")
        download(ov.copy(sha256 = want, bytes = 0), out, "Downloading Google core", progress)
        shaFile.writeText(shaText)
        return out
    }

    /**
     * v1.4.3: is the slim core overlay actually published? The Slim card
     * only shows when this is true; otherwise the app offers the full
     * GAPPS system, so a missing/failed slim-core CI job can never leave
     * the user with a download that 404s. HEAD on the .sha256 beside the
     * overlay (small, same release); any error means "not published".
     */
    suspend fun overlayPublished(overlayUrl: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val c = URL(overlayUrl + ".sha256").openConnection() as HttpURLConnection
            c.requestMethod = "HEAD"
            c.instanceFollowRedirects = true
            c.connectTimeout = 10_000
            c.readTimeout = 10_000
            val code = c.responseCode
            c.disconnect()
            code in 200..299
        }.getOrDefault(false)
    }

    data class ImportedRom(val name: String, val bytes: Long, val sha256: String, val combined: Boolean)

    fun importedDir() = File(dir, "imported")

    fun importedRom(): ImportedRom? = runCatching {
        val meta = File(importedDir(), "meta.txt").readLines()
        ImportedRom(meta[0], meta[1].toLong(), meta[2], meta[3] == "1")
    }.getOrNull()?.takeIf {
        val d = importedDir()
        if (it.combined) File(d, "combined.zip").isFile
        else File(d, "system.zip").isFile && File(d, "vendor.zip").isFile
    }

    /**
     * Import a ROM from phone storage: either ONE combined zip holding
     * system.img + vendor.img, or TWO Waydroid zips (system + vendor, each
     * holding one .img). Every file is copied with progress, opened as a zip
     * and checked for a real .img inside before anything is kept; a bad or
     * corrupt zip leaves nothing half-installed. SHA-256 is computed and
     * stored with the real name/size for the card.
     */
    suspend fun importRom(uris: List<Uri>, progress: (Float, String) -> Unit): ImportedRom =
        withContext(Dispatchers.IO) {
            if (uris.isEmpty() || uris.size > 2) throw IOException("Choose one combined ROM zip, or the system and vendor zips together")
            val tmp = File(dir, "imported.tmp").apply { deleteRecursively(); mkdirs() }
            try {
                val copied = uris.mapIndexed { i, uri ->
                    val name = displayName(uri) ?: "rom-${i + 1}.zip"
                    val out = File(tmp, "part$i.zip")
                    val size = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: -1L
                    (context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot read $name")).use { input ->
                        out.outputStream().use { os -> copy(input, os, 0, size, "Importing $name", progress) }
                    }
                    if (out.length() < 1_000_000) throw IOException("$name is too small to be a ROM zip")
                    Triple(name, out, sha256(out))
                }
                fun imgEntries(f: File): List<String> = runCatching {
                    java.util.zip.ZipFile(f).use { z -> z.entries().asSequence().toList().filter { !it.isDirectory && it.name.endsWith(".img") }.map { it.name } }
                }.getOrElse { throw IOException("${f.name} is not a readable zip (corrupt?)") }
                val dest = importedDir()
                val result: ImportedRom
                if (copied.size == 1) {
                    val (name, f, sha) = copied[0]
                    val imgs = imgEntries(f)
                    val hasSystem = imgs.any { it.substringAfterLast('/') == "system.img" }
                    val hasVendor = imgs.any { it.substringAfterLast('/') == "vendor.img" }
                    val entries = runCatching {
                        java.util.zip.ZipFile(f).use { z -> z.entries().asSequence().toList().filter { !it.isDirectory }.map { it.name } }
                    }.getOrDefault(emptyList())
                    val nestedSystem = entries.firstOrNull { it.substringAfterLast('/') == "system.zip" }
                    val nestedVendor = entries.firstOrNull { it.substringAfterLast('/') == "vendor.zip" }
                    val nestedCombined = entries.firstOrNull { it.substringAfterLast('/') == "combined.zip" }
                    when {
                        nestedCombined != null -> {
                            java.util.zip.ZipFile(f).use { z ->
                                val e = z.getEntry(nestedCombined) ?: throw IOException("Exported ROM is missing combined.zip")
                                val out = File(tmp, "combined.zip")
                                z.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                                val imgs = imgEntries(out)
                                if (imgs.none { it.substringAfterLast('/') == "system.img" } ||
                                    imgs.none { it.substringAfterLast('/') == "vendor.img" })
                                    throw IOException("Exported combined ROM has no system.img + vendor.img")
                            }
                            result = ImportedRom(name, f.length(), sha, combined = true)
                        }
                        nestedSystem != null && nestedVendor != null -> {
                            // VM Engine exported ROM zip: system.zip + vendor.zip
                            // (+ overlay.zip for Slim). Extract, verify each inner
                            // zip really holds an .img, then it installs directly.
                            java.util.zip.ZipFile(f).use { z ->
                                fun extract(entryName: String, outName: String): File {
                                    val e = z.getEntry(entryName) ?: throw IOException("Exported ROM is missing $entryName")
                                    val out = File(tmp, outName)
                                    z.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                                    return out
                                }
                                val sys = extract(nestedSystem, "system.zip")
                                val ven = extract(nestedVendor, "vendor.zip")
                                if (imgEntries(sys).isEmpty() || imgEntries(ven).isEmpty())
                                    throw IOException("Exported ROM inner zips have no .img inside")
                                entries.firstOrNull { it.substringAfterLast('/') == "overlay.zip" }?.let { ovName ->
                                    val ovZip = extract(ovName, "overlay.zip")
                                    val outDir = File(dir, "a13import-overlay")
                                    val ovTmp = File(dir, "a13import-overlay.tmp").apply { deleteRecursively(); mkdirs() }
                                    java.util.zip.ZipFile(ovZip).use { oz ->
                                        for (e in oz.entries().asSequence().toList().filter { !it.isDirectory }) {
                                            val out = File(ovTmp, e.name)
                                            if (!out.canonicalPath.startsWith(ovTmp.canonicalPath))
                                                throw IOException("Bad overlay entry ${e.name}")
                                            out.parentFile?.mkdirs()
                                            oz.getInputStream(e).use { i -> out.outputStream().use { o -> i.copyTo(o) } }
                                        }
                                    }
                                    outDir.deleteRecursively()
                                    if (!ovTmp.renameTo(outDir)) throw IOException("Could not save Google core overlay")
                                    File(outDir, ".done").writeText("1")
                                    ovZip.delete()
                                }
                            }
                            result = ImportedRom(name, f.length(), sha, combined = false)
                        }
                        hasSystem && hasVendor -> {
                            val bytes = f.length()
                            f.renameTo(File(tmp, "combined.zip"))
                            result = ImportedRom(name, bytes, sha, combined = true)
                        }
                        imgs.size == 1 -> throw IOException(
                            "This zip has only one image. Import the system and vendor zips together, or one combined zip with system.img + vendor.img")
                        else -> throw IOException("No system.img / vendor.img inside $name — not a VM ROM zip")
                    }
                } else {
                    var system: Triple<String, File, String>? = null
                    var vendor: Triple<String, File, String>? = null
                    for (c in copied) {
                        val imgs = imgEntries(c.second)
                        if (imgs.isEmpty()) throw IOException("No .img inside ${c.first} — not a VM ROM zip")
                        val lower = (c.first + " " + imgs.joinToString(" ")).lowercase()
                        when {
                            "vendor" in lower -> vendor = c
                            "system" in lower -> system = c
                            system == null -> system = c
                            else -> vendor = c
                        }
                    }
                    val sys = system ?: throw IOException("System zip not found in the chosen files")
                    val ven = vendor ?: throw IOException("Vendor zip not found in the chosen files")
                    val bytes = sys.second.length() + ven.second.length()
                    sys.second.renameTo(File(tmp, "system.zip"))
                    ven.second.renameTo(File(tmp, "vendor.zip"))
                    result = ImportedRom(
                        sys.first + " + " + ven.first,
                        bytes,
                        sys.third, combined = false,
                    )
                }
                File(tmp, "meta.txt").writeText("${result.name}\n${result.bytes}\n${result.sha256}\n${if (result.combined) 1 else 0}\n")
                dest.deleteRecursively()
                if (!tmp.renameTo(dest)) throw IOException("Could not save the imported ROM")
                progress(1f, "Imported ${result.name} · ${mb(result.bytes)}")
                result
            } catch (e: Exception) {
                tmp.deleteRecursively()
                throw e
            }
        }

    data class ExportResult(val bytes: Long, val sha256: String, val entries: List<String>)

    /**
     * Export the downloaded/imported ROM as ONE zip the Import button can
     * install directly: system.zip + vendor.zip (+ overlay.zip when Slim),
     * stored uncompressed (fast, size = the download size), with a manifest.
     * [out] is the SAF stream for the location the user chose. Progress and
     * the final size/SHA-256 are reported; nothing is faked.
     */
    suspend fun exportRom(rom: Catalog.Rom, out: java.io.OutputStream, progress: (Float, String) -> Unit): ExportResult =
        withContext(Dispatchers.IO) {
            val parts = mutableListOf<Pair<String, File>>()
            val imp = importedRom()
            if (imp != null) {
                val d = importedDir()
                if (imp.combined) parts += "combined.zip" to File(d, "combined.zip")
                else {
                    parts += "system.zip" to File(d, "system.zip")
                    parts += "vendor.zip" to File(d, "vendor.zip")
                }
            } else {
                val src = rom.source as? Catalog.Source.Waydroid
                    ?: throw IOException("Download the system first, then export it")
                val system = File(dir, zipName(src.system.url))
                val vendor = File(dir, zipName(src.vendor.url))
                if (system.length() != src.system.bytes || vendor.length() != src.vendor.bytes)
                    throw IOException("System is not fully downloaded yet — download it first, then export")
                parts += "system.zip" to system
                parts += "vendor.zip" to vendor
                src.overlay?.let { ov ->
                    val ovZip = File(dir, zipName(ov.url))
                    if (ovZip.isFile) parts += "overlay.zip" to ovZip
                }
            }
            for ((_, f) in parts) if (!f.isFile) throw IOException("ROM file missing: ${f.name}")
            val total = parts.sumOf { it.second.length() }.coerceAtLeast(1)
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            val counting = object : java.io.FilterOutputStream(out) {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    digest.update(b, off, len); written += len; super.write(b, off, len)
                }
                override fun write(b: Int) { digest.update(b.toByte()); written++; super.write(b) }
            }
            java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(counting, 1 shl 18)).use { zip ->
                val manifest = parts.joinToString(",", "{\"app\":\"VM Engine\",\"rom\":\"${rom.id}\",\"files\":[", "]}") {
                    "{\"name\":\"${it.first}\",\"bytes\":${it.second.length()}}"
                }
                zip.putNextEntry(java.util.zip.ZipEntry("vmengine-rom.json"))
                zip.write(manifest.toByteArray()); zip.closeEntry()
                val buf = ByteArray(1 shl 18)
                for ((name, f) in parts) {
                    // STORED: already-compressed zips, no slow recompression.
                    val crc = java.util.zip.CRC32()
                    f.inputStream().buffered(1 shl 18).use { i ->
                        while (true) { val n = i.read(buf); if (n < 0) break; crc.update(buf, 0, n) }
                    }
                    val e = java.util.zip.ZipEntry(name).apply {
                        method = java.util.zip.ZipEntry.STORED
                        size = f.length(); compressedSize = f.length(); this.crc = crc.value
                    }
                    zip.putNextEntry(e)
                    var done = 0L
                    f.inputStream().buffered(1 shl 18).use { i ->
                        while (true) {
                            val n = i.read(buf); if (n < 0) break
                            zip.write(buf, 0, n); done += n
                            if (done % (20_000_000L) < buf.size)
                                progress((written.toFloat() / total).coerceIn(0f, 1f),
                                    "Exporting ROM zip · ${mb(written)} / ${mb(total)}")
                        }
                    }
                    zip.closeEntry()
                }
            }
            progress(1f, "Exported ROM zip · ${mb(written)}")
            ExportResult(written, digest.digest().joinToString("") { "%02x".format(it) }, parts.map { it.first })
        }

    private fun displayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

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
        if (src.bytes <= 0 || src.bytes < PARALLEL_MIN || !parallelDownload(src, part, label, progress)) {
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
