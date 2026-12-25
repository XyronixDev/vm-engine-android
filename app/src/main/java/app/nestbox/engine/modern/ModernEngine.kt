package app.nestbox.engine.modern

import android.content.Context
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import app.nestbox.bridge.Spoof
import app.nestbox.engine.BootLogs
import app.nestbox.engine.ProcUtil
import app.nestbox.engine.VmEngine
import app.nestbox.engine.VmState
import app.nestbox.engine.rom.RomStore
import app.nestbox.host.HostInfo
import app.nestbox.settings.AppSettings
import app.nestbox.vm.Catalog
import app.nestbox.vm.Health
import app.nestbox.vm.SpoofProfile
import app.nestbox.vm.VmConfig
import com.hexadecinull.vineos.`native`.VineRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

/**
 * Modern mode: Wayondroid's rootless engine (tawcroot + binderd + gfxstream) booting a Waydroid
 * LineageOS 20 image. Runs inside the machine's VmService process; the helper is its child.
 */
class ModernEngine(
    private val context: Context,
    private val settings: AppSettings,
) : VmEngine {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val host = HostInfo(context)
    private val roms = RomStore(context)
    private val base = File(context.filesDir, "vms")
    private val state = MutableStateFlow<VmState>(VmState.Stopped)
    private val log = ArrayList<String>()
    private var vm: VmConfig? = null
    private var helper: HelperLink? = null
    private var display = 0L
    private var surface: Surface? = null
    private var viewW = 0
    private var viewH = 0
    private var watchdog: Job? = null
    private var usedGpu = false
    private var lastFps = 60
    private var gpuRetried = false
    private var attempt = 0
    private val gpuPrefs by lazy { context.getSharedPreferences("engine", Context.MODE_PRIVATE) }
    /** When the running machine was started (measurement builds report its run time). */
    private var startedAt = 0L

    private fun guestDir(id: String) = File(base, "$id/guest")

    private fun line(text: String, pct: Float) {
        synchronized(log) {
            // Progress spam (Unpacking/Downloading ... MB) updates one line, not a hundred.
            val progress = text.startsWith("Unpacking ") || text.startsWith("Downloading ")
            if (progress && log.lastOrNull()?.let { it.startsWith("Unpacking ") || it.startsWith("Downloading ") } == true) {
                log[log.lastIndex] = text
            } else log += text
            while (log.size > 200) log.removeAt(0)
        }
        state.value = VmState.Booting(pct, text, synchronized(log) { log.toList() })
    }

    /** Firing proof: every boot stage with its elapsed time, in the boot log. */
    private fun stage(name: String, pct: Float) {
        val secs = if (startedAt > 0) (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000 else 0
        line("[vmengine] stage: $name at ${secs}s", pct)
    }

    override suspend fun prepare(vm: VmConfig, onProgress: (Float, String) -> Unit) = withContext(Dispatchers.IO) {
        val dir = guestDir(vm.id)
        if (File(dir, "system.img").isFile) return@withContext
        val rom = Catalog.rom(vm.romId)
        if (vm.romId == "a13import") {
            // ROM imported from phone storage: already verified at import time
            // (zip readable, system/vendor images inside, SHA-256 stored).
            val imp = roms.importedRom() ?: throw IOException("Imported ROM not found — import it again from Select System")
            val d = roms.importedDir()
            if (imp.combined) {
                unpackCombined(File(d, "combined.zip"), dir) { p, t -> onProgress(0.3f + p * 0.7f, t) }
            } else {
                unpackWaydroid(rom, File(d, "system.zip"), File(d, "vendor.zip"), dir) { p, t -> onProgress(0.3f + p * 0.7f, t) }
            }
            return@withContext
        }
        if (rom.source is Catalog.Source.Waydroid) {
            val (system, vendor) = roms.ensureWaydroid(rom) { p, t -> onProgress(p * 0.7f, t) }
            unpackWaydroid(rom, system, vendor, dir) { p, t -> onProgress(0.7f + p * 0.3f, t) }
            return@withContext
        }
        val vrom = roms.ensure(rom, vm.id, vm.importUri) { p, t -> onProgress(p * 0.7f, t) }
        unpackVrom(vrom, dir) { p, t -> onProgress(0.7f + p * 0.3f, t) }
        roms.delete(rom, vm.id) // imported copies are not kept twice
    }

    /** Waydroid's release zips: the .img inside each becomes system.img / vendor.img. */
    private fun unpackWaydroid(rom: Catalog.Rom, system: File, vendor: File, dir: File, progress: (Float, String) -> Unit) {
        dir.mkdirs()
        ZipFile(system).use { sz ->
            ZipFile(vendor).use { vz ->
                val wanted = listOf("system.img" to sz, "vendor.img" to vz).map { (name, zip) ->
                    val e = zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.endsWith(".img") }
                        ?: throw IOException("${if (zip === sz) system.name else vendor.name} has no image inside")
                    Triple(name, zip, e)
                }
                val need = wanted.sumOf { it.third.size }
                checkSpace(dir, need)
                var done = 0L
                for ((name, zip, entry) in wanted) {
                    extractEntry(zip, entry, File(dir, name), null) { n ->
                        done += n
                        progress(done.toFloat() / need, "Unpacking $name · ${RomStore.mb(done)} / ${RomStore.mb(need)}")
                    }
                }
            }
        }
        File(dir, "manifest.json").writeText(
            """{"kind":"waydroid","name":"${rom.name}","androidVersion":"${GuestProps.release(rom.sdk)}","apiLevel":${rom.sdk}}""" + "\n"
        )
    }

    /** One combined imported zip holding system.img + vendor.img. */
    private fun unpackCombined(zipFile: File, dir: File, progress: (Float, String) -> Unit) {
        dir.mkdirs()
        java.util.zip.ZipFile(zipFile).use { zip ->
            val wanted = listOf("vendor.img", "system.img").map { name ->
                val e = zip.entries().asSequence().firstOrNull { !it.isDirectory && it.name.substringAfterLast('/') == name }
                    ?: throw IOException("Imported ROM has no $name")
                name to e
            }
            val need = wanted.sumOf { it.second.size }
            checkSpace(dir, need)
            var done = 0L
            for ((name, entry) in wanted) {
                extractEntry(zip, entry, File(dir, name), null) { n ->
                    done += n
                    progress(done.toFloat() / need, "Unpacking $name · ${RomStore.mb(done)} / ${RomStore.mb(need)}")
                }
            }
        }
        File(dir, "manifest.json").writeText("{\"kind\":\"imported\",\"name\":\"Imported ROM\"}\n")
    }

    private fun checkSpace(dir: File, need: Long) {
        val free = dir.usableSpace
        if (free < need + 1_000_000_000L) {
            throw IOException("Not enough free storage: needs ${RomStore.mb(need + 1_000_000_000L)}, ${RomStore.mb(free)} free")
        }
    }

    /** Copies one zip entry to [out] (through a .part file), checking its SHA-256 when [expected] is given. */
    private fun extractEntry(zip: ZipFile, entry: java.util.zip.ZipEntry, out: File, expected: String?, onBytes: (Long) -> Unit) {
        val part = File(out.path + ".part")
        val md = MessageDigest.getInstance("SHA-256")
        var pending = 0L
        zip.getInputStream(entry).use { input ->
            part.outputStream().buffered(1 shl 18).use { os ->
                val buf = ByteArray(1 shl 18)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                    os.write(buf, 0, n)
                    pending += n
                    if (pending > 20_000_000) {
                        onBytes(pending)
                        pending = 0
                    }
                }
            }
        }
        if (pending > 0) onBytes(pending)
        val sha = md.digest().joinToString("") { "%02x".format(it) }
        if (expected != null && !sha.equals(expected, true)) {
            part.delete()
            throw IOException("${out.name} is damaged (checksum mismatch). Delete the machine and download again.")
        }
        if (!part.renameTo(out)) throw IOException("Could not save ${out.name}")
    }

    /** .vrom = zip with manifest.json (sha256 per image), system.img and optional vendor.img. */
    private fun unpackVrom(vrom: File, dir: File, progress: (Float, String) -> Unit) {
        dir.mkdirs()
        ZipFile(vrom).use { zip ->
            val manifestText = zip.getEntry("manifest.json")?.let { e -> zip.getInputStream(e).bufferedReader().use { it.readText() } }
                ?: throw IOException("This ROM file has no manifest.json")
            val sums = runCatching {
                Json.parseToJsonElement(manifestText).jsonObject["sha256"]?.jsonObject
                    ?.mapValues { it.value.jsonPrimitive.content }
            }.getOrNull().orEmpty()
            val wanted = listOf("vendor.img", "system.img").mapNotNull { n -> zip.getEntry(n)?.let { n to it } }
            if (wanted.none { it.first == "system.img" }) throw IOException("This ROM file has no system.img")
            val need = wanted.sumOf { it.second.size }
            checkSpace(dir, need)
            File(dir, "manifest.json").writeText(manifestText)
            var done = 0L
            for ((name, entry) in wanted) {
                extractEntry(zip, entry, File(dir, name), sums[name]) { n ->
                    done += n
                    progress(done.toFloat() / need, "Unpacking $name · ${RomStore.mb(done)} / ${RomStore.mb(need)}")
                }
            }
        }
    }

    override suspend fun start(vm: VmConfig, surface: Surface?) = startAttempt(vm, surface, retry = false)

    private suspend fun startAttempt(vm: VmConfig, surface: Surface?, retry: Boolean) {
        // A second Start while booting must not clear the log or spawn a rival helper.
        if (!retry && (state.value is VmState.Booting || state.value is VmState.Running) && this.vm?.id == vm.id) return
        val myAttempt = ++attempt
        if (!retry) gpuRetried = false
        this.vm = vm
        if (surface != null) this.surface = surface
        if (!retry) synchronized(log) { log.clear() }
        line("[vmengine] Modern engine · Wayondroid · ${vm.name}" + if (retry) " (software rendering retry)" else "", 0f)
        if (!retry) {
            val marker = File(guestDir(vm.id), "restart-requested")
            if (marker.isFile) {
                marker.delete()
                line("[vmengine] restart requested: guest rebooting", 0f)
            }
        }
        try {
            stage("Preparing system files", 0.05f)
            prepare(vm) { p, t -> line(t, 0.05f + p * 0.35f) }
            stage("System files ready, booting guest", 0.42f)
            line("[vmengine] starting rootless engine", 0.42f)
            val link = HelperLink(scope, listOf(nativeLib("libvine_helper.so"), "--rootless", "--base", base.path))
            helper = link
            // Events from a previous attempt's helper must never kill this attempt:
            // v1.1.0's GPU retry died exactly that way (stale helper_exit, exit 0).
            scope.launch { link.events.collect { e -> if (helper === link && attempt == myAttempt) onEvent(e) } }
            link.connect()
            val p = Catalog.preset(vm.preset).let { pr ->
                // A preset never asks for more than the phone has.
                val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java)
                val maxHz = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)?.supportedModes
                    ?.maxOfOrNull { it.refreshRate.toInt() } ?: 60
                // Refresh rate: user picker (30/60/90/120), 0 = host maximum.
                // Guest refresh and host presentation use the SAME rate
                // (frame pacing match, no tearing from a rate mismatch).
                // Honest limit: on software rendering a higher rate is more
                // CPU work per second; real smoothness needs the GPU path.
                val wantFps = if (vm.fps > 0) vm.fps else maxHz
                pr.copy(
                    cores = pr.cores.coerceAtMost(Runtime.getRuntime().availableProcessors()),
                    ramGb = pr.ramGb.coerceAtMost((host.ramGb / 2).coerceAtLeast(2)),
                    fps = wantFps.coerceIn(30, maxHz.coerceAtLeast(60)),
                ).also { lastFps = it.fps }
            }
            val (w, h) = vm.res.split('×', 'x').map { it.trim().toInt() }.let { it[0] to it[1] }
            val dm = context.resources.displayMetrics
            val dpi = (dm.densityDpi * w / dm.widthPixels.coerceAtLeast(1)).coerceIn(160, 640)
            line("[vmengine] boot ${w}x$h @ ${p.fps} Hz (guest refresh = host presentation)", 0.45f)
            // The rootfs only exists after the first boot extracts it, so this applies from the second boot.
            // NestBox's engine build applies these on every start, from the first boot.
            val rom = Catalog.rom(vm.romId)
            if (app.nestbox.BuildConfig.TAWC_STATS) {
                // Every run is measured on its own: tawcroot adds into this file from every guest process.
                File(guestDir(vm.id), "rootless/tawcroot-stats").delete()
                line("[vmengine] measurement build: trap statistics on, saved at Power off", 0.45f)
            }
            if (!retry) startedAt = android.os.SystemClock.elapsedRealtime()
            // Previous boot's measured time + tweak proof, shown in this boot log.
            if (!retry) runCatching {
                File(guestDir(vm.id), "smooth-status.txt").readText().trim()
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { line(it.take(200), 0.46f) }
            GuestProps.writeOverlay(guestDir(vm.id), rom, settings.lowMemory, vm, context.applicationInfo.nativeLibraryDir, context.assets, File(context.filesDir, "roms/${rom.id}-overlay"))
            // Firing proof for the 64-bit-only fix: helper rewrites this during prepare.
            File(guestDir(vm.id), "nb64-status.txt").delete()
            if (vm.root) line("[vmengine] root on (su)", 0.46f)
            if (vm.shared) line("[vmengine] shared folder: /sdcard/VMEngine ↔ /sdcard/Host", 0.46f)
            if (settings.lowMemory) line("[vmengine] low memory mode on", 0.46f)
            // v1.2.1 GPU probe build: a remembered GPU failure must not hide the
            // fix. Each app version forgets it once and tries the GPU again;
            // if it fails again, gpuFallback remembers it for this version.
            if (!retry && gpuPrefs.getInt(GPU_FAILED_CLEARED_FOR, -1) != versionCode()) {
                val wasFailed = gpuPrefs.getBoolean(GPU_FAILED, false)
                gpuPrefs.edit().remove(GPU_FAILED)
                    .putInt(GPU_FAILED_CLEARED_FOR, versionCode()).apply()
                if (wasFailed) line("[vmengine] GPU failure forgotten for this version: trying GPU again", 0.46f)
            }
            val gpuFailed = gpuPrefs.getBoolean(GPU_FAILED, false)
            val gpu = settings.gpuAcceleration && rom.sdk >= 33 && !gpuFailed
            if (settings.gpuAcceleration && rom.sdk < 33) line("[vmengine] Android ${GuestProps.release(rom.sdk)} has no ANGLE: software rendering", 0.46f)
            else if (settings.gpuAcceleration && gpuFailed) line("[vmengine] this phone's GPU driver failed before: software rendering", 0.46f)
            if (gpu) line("[vmengine] GPU acceleration on (ANGLE/gfxstream)", 0.46f)
            // App-process Vulkan probe: the helper runs the same probe in
            // kumquat's exec context (vkprobe.log, shown by watchBoot). The
            // pair decides whether the GPU failure is a namespace problem.
            if (!retry && settings.gpuAcceleration) line(VkProbe.summaryLine().take(220), 0.46f)
            // Previous boot's GPU firing proof, if the GPU path ever ran.
            if (!retry) runCatching {
                File(guestDir(vm.id), "gpu-status.txt").readText().trim()
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { line(it.take(220), 0.46f) }
            usedGpu = gpu
            line("[vmengine] display size applied: " + w + "x" + h + " dpi=" + dpi, 0.46f)
            val reply = link.request(
                "start", vm.id, guestDir(vm.id).path,
                "ram_mb=${p.ramGb * 1024}",
                "cpu_cores=${p.cores}",
                "data_size_mb=16384",
                "width=$w", "height=$h", "dpi=$dpi",
                "refresh=${p.fps}",
                "network=${if (settings.guestInternet) "nat" else "none"}",
                "graphics=${if (gpu) "gfxstream" else "cpu"}",
                "qemu32=0",
                timeoutMs = 180_000,
            )
            if (!reply.ok) return fail(reply.payload.ifBlank { "The machine could not be started" })
            openDisplay()
            watchdog = scope.launch { watchBoot(vm) }
        } catch (e: Exception) {
            fail(e.message ?: e.javaClass.simpleName)
        }
    }

    private fun onEvent(e: HelperEvent) {
        when (e.name) {
            "state" -> {
                if (e.fields.getOrNull(0) != vm?.id) return
                when (e.fields.getOrNull(1)) {
                    "running" -> {
                        watchdog?.cancel()
                        // v1.5.1 readiness gate: the guest process is up, but the
                        // machine is NOT ready to enter. Debloat/tuning used to run
                        // after Running, at the same time as auto-install, and the
                        // two fought for guest CPU: 30-40s freeze, then lag, apps
                        // appearing one by one. Now setup finishes first, in order,
                        // while the UI still shows Preparing; Running (and Enter)
                        // come only after boot_completed + tuning are done.
                        scope.launch { finalizeBoot() }
                    }
                    "error" -> scope.launch {
                        val msg = e.fields.getOrNull(2).orEmpty().ifBlank { "The machine stopped unexpectedly" }
                        if (usedGpu && !gpuRetried && state.value is VmState.Booting) gpuFallback(msg)
                        else fail(msg)
                    }
                    "stopped" -> if (state.value !is VmState.Failed) state.value = VmState.Stopped
                }
            }
            "helper_exit" -> if (state.value is VmState.Booting || state.value is VmState.Running) {
                val msg = e.fields.firstOrNull().orEmpty()
                scope.launch {
                    // Exit 0 before boot completes is still a failed GPU attempt, not success.
                    if (usedGpu && !gpuRetried && state.value is VmState.Booting) gpuFallback(msg)
                    else fail(msg)
                }
            }
        }
    }

    /** Boot setup that must finish before the machine counts as ready. */
    private suspend fun finalizeBoot() {
        val id = vm?.id ?: return
        stage("Guest started, waiting for Android to finish booting", 0.78f)
        // sys.boot_completed=1 is Android's own "boot finished" signal; until
        // then PackageManager is still scanning and installs crawl.
        var waited = 0
        while (waited < 30) {
            val done = runCatching { sh("getprop sys.boot_completed", 10_000) }
                .getOrDefault("").lineSequence().drop(1).any { it.trim() == "1" }
            if (done) break
            delay(2_000); waited++
        }
        stage("Android boot complete, applying smooth settings and debloat", 0.86f)
        runCatching { tuneRunningGuest() }
        val bootSecs = (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000
        synchronized(log) { log += "[vmengine] guest ready in ${bootSecs}s" }
        runCatching { File(guestDir(id), "boot-seconds.txt").writeText(bootSecs.toString()) }
        stage("Ready", 1f)
        state.value = VmState.Running
        openDisplay()
        if (usedGpu) scope.launch { gpuProof() }
    }

    /** Settings Android reads at runtime: keep fewer apps cached so the guest stays small. */
    private suspend fun tuneRunningGuest() {
        val h = helper ?: return
        val id = vm?.id ?: return
        val rom = vm?.let { Catalog.rom(it.romId) }
        val cmds = (if (settings.lowMemory) GuestProps.RUNTIME_COMMANDS else GuestProps.RUNTIME_COMMANDS_FULL) + rom?.afterBoot.orEmpty()
        // Google services off: Play Services, its framework and the Play Store are disabled, not removed.
        val verb = if (vm?.gms != false) "enable" else "disable-user --user 0"
        // device_config and pm keep their settings across boots, and each pm starts a Java
        // process: run them only when something changed, not into every boot's first seconds.
        val applied = File(guestDir(id), "nestbox.applied")
        val key = (cmds.map { it.joinToString(" ") } + "gms=$verb").joinToString("\n")
        if (runCatching { applied.readText() }.getOrNull() != key) {
            var ok = true
            for (cmd in cmds) {
                ok = runCatching { h.request("exec", id, "8000", *cmd.toTypedArray(), timeoutMs = 10_000).ok }.getOrDefault(false) && ok
            }
            // A ROM without Google has none of these packages: pm fails, nothing to change.
            ok = runCatching { sh(GMS_PACKAGES.joinToString("; ") { "pm $verb $it >/dev/null 2>&1" }, 30_000) }.isSuccess && ok
            if (ok) applied.writeText(key)
        }
        val tuned = File(guestDir(id), "nestbox.tuned")
        if (runCatching { tuned.readText() }.getOrNull() != GuestProps.TUNED_VERSION &&
            exitOk(runCatching { sh(GuestProps.FIRST_BOOT_SHELL, 60_000) }.getOrDefault(""))
        ) tuned.writeText(GuestProps.TUNED_VERSION)
        // Firing proof: read the animation scales back from the guest and
        // persist them; the next boot log shows this line, and collectLogs
        // includes it. Only written when the guest actually answers.
        runCatching {
            val scales = sh(
                "settings get global window_animation_scale; " +
                    "settings get global transition_animation_scale; " +
                    "settings get global animator_duration_scale; " +
                    "settings get global disable_window_blurs; getprop ro.product.model; getprop debug.hwui.renderer",
                20_000,
            ).lineSequence().drop(1).map { it.trim() }.filter { it.isNotEmpty() }.toList()
            val bootSecs = runCatching { File(guestDir(id), "boot-seconds.txt").readText().trim() }.getOrNull()
            if (scales.size >= 4) {
                File(guestDir(id), "smooth-status.txt").writeText(
                    "[vmengine] graphics fix verified: window=${scales[0]} transition=${scales[1]} " +
                        "animator=${scales[2]} blurOff=${scales[3]} model=${scales.getOrElse(4) { "?" }} " +
                        "hwui=${scales.getOrElse(5) { "?" }}" +
                        (bootSecs?.let { ", last boot ${it}s" } ?: "")
                )
            }
        }
        vm?.spoof?.let { p ->
            if (p.region != "Off") sh(Spoof.liveCommands(p).joinToString("; "), 20_000)
            startLocation(p)
        }
    }

    /** GPU firing proof, after Ready so it never delays entering. */
    private suspend fun gpuProof() {
        val id = vm?.id ?: return
            // GPU firing proof, only when the GPU path was used: the guest's own
            // renderer string read back over the shell, plus the vinefb header's
            // frame count and gpu_resource flag (nonzero = frames stay on the
            // host GPU instead of CPU pixels). Persisted for the next boot log
            // and collectLogs; "GPU on" alone is never claimed as proof.
            runCatching {
                delay(5_000)
                val renderer = sh(
                    "getprop ro.hardware.vulkan; getprop ro.hardware.egl; " +
                        "dumpsys SurfaceFlinger | grep -i -m 3 'gles\\|renderer\\|angle\\|mali\\|swiftshader\\|llvmpipe'",
                    30_000,
                ).lineSequence().drop(1).map { it.trim() }.filter { it.isNotEmpty() }
                    .joinToString(" | ").take(180)
                val fb = File(guestDir(id), "shared/vinefb")
                var frames = -1
                var gpuResource = -1
                if (fb.isFile && fb.length() >= 44) {
                    val head = ByteArray(44)
                    fb.inputStream().use { it.read(head) }
                    fun u32(at: Int) = (head[at].toInt() and 0xff) or
                        ((head[at + 1].toInt() and 0xff) shl 8) or
                        ((head[at + 2].toInt() and 0xff) shl 16) or
                        ((head[at + 3].toInt() and 0xff) shl 24)
                    frames = u32(36) // VineFbHeader.frame_count
                    gpuResource = u32(40) // VineFbHeader.gpu_resource
                }
                File(guestDir(id), "gpu-status.txt").writeText(
                    "[vmengine] GPU renderer: $renderer; frames=$frames gpu_resource=$gpuResource"
                )
            }
    }

    /** Runs a shell command line in the guest as root. Returns "exit=N" and the output. */
    private suspend fun sh(cmd: String, timeoutMs: Long): String {
        val h = helper ?: throw IOException("The machine is not running")
        val id = vm?.id ?: throw IOException("The machine is not running")
        val r = h.request("exec", id, timeoutMs.toString(), "sh", "-c", cmd, timeoutMs = timeoutMs + 5_000)
        if (!r.ok) throw IOException(r.payload.ifBlank { "The guest did not run the command" })
        return r.payload
    }

    override suspend fun guestShell(vmId: String, cmd: String): Result<String> = runCatching {
        if (state.value !is VmState.Running) throw IOException("Start the machine first")
        sh(cmd, 30_000)
    }

    private fun exitOk(out: String) = out.lineSequence().firstOrNull() == "exit=0"

    override suspend fun installApk(vmId: String, apks: List<File>): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            if (state.value !is VmState.Running) throw IOException("Start the machine first")
            if (apks.isEmpty()) throw IOException("No APK was given")
            // The guest's /data is a folder of this app, so the APKs are staged there directly.
            val stage = File(guestDir(vmId), "rootless/data/local/tmp/nestbox-${System.currentTimeMillis()}")
            if (!stage.mkdirs()) throw IOException("Could not stage the APK in the machine")
            stage.setReadable(true, false)
            stage.setExecutable(true, false)
            try {
                val names = apks.mapIndexed { i, f ->
                    val n = if (i == 0) "base.apk" else "split_$i.apk"
                    f.copyTo(File(stage, n), overwrite = true).setReadable(true, false)
                    n
                }
                val g = "/data/local/tmp/${stage.name}"
                val size = names.associateWith { File(stage, it).length() }
                // A path makes system_server open the file through cmd's callback, with an SELinux
                // check that a file copied in from the phone can fail; streaming it the way
                // `adb install` does avoids that.
                val out = if (names.size == 1) {
                    val first = sh("pm install -r -t $g/base.apk", 240_000)
                    if ("Success" in first) first
                    else sh("cat $g/base.apk | pm install -r -t -S ${size["base.apk"]}", 240_000)
                } else {
                    val created = sh("pm install-create -r -t", 30_000)
                    val session = Regex("""\[(\d+)]""").find(created)?.groupValues?.get(1)
                        ?: throw IOException(pmError(created))
                    for (n in names) {
                        var w = sh("pm install-write $session $n $g/$n", 180_000)
                        if ("Success" !in w) w = sh("cat $g/$n | pm install-write -S ${size[n]} $session $n -", 180_000)
                        if ("Success" !in w) {
                            runCatching { sh("pm install-abandon $session", 15_000) }
                            throw IOException(pmError(w))
                        }
                    }
                    sh("pm install-commit $session", 240_000)
                }
                if ("Success" !in out) throw IOException(pmError(out))
                "Success"
            } finally {
                stage.deleteRecursively()
            }
        }
    }

    private fun pmError(out: String) = out.lineSequence().drop(1).map { it.trim() }.lastOrNull { it.isNotEmpty() }
        ?: "The package manager refused the app"

    override suspend fun applySpoof(vmId: String, spoof: SpoofProfile): Result<Unit> = runCatching {
        val v = vm ?: throw IOException("The machine is not running")
        vm = v.copy(spoof = spoof)
        // Device identity and the rest apply from the next start.
        GuestProps.writeOverlay(guestDir(vmId), Catalog.rom(v.romId), settings.lowMemory, vm!!, context.applicationInfo.nativeLibraryDir, context.assets, File(context.filesDir, "roms/${v.romId}-overlay"))
        if (state.value !is VmState.Running) return@runCatching
        val out = sh(Spoof.liveCommands(spoof).joinToString(" && "), 20_000)
        if (!exitOk(out)) throw IOException(out.lineSequence().drop(1).lastOrNull { it.isNotBlank() } ?: "The guest refused the region settings")
        startLocation(spoof)
    }

    private var locationJob: Job? = null

    /**
     * Location through Android's test providers ("cmd location", Android 12 and later), run as
     * the shell user that holds the mock-location permission. Refreshed every few seconds so apps
     * that ask for updates keep getting them.
     */
    private fun startLocation(p: SpoofProfile) {
        locationJob?.cancel()
        val v = vm ?: return
        if (Catalog.rom(v.romId).sdk < 31) return
        val lat = p.lat
        val lng = p.lng
        val providers = listOf("gps", "network")
        if (lat == null || lng == null) {
            locationJob = scope.launch {
                runCatching { sh(providers.joinToString("; ") { "nb-runas 2000 cmd location providers remove-test-provider $it" }, 15_000) }
            }
            return
        }
        val at = String.format(Locale.ROOT, "%.6f,%.6f", lat, lng)
        locationJob = scope.launch {
            val setup = listOf("appops set com.android.shell android:mock_location allow", "cmd location set-location-enabled true") +
                providers.flatMap {
                    listOf(
                        "nb-runas 2000 cmd location providers add-test-provider $it",
                        "nb-runas 2000 cmd location providers set-test-provider-enabled $it true",
                    )
                }
            runCatching { sh(setup.joinToString("; "), 20_000) }
            val update = providers.joinToString("; ") { "nb-runas 2000 cmd location providers set-test-provider-location $it --location $at --accuracy 5" }
            while (isActive && state.value is VmState.Running) {
                runCatching { sh(update, 10_000) }
                delay(5_000)
            }
        }
    }

    private var paused = false

    /** Battery preset: freeze the guest while its screen is minimized (CPU and battery, not RAM). */
    override fun setVisible(vmId: String, visible: Boolean) {
        val v = vm ?: return
        if (v.preset != "battery" || state.value !is VmState.Running) return
        val h = helper ?: return
        if (!visible && !paused) {
            paused = true
            scope.launch { h.request("pause", vmId) }
        } else if (visible && paused) {
            paused = false
            scope.launch { h.request("resume", vmId) }
        }
    }

    /** While booting: shows the guest's kernel log and stops a crash loop instead of spinning forever. */
    private suspend fun watchBoot(vm: VmConfig) {
        val started = System.currentTimeMillis()
        val kmsg = File(guestDir(vm.id), "rootless/rootfs/dev/kmsg")
        var shown = 0
        var nb64Shown = false
        var vkprobeShown = false
        var lastSize = -1L
        var lastChange = started
        while (scope.isActive && state.value is VmState.Booting) {
            if (!nb64Shown) {
                val nb64 = runCatching { File(guestDir(vm.id), "nb64-status.txt").readText().trim() }.getOrNull()
                if (!nb64.isNullOrBlank()) {
                    nb64Shown = true
                    line(nb64.take(200), 0.47f)
                }
            }
            if (!vkprobeShown && usedGpu) {
                // Exec-context probe results, written by the helper before
                // kumquat starts (plain + LD_LIBRARY_PATH runs).
                val probe = runCatching {
                    File(guestDir(vm.id), "rootless/logs/vkprobe.log").readLines()
                        .filter { it.startsWith("[vmengine] vkprobe ") }
                }.getOrNull().orEmpty()
                if (probe.isNotEmpty()) {
                    vkprobeShown = true
                    probe.forEach { line(it.take(220), 0.47f) }
                }
            }
            delay(2000)
            val size = kmsg.length()
            if (size != lastSize) {
                lastSize = size
                lastChange = System.currentTimeMillis()
            } else if (System.currentTimeMillis() - lastChange > 5 * 60_000) {
                return fail("The guest stopped making progress (no new boot messages for 5 minutes)")
            }
            val lines = BootLogs.tail(kmsg, 400)
            val zygoteStarts = lines.count { "starting service 'zygote'" in it }
            val fresh = lines.takeLast(6).filter { it.isNotBlank() }
            if (fresh.isNotEmpty() && lines.size != shown) {
                shown = lines.size
                val elapsed = (System.currentTimeMillis() - started) / 1000f
                fresh.takeLast(2).forEach { line(it.substringAfter("> ").take(160), (0.5f + elapsed / 600f).coerceAtMost(0.95f)) }
            }
            // Mali: the GPU buffers it shares are read-only, so the guest's ANGLE can't allocate and
            // SurfaceFlinger crash-loops while the GPU server stays up (issue #4). Same cure.
            val sfCrashes = lines.count { "Service 'surfaceflinger'" in it && "received signal" in it }
            if (usedGpu && !gpuRetried && (sfCrashes >= 3 || zygoteStarts >= 8)) {
                // A new job: gpuFallback cancels this watchdog.
                scope.launch { gpuFallback("SurfaceFlinger keeps crashing with GPU acceleration") }
                return
            }
            if (zygoteStarts >= 8) return fail("The guest keeps restarting (zygote crashed $zygoteStarts times)")
            if (System.currentTimeMillis() - started > 15 * 60_000) return fail("The guest did not finish booting in 15 minutes")
        }
    }

    /**
     * Some phones' Vulkan drivers can't run the GPU server (Galaxy A32, Mali-G52: vkCreateInstance
     * not found), or share buffers the guest can't map (Mali-G615, issue #4). Instead of failing, boot again with software rendering, and keep doing so on
     * this phone until the app is updated (a new version tries the GPU once more).
     */
    private suspend fun gpuFallback(message: String) {
        val v = vm ?: return fail(message)
        if (gpuRetried) return fail(message)
        gpuRetried = true
        // Remembered on this device; the next app version forgets it once and
        // tries the GPU again (v1.2.1 probe build must not be hidden by it).
        gpuPrefs.edit().putBoolean(GPU_FAILED, true).apply()
        line("[vmengine] GPU failed, retrying with software rendering", 0.44f)
        line("[vmengine] GPU failure was: $message", 0.44f)
        watchdog?.cancel()
        closeDisplay()
        // Preserve attempt-1 logs before the retry truncates them (prepare/init/
        // binderd/kmsg are reopened empty by the next boot).
        preserveAttemptLogs(v)
        val old = helper
        helper = null
        attempt++ // invalidate every event the old helper may still emit
        old?.let {
            runCatching { it.request("stop", v.id, timeoutMs = 30_000) }
            runCatching { it.request("quit", timeoutMs = 8_000) }
            it.destroy()
        }
        runCatching { File(guestDir(v.id), "rootless/rootfs/dev/kmsg").takeIf { it.isFile }?.writeText("") }
        startAttempt(v, null, retry = true)
    }

    private fun preserveAttemptLogs(v: VmConfig) {
        runCatching {
            val guest = guestDir(v.id)
            val dst = File(guest, "attempt1-logs").apply { deleteRecursively(); mkdirs() }
            File(guest, "rootless/logs").listFiles()?.forEach { f ->
                if (f.isFile) f.copyTo(File(dst, f.name), overwrite = true)
            }
            File(guest, "rootless/rootfs/dev/kmsg").takeIf { it.isFile }
                ?.copyTo(File(dst, "kmsg.txt"), overwrite = true)
            File(guest, "nb64-status.txt").takeIf { it.isFile }
                ?.copyTo(File(dst, "nb64-status.txt"), overwrite = true)
        }
    }

    private fun versionCode() = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()

    private suspend fun fail(message: String) {
        if (state.value is VmState.Failed) return
        val v = vm
        if (v != null) {
            val nb64 = runCatching { File(guestDir(v.id), "nb64-status.txt").readText().trim() }.getOrNull()
            line(nb64?.take(200) ?: "[vmengine] 64-bit status missing: prepare did not reach the overlay step", 1f)
        }
        line("[vmengine] $message", 1f)
        var dir: String? = null
        if (v != null && settings.saveBootLogs) {
            line("[vmengine] saving logs…", 1f)
            dir = collectLogs(v, message)
            line(if (dir != null) "[vmengine] logs saved to $dir" else "[vmengine] could not save logs", 1f)
        }
        state.value = VmState.Failed(message, dir, synchronized(log) { log.toList() })
        runCatching { helper?.request("kill", v?.id.orEmpty(), timeoutMs = 10_000) }
        closeDisplay()
    }

    private suspend fun collectLogs(v: VmConfig, message: String): String? {
        val h = helper
        val guest = guestDir(v.id)
        val texts = LinkedHashMap<String, String>()
        texts["summary.txt"] = buildString {
            appendLine("Nestbox ${context.packageManager.getPackageInfo(context.packageName, 0).versionName}")
            appendLine("Machine: ${v.name} (${v.id}) · Modern · ${v.romId} · ${v.preset} · ${v.res}")
            appendLine("Phone: ${host.deviceName} · ${host.osVersion} · ${host.socName} · ${host.gpu}")
            appendLine("GPU acceleration: ${settings.gpuAcceleration} (used: $usedGpu)")
            runCatching { File(guest, "smooth-status.txt").readText().trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
            runCatching { File(guest, "boot-seconds.txt").readText().trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { appendLine("Last boot to guest home: ${it}s") }
            runCatching { File(guest, "gpu-status.txt").readText().trim() }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
            appendLine("Failure: $message")
        }
        if (h != null) {
            runCatching { h.request("diag", v.id, timeoutMs = 15_000) }.getOrNull()?.let { texts["diag.txt"] = it.payload }
            // The guest's own logcat explains crashes; it works as long as the guest's logd is up.
            runCatching { h.request("exec", v.id, "15000", "logcat", "-d", "-b", "all", timeoutMs = 20_000) }.getOrNull()
                ?.let { texts["guest-logcat.txt"] = it.payload }
            texts["engine-stderr.txt"] = h.stderrTail()
        }
        val kmsgFile = File(guest, "rootless/rootfs/dev/kmsg")
        if (!kmsgFile.isFile || kmsgFile.length() == 0L) {
            texts["kmsg-note.txt"] = "kmsg empty at collect time (truncated by a retry prepare, or guest init wrote nothing). See engine-logs-attempt1/kmsg.txt for the GPU attempt."
        }
        // App-process probe in full; the exec-context runs are in
        // engine-logs/vkprobe.log (and engine-logs-attempt1 after a fallback).
        texts["vkprobe-app.txt"] = VkProbe.fullText()
        texts["nestbox-boot.txt"] = synchronized(log) { log.joinToString("\n") }
        return BootLogs.save(
            context, v.name, texts,
            mapOf(
                "engine-logs" to File(guest, "rootless/logs"),
                "engine-logs-attempt1" to File(guest, "attempt1-logs"),
                "kmsg.txt" to File(guest, "rootless/rootfs/dev/kmsg"),
                "tombstones" to File(guest, "rootless/data/tombstones"),
                "anr" to File(guest, "rootless/data/anr"),
            ),
        )
    }

    private fun openDisplay() {
        val v = vm ?: return
        val s = surface ?: return
        if (!VineRuntime.isLoaded) return
        val fb = File(guestDir(v.id), "shared/vinefb")
        if (!fb.exists()) return
        if (display == 0L) {
            display = VineRuntime.openDisplay(fb.path)
            if (display == 0L) return
        }
        // Host presentation rate must match the guest refresh (both 30 on
        // Smooth): mismatched pacing showed as double-text tearing/ghosting
        // in the v1.1.1 phone video. Set on every open, not just the first,
        // so a preset change cannot leave a stale rate behind.
        VineRuntime.setDisplayFrameRate(display, lastFps)
        VineRuntime.attachSurface(display, s)
        VineRuntime.startRendering(display)
    }

    private fun closeDisplay() {
        if (display != 0L) {
            runCatching { VineRuntime.stopRendering(display) }
            runCatching { VineRuntime.closeDisplay(display) }
            display = 0L
        }
    }

    override fun attachSurface(vmId: String, surface: Surface?, width: Int, height: Int) {
        this.surface = surface
        viewW = width
        viewH = height
        if (surface == null) {
            if (display != 0L) runCatching { VineRuntime.detachSurface(display) }
        } else openDisplay()
    }

    override fun sendInput(vmId: String, ev: MotionEvent) {
        val h = helper ?: return
        if (viewW <= 0 || viewH <= 0) return
        val masked = ev.actionMasked
        val sb = StringBuilder("touch ").append(masked).append(' ').append(ev.actionIndex).append(' ').append(ev.pointerCount)
        for (i in 0 until ev.pointerCount) {
            sb.append(' ').append(ev.getPointerId(i)).append(' ')
            sb.append(String.format(Locale.ROOT, "%.4f %.4f", (ev.getX(i) / viewW).coerceIn(0f, 1f), (ev.getY(i) / viewH).coerceIn(0f, 1f)))
        }
        h.send("agent_send", vmId, sb.toString())
    }

    override fun sendKey(vmId: String, keycode: Int) {
        val h = helper ?: return
        h.send("agent_send", vmId, "key $keycode 1")
        h.send("agent_send", vmId, "key $keycode 0")
    }

    override suspend fun stop(vmId: String) {
        watchdog?.cancel()
        locationJob?.cancel()
        // Powered off while still starting (a stuck boot): keep the logs that show where it hung.
        val v = vm
        if (v != null && state.value is VmState.Booting && settings.saveBootLogs) {
            runCatching { collectLogs(v, "Powered off while starting") }
        }
        closeDisplay()
        helper?.let {
            runCatching { it.request("stop", vmId, timeoutMs = 30_000) }
            runCatching { it.request("quit", timeoutMs = 8_000) }
            it.destroy()
        }
        helper = null
        if (app.nestbox.BuildConfig.TAWC_STATS) runCatching { saveStats(vmId) }
        if (state.value !is VmState.Failed) state.value = VmState.Stopped
    }

    override fun state(vmId: String): StateFlow<VmState> = state

    override fun health(vmId: String): Flow<Health> = flow {
        while (true) {
            val ram = ProcUtil.pssBytes(ProcUtil.descendants(android.os.Process.myPid()) + android.os.Process.myPid())
            emit(Health(fps = -1, tempC = host.tempC(), ramBytes = ram, throttled = false))
            delay(3000)
        }
    }

    override suspend fun reconnect(vm: VmConfig) = state.value is VmState.Running

    /** Measurement builds: the run's tawcroot statistics to /sdcard/VMEngine/logs (read with scripts/read_stats.py). */
    private fun saveStats(vmId: String) {
        val src = File(guestDir(vmId), "rootless/tawcroot-stats")
        if (!src.isFile || src.length() == 0L) return
        val v = vm
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date())
        @Suppress("DEPRECATION")
        val dir = File(android.os.Environment.getExternalStorageDirectory(), "VMEngine/logs").apply { mkdirs() }
        val base = "stats-$vmId-$stamp"
        src.copyTo(File(dir, "$base.bin"), overwrite = true)
        val secs = (android.os.SystemClock.elapsedRealtime() - startedAt) / 1000
        File(dir, "$base.txt").writeText(
            buildString {
                appendLine("seconds=$secs")
                appendLine("rom=${v?.romId}")
                appendLine("preset=${v?.preset}")
                appendLine("res=${v?.res}")
                appendLine("gpu=${settings.gpuAcceleration}")
                appendLine("lowMemory=${settings.lowMemory}")
                appendLine("phone=${host.deviceName} · ${host.socName} · ${host.ramGb} GB · ${host.osVersion}")
                appendLine("app=${app.nestbox.BuildConfig.VERSION_NAME}")
            }
        )
    }

    private fun nativeLib(name: String) = File(context.applicationInfo.nativeLibraryDir, name).path

    companion object {
        private const val GPU_FAILED = "gpu_failed_device"
        private const val GPU_FAILED_CLEARED_FOR = "gpu_failed_cleared_for_version"
        val KEYS = intArrayOf(KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_HOME, KeyEvent.KEYCODE_APP_SWITCH)
        private val GMS_PACKAGES = listOf("com.google.android.gms", "com.google.android.gsf", "com.android.vending")
    }
}
