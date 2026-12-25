package app.nestbox.ui

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import app.nestbox.adb.PairState
import app.nestbox.adb.PairingService
import app.nestbox.adb.ProcessLimit
import app.nestbox.engine.MachineFiles
import app.nestbox.engine.NoFreeSlotException
import app.nestbox.service.Heartbeat
import app.nestbox.service.VmService
import app.nestbox.xiaomi.XiaomiIntents
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.nestbox.CrashLog
import app.nestbox.NestboxApp
import app.nestbox.host.HostInfo
import app.nestbox.engine.VmState
import app.nestbox.settings.AppSettings
import app.nestbox.vm.Catalog
import app.nestbox.vm.Snapshot
import app.nestbox.vm.SpoofProfile
import app.nestbox.vm.VmConfig
import app.nestbox.vm.VmStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import app.nestbox.bridge.SharedFolder
import app.nestbox.engine.rom.RomStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale


sealed interface UiEvent {
    data object AskNotifications : UiEvent
    /** Storage, to save boot logs and use the shared folder in /sdcard/Nestbox. */
    data object AskStorage : UiEvent
}

/** A phone app; [apks] is the base APK followed by its split APKs. */
data class HostApp(val pkg: String, val name: String, val sizeBytes: Long, val apks: List<File>, val icon: Bitmap?)

data class SharedFile(val icon: String, val name: String, val meta: String)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as NestboxApp
    val host = app.host
    private val repo = app.repo
    private val engine = app.engine

    val vms: StateFlow<List<VmConfig>> = repo.vms
    val settings: StateFlow<AppSettings> = app.settings.settings
    val setupFinished: Boolean get() = app.setup.finished

    /** Setup row key → done. Real checks where HyperOS reports them, the user's word otherwise. */
    private val _setupDone = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val setupDone: StateFlow<Map<String, Boolean>> = _setupDone.asStateFlow()
    val pairState = ProcessLimit.state

    /** One-shot requests to the activity, e.g. the notification permission prompt. */
    private val _events = MutableSharedFlow<UiEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<UiEvent> = _events.asSharedFlow()

    private val _states = MutableStateFlow<Map<String, VmState>>(emptyMap())
    val states: StateFlow<Map<String, VmState>> = _states.asStateFlow()
    private val watched = mutableSetOf<String>()

    /**
     * v1.5.1 boot readiness: Enter opens only when [ready] is true — ROM
     * prepared, guest booted, debloat done, auto-install apps finished.
     * [stage] is the real work happening now, never a dummy progress bar.
     */
    data class BootReadiness(val stage: String, val pct: Float, val ready: Boolean)
    private val _readiness = MutableStateFlow<Map<String, BootReadiness>>(emptyMap())
    val readiness: StateFlow<Map<String, BootReadiness>> = _readiness.asStateFlow()
    fun readiness(id: String): BootReadiness? = _readiness.value[id]
    private fun setReadiness(id: String, stage: String, pct: Float, ready: Boolean = false) {
        _readiness.update { it + (id to BootReadiness(stage, pct.coerceIn(0f, 1f), ready)) }
    }
    /** Machines whose auto-install already ran this boot (no install loop). */
    private val autoInstallDone = mutableSetOf<String>()

    private val _toast = MutableStateFlow<String?>(null)
    val toast: StateFlow<String?> = _toast.asStateFlow()
    private var toastJob: Job? = null

    private val _hostTemp = MutableStateFlow(host.tempC())
    val hostTemp: StateFlow<Int> = _hostTemp.asStateFlow()

    // Spoof editor
    val spoofDraft = MutableStateFlow(SpoofProfile())

    /** Machine whose display should open, set by a notification tap. */
    val openVm = MutableStateFlow<String?>(null)

    // Running screen
    val floating = MutableStateFlow(false)
    val ballOpen = MutableStateFlow(false)

    // Transfer
    val transferTab = MutableStateFlow("apps")
    private val _hostApps = MutableStateFlow<List<HostApp>>(emptyList())
    val hostApps: StateFlow<List<HostApp>> = _hostApps.asStateFlow()
    private val _copied = MutableStateFlow<Set<String>>(emptySet())
    val copied: StateFlow<Set<String>> = _copied.asStateFlow()
    val clipboardSync = MutableStateFlow(true)

    private val _importStatus = MutableStateFlow<String?>(null)
    /** Last import/install result, shown on the Transfer screen (firing proof). */
    val importStatus: StateFlow<String?> = _importStatus.asStateFlow()

    private val _sharedFiles = MutableStateFlow<List<SharedFile>>(emptyList())
    /** The newest files in the shared folder (/sdcard/Nestbox). */
    val sharedFiles: StateFlow<List<SharedFile>> = _sharedFiles.asStateFlow()

    init {
        refreshSetup()
        viewModelScope.launch {
            repo.vms.collect { list -> list.forEach { watch(it.id) } }
        }
        viewModelScope.launch {
            while (true) {
                _hostTemp.value = host.tempC()
                delay(30_000)
            }
        }
        // Machines that were running when the app last closed: reattach, or learn HyperOS killed them.
        repo.vms.value.filter { it.lastStatus == VmStatus.Running }.forEach { vm ->
            viewModelScope.launch { engine.reconnect(vm) }
        }
        viewModelScope.launch {
            ProcessLimit.state.collect { if (it == PairState.Done) refreshSetup() }
        }
    }

    /** Real memory (PSS) per machine, from the engines' health reports. */
    private val _ram = MutableStateFlow<Map<String, Long>>(emptyMap())
    val ram: StateFlow<Map<String, Long>> = _ram.asStateFlow()

    private fun watch(id: String) {
        if (!watched.add(id)) return
        viewModelScope.launch {
            engine.health(id).collect { h -> _ram.update { it + (id to h.ramBytes) } }
        }
        viewModelScope.launch {
            engine.state(id).collect { st ->
                _states.update { it + (id to st) }
                when (st) {
                    is VmState.Booting -> setReadiness(id, stageLabel(st.logLine), 0.05f + st.pct * 0.8f)
                    VmState.Running -> {
                        repo.update(id) { it.copy(lastStatus = VmStatus.Running, lastSeenMs = null) }
                        if (autoInstallDone.add(id)) {
                            // Apps install BEFORE Ready, counted on screen, so the
                            // guest home never fills up one app at a time.
                            setReadiness(id, "Installing apps…", 0.9f)
                            viewModelScope.launch {
                                autoInstallApps(id) { done, total, label ->
                                    setReadiness(id, "Installing apps $done/$total · $label",
                                        0.9f + 0.09f * done / total.coerceAtLeast(1))
                                }
                                setReadiness(id, "Ready", 1f, ready = true)
                                importLog("[vmengine] machine ready: Enter enabled")
                            }
                        } else if (_readiness.value[id]?.ready != true) {
                            setReadiness(id, "Ready", 1f, ready = true)
                        }
                    }
                    is VmState.Killed -> {
                        autoInstallDone.remove(id)
                        _readiness.update { it - id }
                        repo.update(id) {
                            it.copy(lastStatus = VmStatus.Killed, lastSeenMs = st.lastSeenMs ?: it.lastSeenMs ?: System.currentTimeMillis())
                        }
                    }
                    else -> {
                        autoInstallDone.remove(id)
                        _readiness.update { it - id }
                    }
                }
            }
        }
    }

    /** Human stage text from the engine's real boot log line. */
    private fun stageLabel(logLine: String): String = when {
        logLine.contains("stage:") -> logLine.substringAfter("stage:").substringBefore(" at ").trim()
        logLine.startsWith("Unpacking") || logLine.startsWith("Downloading") -> logLine
        logLine.contains("starting rootless engine") -> "Booting guest…"
        else -> "Preparing system…"
    }

    fun status(vm: VmConfig): VmStatus = when (_states.value[vm.id]) {
        is VmState.Booting -> VmStatus.Booting
        // Engine Running but apps still installing = still Booting for the UI:
        // Enter stays disabled until readiness says 100% ready.
        VmState.Running -> if (_readiness.value[vm.id]?.ready == true) VmStatus.Running else VmStatus.Booting
        is VmState.Killed -> VmStatus.Killed
        else -> if (vm.lastStatus == VmStatus.Killed) VmStatus.Killed else VmStatus.Stopped
    }

    fun health(id: String) = engine.health(id)

    /** Real engines draw into a SurfaceView; the demo engine (emulators) has no guest display. */
    val hasGuestDisplay: Boolean get() = HostInfo.realEngines

    fun attachSurface(id: String, surface: android.view.Surface?, w: Int, h: Int) = engine.attachSurface(id, surface, w, h)
    fun sendInput(id: String, ev: android.view.MotionEvent) = engine.sendInput(id, ev)
    fun sendKey(id: String, keycode: Int) = engine.sendKey(id, keycode)
    fun setVisible(id: String, visible: Boolean) = engine.setVisible(id, visible)

    /** When each machine's last frame was saved; the machine card reloads its picture on change. */
    private val _frames = MutableStateFlow<Map<String, Long>>(emptyMap())
    val frames: StateFlow<Map<String, Long>> = _frames.asStateFlow()

    fun lastFrameFile(id: String) = File(app.filesDir, "vms/$id/last.jpg")

    /** Keeps the guest's screen at minimize time for the machine card (VMOS-style). */
    fun saveLastFrame(id: String, bmp: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val f = lastFrameFile(id)
                f.parentFile?.mkdirs()
                // Preview only: shrink before encoding so the host never holds
                // a full-size guest frame while the guest is eating RAM.
                val small = if (bmp.width > 360) {
                    Bitmap.createScaledBitmap(bmp, 360, (bmp.height * 360 / bmp.width).coerceAtLeast(1), true)
                } else bmp
                val tmp = File(f.path + ".tmp")
                tmp.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 72, it) }
                if (small !== bmp) small.recycle()
                tmp.renameTo(f)
                _frames.update { it + (id to System.currentTimeMillis()) }
            }
            bmp.recycle()
        }
    }

    /** True once: the first time a guest fills the screen, to explain the minimize gesture. */
    fun firstFullScreen(): Boolean {
        val p = app.getSharedPreferences("hints", android.content.Context.MODE_PRIVATE)
        if (p.getBoolean("three_finger", false)) return false
        p.edit().putBoolean("three_finger", true).apply()
        return true
    }

    fun showToast(text: String) {
        toastJob?.cancel()
        _toast.value = text
        toastJob = viewModelScope.launch {
            delay(2200)
            _toast.value = null
        }
    }

    // ---- Setup
    /** Re-reads every check; the setup screen calls this each time it comes back into view. */
    fun refreshSetup() {
        app.setup.refresh()
        val flags = app.setup.done.value
        val c = app.checks
        _setupDone.value = mapOf(
            "autostart" to (c.autostart() ?: (flags["autostart"] == true)),
            "battery" to c.battery(),
            "recents" to (flags["recents"] == true),
            "popup" to c.popup(),
            "processes" to (flags["processes"] == true),
            "gameturbo" to (flags["gameturbo"] == true),
        )
    }

    /** Opens the HyperOS screen for a setup row. Rows the phone cannot report count as done once opened. */
    fun openFix(key: String) {
        when (key) {
            "autostart" -> {
                XiaomiIntents.autostart(app)
                if (app.checks.autostart() == null) app.setup.mark("autostart")
            }
            "battery" -> XiaomiIntents.battery(app)
            "popup" -> XiaomiIntents.popup(app)
            "gameturbo" -> XiaomiIntents.gameTurbo(app)
        }
    }

    /** The user confirmed a step Nestbox cannot check (Lock in Recents). */
    fun confirmFix(key: String) {
        app.setup.mark(key)
        refreshSetup()
    }

    /** Starts pairing with Wireless debugging and opens its settings screen. */
    fun startPairing() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (ProcessLimit.state.value !is PairState.Working) ProcessLimit.reset()
        PairingService.start(app)
        XiaomiIntents.wirelessDebugging(app)
    }

    fun submitPairingCode(code: String) {
        viewModelScope.launch { ProcessLimit.pairAndFix(app, code) }
    }

    fun finishSetup() {
        app.setup.finished = true
    }

    // ---- Settings
    fun updateSettings(change: (AppSettings) -> AppSettings) = app.settings.update(change)

    // ---- Machines
    fun start(id: String) {
        val vm = repo.get(id) ?: return
        floating.value = false
        ballOpen.value = false
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskNotifications)
        if (app.settings.settings.value.saveBootLogs &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) _events.tryEmit(UiEvent.AskStorage)
        val wasKilled = status(vm) == VmStatus.Killed
        viewModelScope.launch {
            try {
                engine.start(vm, null)
                if (wasKilled) showToast("Resumed from last saved state")
            } catch (_: NoFreeSlotException) {
                showToast("Machine is already starting")
            }
        }
    }

    fun stop(id: String) {
        viewModelScope.launch {
            engine.stop(id)
            repo.update(id) { it.copy(lastStatus = VmStatus.Stopped) }
        }
    }

    /** Power Off: same stop, named the way the buttons say it. */
    fun powerOff(id: String) {
        stop(id)
        showToast("Powered off")
    }

    /**
     * Restart System: really power the guest off, wait until its process is
     * gone, then boot it again. A marker file makes the next boot log prove it:
     * "[vmengine] restart requested: guest rebooting".
     */
    fun restart(id: String) {
        val vm = repo.get(id) ?: return
        viewModelScope.launch {
            runCatching {
                val marker = File(app.filesDir, "vms/$id/guest/restart-requested")
                marker.parentFile?.mkdirs()
                marker.writeText(System.currentTimeMillis().toString())
            }
            showToast("Restarting system…")
            engine.stop(id)
            repo.update(id) { it.copy(lastStatus = VmStatus.Stopped) }
            // Wait for the machine process heartbeat to stop (max ~20s), then boot.
            var waited = 0
            while (waited < 40) {
                val hb = Heartbeat.read(app, id)
                if (hb == null || hb.stopped || !hb.fresh()) break
                delay(500); waited++
            }
            delay(800)
            val fresh = repo.get(id) ?: vm
            try {
                engine.start(fresh, null)
            } catch (_: NoFreeSlotException) {
                showToast("Machine is already starting")
            }
        }
    }

    // ---- Last crash (home banner + share)
    private val _lastCrash = MutableStateFlow(CrashLog.summary(app))
    val lastCrash: StateFlow<String?> = _lastCrash.asStateFlow()

    fun dismissCrash() {
        CrashLog.clear(app)
        _lastCrash.value = null
    }

    fun shareCrashLog() {
        val text = CrashLog.text(app)
        if (text.isBlank()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "VM Engine crash log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        runCatching {
            app.startActivity(Intent.createChooser(send, "Share crash log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /** The engine's failure for this machine, if its last start failed. */
    fun failure(id: String): VmState.Failed? = _states.value[id] as? VmState.Failed

    /** Stops the machine if needed, then erases it and everything in it. */
    fun deleteMachine(id: String, done: () -> Unit) {
        val vm = repo.get(id) ?: return
        viewModelScope.launch {
            val st = status(vm)
            if (st == VmStatus.Running || st == VmStatus.Booting) engine.stop(id)
            withContext(Dispatchers.IO) {
                repeat(10) { if (Heartbeat.read(app, id)?.fresh() == true && Heartbeat.read(app, id)?.stopped == false) delay(500) }
                MachineFiles.delete(app, id)
            }
            repo.remove(id)
            showToast("${vm.name} deleted")
            done()
        }
    }

    fun toggle(id: String, key: String) {
        val vm = repo.get(id) ?: return
        repo.update(id) {
            when (key) {
                "root" -> it.copy(root = !it.root)
                "xposed" -> it.copy(xposed = !it.xposed)
                "gms" -> it.copy(gms = !it.gms)
                else -> it.copy(keepAlive = !it.keepAlive)
            }
        }
        if (status(vm) == VmStatus.Running && key != "keepAlive") showToast("Applies on next restart")
    }

    /** Preset (cores, memory cap, fps) and resolution are read when the machine starts. */
    fun setFps(id: String, fps: Int) {
        repo.update(id) { it.copy(fps = fps) }
        showToast(if (fps == 0) "Refresh rate: phone maximum (next start)" else "Refresh rate: $fps Hz (next start)")
    }

    fun setPreset(id: String, preset: String) = changeHardware(id) { it.copy(preset = preset) }

    fun setResolution(id: String, res: String) {
        changeHardware(id) { it.copy(res = res) }
        logDisplaySize(res)
        showToast("Display size: $res (applies on next start)")
    }

    /**
     * Home display-size selector: works before the machine exists too.
     * The choice is stored and used when Start System creates the machine;
     * for an existing machine it updates its config for the next start.
     */
    fun setDisplaySize(res: String) {
        app.getSharedPreferences("vmengine", android.content.Context.MODE_PRIVATE)
            .edit().putString("display_size", res).apply()
        val existing = repo.vms.value.firstOrNull { it.romId in setOf("a13gapps", "a13slim", "a13import") }
        if (existing != null) repo.update(existing.id) { it.copy(res = res) }
        logDisplaySize(res)
        showToast("Display size: $res (applies on next start)")
    }

    /** Firing proof: every display-size pick lands in the log file. */
    private fun logDisplaySize(res: String) {
        android.util.Log.i("VMEngine", "[vmengine] display size selected: $res")
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val dir = java.io.File(android.os.Environment.getExternalStorageDirectory(), "VMEngine/logs")
                dir.mkdirs()
                java.io.File(dir, "display.log").appendText("[vmengine] display size selected: $res\n")
            }
        }
    }

    private fun changeHardware(id: String, change: (VmConfig) -> VmConfig) {
        val vm = repo.get(id) ?: return
        val next = change(vm)
        if (next == vm) return
        repo.update(id) { change(it) }
        val st = status(vm)
        if (st == VmStatus.Running || st == VmStatus.Booting) showToast("Applies on next restart")
    }


    fun copyAdb() {
        val cm = app.getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("adb", "adb connect 127.0.0.1:5556"))
        showToast("adb connect 127.0.0.1:5556 copied")
    }

    // ---- Spoof
    fun openSpoof(id: String) {
        spoofDraft.value = repo.get(id)?.spoof ?: SpoofProfile()
    }

    fun applySpoof(id: String) {
        val p = spoofDraft.value
        val place = Catalog.place(p.place)
        val profile = p.copy(lat = place.lat, lng = place.lng)
        val before = repo.get(id)?.spoof
        repo.update(id) { it.copy(spoof = profile) }
        // A running machine takes the region and location now; device identity at its next start.
        val vm = repo.get(id) ?: return
        val restart = before?.device != profile.device
        if (status(vm) != VmStatus.Running) return showToast("Profile saved · applies when the machine starts")
        viewModelScope.launch {
            engine.applySpoof(id, profile)
                .onSuccess {
                    showToast(if (restart) "Region and location applied · restart the machine for the new device" else "Profile applied · reopen apps to refresh")
                }
                .onFailure { showToast("Could not apply the profile" + reason(it)) }
        }
    }

    /** Reads the shared folder (machines see it live as /sdcard/Host). */
    fun refreshShared(@Suppress("UNUSED_PARAMETER") vmId: String) {
        viewModelScope.launch { _sharedFiles.value = listShared() }
    }

    private suspend fun listShared(): List<SharedFile> = withContext(Dispatchers.IO) {
        val root = SharedFolder.hostDir()
        val day = SimpleDateFormat("MMM d", Locale.US)
        SharedFolder.hostFiles().sortedByDescending { it.mtimeSec }.take(12).map { e ->
            val ext = e.path.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val icon = when (ext) {
                "png", "jpg", "jpeg", "webp", "gif", "heic" -> "image"
                "zip", "apk", "7z", "rar", "gz", "tar" -> "zip"
                else -> "text"
            }
            val size = File(root, e.path).length().let { b ->
                if (b >= 1_000_000) String.format(Locale.US, "%.1f MB", b / 1e6) else "${(b + 999) / 1000} KB"
            }
            val ms = e.mtimeSec * 1000
            val diffDays = ((System.currentTimeMillis() - ms) / 86_400_000L)
            val whenText = when (diffDays) { 0L -> "today"; 1L -> "yesterday"; else -> day.format(Date(ms)) }
            SharedFile(icon, e.path, "$size · $whenText")
        }
    }

    private fun reason(e: Throwable) = e.message?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()

    fun toggleJoystick(id: String) = repo.update(id) { it.copy(spoof = it.spoof.copy(joystick = !it.spoof.joystick)) }

    // ---- Transfer
    fun loadHostApps() {
        if (_hostApps.value.isNotEmpty()) return
        viewModelScope.launch {
            _hostApps.value = withContext(Dispatchers.IO) {
                val pm = app.packageManager
                val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                pm.queryIntentActivities(launcher, 0).map { it.activityInfo.applicationInfo }
                    .distinctBy { it.packageName }
                    .filter { it.packageName != app.packageName && it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
                    .map { ai ->
                        val files = listOf(ai.sourceDir) + ai.splitSourceDirs.orEmpty()
                        HostApp(
                            ai.packageName, pm.getApplicationLabel(ai).toString(), files.sumOf { File(it).length() },
                            files.map { File(it) }, runCatching { pm.getApplicationIcon(ai).toBitmap(96, 96) }.getOrNull(),
                        )
                    }
                    .sortedBy { it.name.lowercase() }
            }
        }
    }

    /** Records an import/install result on screen and in /sdcard/VMEngine/logs/import.log. */
    private fun importLog(line: String) {
        _importStatus.value = line
        runCatching {
            val dir = File(SharedFolder.hostDir(), "logs"); dir.mkdirs()
            File(dir, "import.log").appendText(
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()) + " [vmengine] " + line + "\n")
        }
    }

    /** Copies picked files into the shared folder: guest sees them at /sdcard/Host/Imported. */
    fun importFiles(vmId: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            importLog("Importing ${uris.size} file(s)…")
            val result = withContext(Dispatchers.IO) { runCatching {
                val dir = File(SharedFolder.hostDir(), "Imported"); dir.mkdirs()
                val names = uris.map { uri ->
                    val name = app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "file"
                    val safe = name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                    app.contentResolver.openInputStream(uri)?.use { input ->
                        File(dir, safe).outputStream().use { input.copyTo(it) }
                    } ?: throw java.io.IOException("Could not read $name")
                    safe
                }
                names
            } }
            result.onSuccess {
                importLog("Imported ${it.size} file(s) to guest /sdcard/Host/Imported: ${it.joinToString()}")
                showToast("Files imported into the machine")
                refreshShared(vmId)
            }.onFailure {
                importLog("Import failed: " + (it.message ?: "unknown error"))
                showToast("Import failed" + reason(it))
            }
        }
    }

    /**
     * Via Browser from its official direct APK (res.viayoo.com, linked from the
     * developer's own GitHub tuyafeng/Via). Downloaded at tap time, never bundled,
     * then installed into the guest with the same pm install path as any APK.
     */
    fun installViaBrowser(vmId: String) {
        viewModelScope.launch {
            importLog("Downloading Via Browser from official site (res.viayoo.com)…")
            val file = withContext(Dispatchers.IO) { runCatching {
                val out = File(app.cacheDir, "via-release.apk")
                val conn = java.net.URL("https://res.viayoo.com/v1/via-release.apk")
                    .openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 20_000; conn.readTimeout = 60_000
                conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
                if (out.length() < 100_000) throw java.io.IOException("Download too small (${out.length()} bytes)")
                out
            } }
            file.onFailure {
                importLog("Via Browser download failed: " + (it.message ?: "unknown error"))
                showToast("Via download failed" + reason(it))
            }.onSuccess { apk ->
                importLog("Via Browser downloaded (${apk.length() / 1024} KB), installing in guest…")
                engine.installApk(vmId, listOf(apk))
                    .onSuccess { importLog("Via Browser installed in guest: Success"); showToast("Via Browser installed") }
                    .onFailure {
                        importLog("Via Browser install failed: " + (it.message ?: "unknown error"))
                        showToast("Via install failed" + reason(it))
                    }
                withContext(Dispatchers.IO) { apk.delete() }
            }
        }
    }

    /**
     * Root Checker (com.joeykrim.rootcheck) has no official direct APK — Play Store
     * only — so open its Play Store page inside the guest for a one-tap install.
     */
    fun openRootCheckerInPlayStore(vmId: String) {
        viewModelScope.launch {
            importLog("Opening Root Checker in guest Play Store…")
            engine.guestShell(vmId,
                "am start -a android.intent.action.VIEW -d 'market://details?id=com.joeykrim.rootcheck'")
                .onSuccess { importLog("Root Checker Play Store page opened in guest"); showToast("Play Store opened in the machine") }
                .onFailure {
                    importLog("Could not open Play Store in guest: " + (it.message ?: "unknown error"))
                    showToast("Start the machine first")
                }
        }
    }


    /**
     * Auto-install on every VM start (once per boot, no loop):
     * 1. Every APK the user put in /sdcard/VMEngine/AutoInstall that is not
     *    already installed in the guest (this is where Ashok's own MT Manager
     *    file goes — a MOD APK is never bundled/redistributed by us).
     * 2. Built-in guest apps from official sources only: Via Browser
     *    (res.viayoo.com) and Magisk manager (official GitHub release,
     *    SHA-256 verified). Magisk here is only the manager app; real root
     *    in this machine is our su, not Magisk root.
     * 3. Root Checker has no official direct APK (Play Store only), so it
     *    auto-installs from the AutoInstall folder if present, else the log
     *    says so plainly instead of faking it.
     * Every app logs installed / already installed / failed with the reason.
     */
    private suspend fun autoInstallApps(vmId: String, onProgress: (Int, Int, String) -> Unit) {
            runCatching {
                val dir = File(SharedFolder.hostDir(), "AutoInstall"); dir.mkdirs()
                importLog("Auto-install check: Via, Root Checker, Magisk + AutoInstall folder")
                val installed = guestPackages(vmId).toMutableSet()
                val folderApks = dir.listFiles { f -> f.isFile && f.name.endsWith(".apk", true) }
                    ?.sortedBy { it.name.lowercase() }.orEmpty()
                // Total = folder APKs + Via + Magisk + Root Checker check.
                val total = folderApks.size + 3
                var done = 0
                // 1) User APKs in /sdcard/VMEngine/AutoInstall
                val prefs = app.getSharedPreferences("autoinstall", android.content.Context.MODE_PRIVATE)
                folderApks.forEach { apk ->
                        onProgress(done, total, apk.name)
                        val pkg = runCatching {
                            app.packageManager.getPackageArchiveInfo(apk.path, 0)?.packageName
                        }.getOrNull()
                        val sig = "$vmId:${apk.name}:${apk.length()}:${apk.lastModified()}"
                        when {
                            pkg != null && pkg in installed ->
                                importLog("Auto-install ${apk.name}: already installed ($pkg)")
                            prefs.getString(sig, null) == "failed" ->
                                importLog("Auto-install ${apk.name}: skipped, failed before (file unchanged)")
                            else -> engine.installApk(vmId, listOf(apk))
                                .onSuccess {
                                    prefs.edit().putString(sig, "done").apply()
                                    importLog("Auto-install ${apk.name}: installed" + (pkg?.let { " ($it)" } ?: ""))
                                }
                                .onFailure {
                                    prefs.edit().putString(sig, "failed").apply()
                                    importLog("Auto-install ${apk.name}: failed - " + (it.message ?: "unknown error"))
                                }
                        }
                        done++; onProgress(done, total, apk.name)
                }
                // 2) Built-ins from official sources (installed set from the one
                // pm list call above; no repeated package scans during boot).
                onProgress(done, total, "Via Browser")
                autoInstallOfficial(vmId, installed, "Via Browser", "mark.via.gp",
                    "https://res.viayoo.com/v1/via-release.apk", null)
                done++; onProgress(done, total, "Magisk")
                autoInstallOfficial(vmId, installed, "Magisk", "com.topjohnwu.magisk",
                    "https://github.com/topjohnwu/Magisk/releases/download/v31.1/Magisk-v31.1.apk",
                    "89cefac0a318afa39fb3880c45c87b036c05bc1ebf02a7b7f8d7c26ac6e7")
                done++; onProgress(done, total, "Root Checker")
                if ("com.joeykrim.rootcheck" in installed) {
                    importLog("Auto-install Root Checker: already installed (com.joeykrim.rootcheck)")
                } else {
                    importLog("Auto-install Root Checker: not installed - no official direct APK " +
                        "(Play Store only). Put its APK in /sdcard/VMEngine/AutoInstall or install " +
                        "it once from the guest Play Store; after that it stays.")
                }
                done++; onProgress(done, total, "Done")
                importLog("Auto-install check done")
            }.onFailure { importLog("Auto-install check failed: " + (it.message ?: "unknown error")) }
    }

    private suspend fun guestPackages(vmId: String): Set<String> =
        engine.guestShell(vmId, "pm list packages").getOrNull()
            ?.lineSequence()?.mapNotNull { it.trim().removePrefix("package:").takeIf { p -> p.isNotBlank() } }
            ?.toSet() ?: emptySet()

    private suspend fun autoInstallOfficial(
        vmId: String, installed: Set<String>, name: String, pkg: String, url: String, sha256: String?,
    ) {
        if (pkg in installed) { importLog("Auto-install $name: already installed ($pkg)"); return }
        val file = withContext(Dispatchers.IO) { runCatching {
            val out = File(app.cacheDir, "autoinstall-$pkg.apk")
            val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 20_000; conn.readTimeout = 120_000
            conn.instanceFollowRedirects = true
            conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }
            if (out.length() < 100_000) throw java.io.IOException("Download too small (${out.length()} bytes)")
            if (sha256 != null) {
                val digest = java.security.MessageDigest.getInstance("SHA-256")
                out.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = input.read(buf); if (n < 0) break; digest.update(buf, 0, n) }
                }
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (actual != sha256) throw java.io.IOException("SHA-256 mismatch, download rejected")
            }
            out
        } }
        file.onFailure { importLog("Auto-install $name: failed - " + (it.message ?: "unknown error")) }
            .onSuccess { apk ->
                engine.installApk(vmId, listOf(apk))
                    .onSuccess { importLog("Auto-install $name: installed ($pkg)") }
                    .onFailure { importLog("Auto-install $name: failed - " + (it.message ?: "unknown error")) }
                withContext(Dispatchers.IO) { apk.delete() }
            }
    }

    fun copyApp(vmId: String, a: HostApp) {
        val key = vmId + a.pkg
        if (key in _copied.value) return
        val vmName = repo.get(vmId)?.name ?: return
        viewModelScope.launch {
            importLog("Installing ${a.name} in guest…")
            engine.installApk(vmId, a.apks).onSuccess {
                _copied.update { it + key }
                importLog("${a.name} installed in guest: Success")
                showToast("${a.name} installed in $vmName")
            }.onFailure {
                importLog("${a.name} install failed: " + (it.message ?: "unknown error"))
                showToast("Could not install ${a.name}" + reason(it))
            }
        }
    }

    fun installApkFrom(vmId: String, uri: Uri) {
        val vmName = repo.get(vmId)?.name ?: return
        viewModelScope.launch {
            val (file, name) = withContext(Dispatchers.IO) {
                val cr = app.contentResolver
                val name = cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: "app.apk"
                val out = File(app.cacheDir, "install.apk")
                cr.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } }
                out to name.removeSuffix(".apk")
            }
            importLog("Installing $name in guest…")
            engine.installApk(vmId, listOf(file))
                .onSuccess { importLog("$name installed in guest: Success"); showToast("$name installed in $vmName") }
                .onFailure {
                    importLog("$name install failed: " + (it.message ?: "unknown error"))
                    showToast("Could not install $name" + reason(it))
                }
            withContext(Dispatchers.IO) { file.delete() }
        }
    }

    // ---- Android 13 system download (Select System screen)
    data class RomState(val downloaded: Boolean = false, val downloading: Boolean = false,
                        val progress: Float = 0f, val label: String = "")
    private val _romState = MutableStateFlow(RomState())
    val romState: StateFlow<RomState> = _romState.asStateFlow()
    private var romJob: Job? = null

    /**
     * v1.4.3: Slim is offered only when its core overlay release really
     * exists (checked over the network). Until/unless that check passes,
     * the card, download and first machine all use the full GAPPS system —
     * a failed slim-core CI job must never block the user.
     * null = not checked yet (treated as unavailable).
     */
    private val _slimAvailable = MutableStateFlow<Boolean?>(null)
    val slimAvailable: StateFlow<Boolean?> = _slimAvailable.asStateFlow()

    fun refreshSlimAvailable() {
        if (_slimAvailable.value == true) return
        val ov = (Catalog.rom("a13slim").source as? Catalog.Source.Waydroid)?.overlay ?: return
        viewModelScope.launch {
            _slimAvailable.value = RomStore(app).overlayPublished(ov.url)
            refreshRomState()
        }
    }

    /** The ROM the card/download/start use right now. */
    fun selectedRom(): Catalog.Rom =
        if (_slimAvailable.value == true) Catalog.rom("a13slim") else Catalog.rom("a13gapps")

    private fun romFilesPresent(): Boolean {
        if (importedRom.value != null) return true
        val src = selectedRom().source as? Catalog.Source.Waydroid ?: return false
        val dir = File(app.filesDir, "roms")
        fun zipName(u: String) = u.removeSuffix("/download").substringAfterLast('/')
        val s = File(dir, zipName(src.system.url)); val v = File(dir, zipName(src.vendor.url))
        val ov = src.overlay?.let {
            File(dir, selectedRom().id + "-overlay").isDirectory || File(dir, zipName(it.url)).length() > 0
        } ?: true
        return s.length() == src.system.bytes && v.length() == src.vendor.bytes && ov
    }

    /** ROM zip imported from phone storage (real name/size), or null. */
    private val _importedRom = MutableStateFlow<RomStore.ImportedRom?>(null)
    val importedRom: StateFlow<RomStore.ImportedRom?> = _importedRom.asStateFlow()

    fun refreshImportedRom() {
        _importedRom.value = RomStore(app).importedRom()
    }

    /** Import ROM zip(s) from storage: verified, progress shown, no download. */
    fun importRom(uris: List<Uri>) {
        if (romJob?.isActive == true) return
        _romState.value = RomState(downloading = true, label = "Importing ROM from storage")
        romJob = viewModelScope.launch {
            runCatching {
                RomStore(app).importRom(uris) { p, label ->
                    _romState.value = RomState(downloading = true, progress = p, label = label)
                }
            }.onSuccess { imp ->
                _importedRom.value = imp
                _romState.value = RomState(downloaded = true, progress = 1f, label = "Imported ${imp.name} · installing…")
                showToast("ROM imported, installing…")
                installImportedRom()
            }.onFailure {
                _romState.value = RomState(downloaded = romFilesPresent(), label = it.message ?: "Import failed")
                showToast("ROM import failed")
            }
        }
    }

    /**
     * Import = install: select zip, verify, then the machine is switched to
     * the imported ROM and started — no extra step. Guest data (apps/files)
     * is kept; only the system/vendor images are replaced, like flashing a
     * ROM. Ready/Enter still wait for the full boot-readiness gate.
     */
    private fun installImportedRom() {
        viewModelScope.launch {
            val existing = repo.vms.value.firstOrNull { it.romId in setOf("a13gapps", "a13slim", "a13import") }
            if (existing == null) {
                importLog("[vmengine] imported ROM installed: creating machine and starting")
                startSystem()
                return@launch
            }
            val st = status(existing)
            if (st == VmStatus.Running || st == VmStatus.Booting) {
                engine.stop(existing.id)
                var waited = 0
                while (waited < 40) {
                    val hb = Heartbeat.read(app, existing.id)
                    if (hb == null || hb.stopped || !hb.fresh()) break
                    delay(500); waited++
                }
            }
            withContext(Dispatchers.IO) {
                val guest = File(app.filesDir, "vms/${existing.id}/guest")
                File(guest, "system.img").delete()
                File(guest, "vendor.img").delete()
                File(guest, "manifest.json").delete()
            }
            repo.update(existing.id) { it.copy(romId = "a13import", lastStatus = VmStatus.Stopped) }
            importLog("[vmengine] imported ROM installed on machine, starting")
            _romState.value = RomState(downloaded = true, progress = 1f, label = "ROM installed · starting…")
            start(existing.id)
        }
    }

    /** Export downloaded ROM to a user-chosen zip (SAF). Real progress/size/SHA. */
    fun exportRom(uri: Uri) {
        if (romJob?.isActive == true) return
        _romState.value = RomState(downloading = true, label = "Exporting ROM zip…")
        romJob = viewModelScope.launch {
            runCatching {
                val out = app.contentResolver.openOutputStream(uri, "wt")
                    ?: throw java.io.IOException("Cannot write to the chosen location")
                out.use { stream ->
                    RomStore(app).exportRom(selectedRom(), stream) { p, label ->
                        _romState.value = RomState(downloading = true, progress = p, label = label)
                    }
                }
            }.onSuccess { r ->
                _romState.value = RomState(downloaded = true, progress = 1f,
                    label = "Exported ${RomStore.mb(r.bytes)} · SHA-256 ${r.sha256.take(16)}…")
                importLog("[vmengine] ROM exported: ${r.entries.joinToString()} · ${r.bytes} bytes · sha256=${r.sha256}")
                showToast("ROM zip exported")
            }.onFailure {
                _romState.value = RomState(downloaded = romFilesPresent(), label = it.message ?: "Export failed")
                importLog("[vmengine] ROM export failed: " + (it.message ?: "unknown error"))
                showToast("Export failed")
            }
        }
    }

    fun refreshRomState() {
        if (!_romState.value.downloading) _romState.value = RomState(downloaded = romFilesPresent())
    }

    /** Real download with progress; interrupted downloads resume from .part ranges. */
    fun downloadRom() {
        if (romJob?.isActive == true) return
        if (romFilesPresent()) { refreshRomState(); showToast("System is already on the phone"); return }
        _romState.value = RomState(downloading = true, label = "Starting download")
        romJob = viewModelScope.launch {
            runCatching { RomStore(app).ensureWaydroid(selectedRom()) { p, label ->
                _romState.value = RomState(downloading = true, progress = p, label = label)
            } }.onSuccess {
                _romState.value = RomState(downloaded = true, progress = 1f, label = "Downloaded")
                showToast(selectedRom().name + " downloaded")
            }.onFailure {
                _romState.value = RomState(downloaded = romFilesPresent(), label = it.message ?: "Download failed")
                showToast("Download failed · tap Download to resume")
            }
        }
    }

    /**
     * Start System: creates the one Android 13 machine (root ON) on first use, then starts it.
     * Adaptive default: weak phones get a lighter preset/resolution, strong phones the
     * full smooth one — one setting is not forced on every device. An old Android 11
     * machine from earlier builds is never started or deleted; it is simply not the
     * primary machine any more (see VmRepository.primaryOnly).
     */
    fun startSystem(): String {
        val existing = repo.vms.value.firstOrNull { it.romId in setOf("a13gapps", "a13slim", "a13import") }
        if (existing != null) {
            // v1.1.0 gave 12 GB phones Performance; this phone class boots smoother on Smooth.
            if (existing.preset == "perf" && host.ramGb < 16) setPreset(existing.id, "balanced")
            // v1.2.0 smoothness: existing Smooth machine at 720x1600 moves to
            // 540x1200 on Start (guest data untouched, no ROM re-download).
            // The user can pick 720x1600 again in Display settings afterwards;
            // that choice then sticks because res is no longer the old default
            // only if they change it after this one migration... to keep their
            // later choice, migration runs once via a marker file.
            val marker = java.io.File(app.filesDir, "smooth540-migrated")
            if (!marker.exists()) {
                if (existing.preset == "balanced" && existing.res == "720×1600") setResolution(existing.id, "540×1200")
                marker.writeText("1")
            }
            start(existing.id); return existing.id
        }
        val cores = Runtime.getRuntime().availableProcessors()
        val ram = host.ramGb
        val (preset, adaptiveRes) = when {
            ram <= 4 || cores <= 4 -> "battery" to "540×1200"
            ram >= 16 && cores >= 8 -> "perf" to "720×1600"
            else -> "balanced" to "540×1200"
        }
        val res = app.getSharedPreferences("vmengine", android.content.Context.MODE_PRIVATE)
            .getString("display_size", null)?.takeIf { it in Catalog.resolutions } ?: adaptiveRes
        val vm = VmConfig(
            id = repo.newId(), name = "Android 13", engine = Catalog.MODERN, romId = if (importedRom.value != null) "a13import" else selectedRom().id,
            preset = preset, res = res,
            root = true, xposed = false, gms = true, keepAlive = true, shared = true,
        )
        repo.add(vm)
        start(vm.id)
        return vm.id
    }

    // ---- Root test: real su inside the guest
    private val _rootTest = MutableStateFlow<String?>(null)
    val rootTest: StateFlow<String?> = _rootTest.asStateFlow()

    fun testRoot(id: String) {
        _rootTest.value = "Running su -c id in the guest…"
        viewModelScope.launch {
            // Drop to the shell user first, then su: proves the setuid su really grants root.
            engine.guestShell(id, "nb-runas 2000 /system/xbin/su -c id")
                .onSuccess { _rootTest.value = it.trim() }
                .onFailure { _rootTest.value = "Failed: " + (it.message ?: "unknown error") }
        }
    }
}
