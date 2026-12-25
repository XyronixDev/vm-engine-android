package app.nestbox.engine.modern

import android.system.Os
import app.nestbox.bridge.SharedFolder
import app.nestbox.bridge.Spoof
import app.nestbox.vm.VmConfig
import java.io.File

/**
 * Nestbox's own system properties for a Modern (Android 13) guest, kept in a marked block at the
 * end of the guest's /product/etc/build.prop. The product partition loads last and Wayondroid's
 * prep step does not rewrite it, so the block survives boots and wins over earlier values.
 */
object GuestProps {
    private const val BEGIN = "# nestbox-begin"
    private const val END = "# nestbox-end"

    /** Android Go mode plus smaller app heaps and lighter app compilation. */
    private val LOW_MEMORY = listOf(
        "ro.config.low_ram=true",
        "dalvik.vm.heapstartsize=4m",
        "dalvik.vm.heapgrowthlimit=128m",
        "dalvik.vm.heapsize=256m",
        "dalvik.vm.heapminfree=512k",
        "dalvik.vm.heapmaxfree=8m",
        "dalvik.vm.dex2oat-threads=2",
        "dalvik.vm.boot-dex2oat-threads=2",
        "dalvik.vm.dex2oat-Xmx=256m",
        "ro.config.max_starting_bg=2",
    )

    /** v1.5.2 graphics: HWUI on Skia GL (mesa), blur off at SurfaceFlinger level.
     *  Prevents skewed dialog layers on software rendering. */
    private val GRAPHICS = listOf(
        "debug.hwui.renderer=skiagl",
        // Partial invalidation on mesa/llvmpipe shears dialog/overlay layers
        // (every dialog + text field corrupt, user update 2026-12-25 21:29).
        // Full redraws cost some smoothness but dialogs render clean.
        "debug.hwui.disable_partial_updates=true",
        "persist.sys.sf.disable_blur=true",
        "ro.surface_flinger.supports_background_blur=0",
    )

    /** Run in the guest once it has booted (ActivityManager reads these live). */
    val RUNTIME_COMMANDS = listOf(
        listOf("device_config", "put", "activity_manager", "max_cached_processes", "8"),
        listOf("device_config", "put", "activity_manager", "max_phantom_processes", "2147483647"),
    )

    /** Low memory mode off: device_config keeps values across boots, so the cached-app cap is dropped. */
    val RUNTIME_COMMANDS_FULL = listOf(
        listOf("device_config", "delete", "activity_manager", "max_cached_processes"),
        listOf("device_config", "put", "activity_manager", "max_phantom_processes", "2147483647"),
    )

    /**
     * Run once per machine after its first boot, so later changes in the guest stick:
     * animations at half speed, apps a container has no use for disabled (not deleted, so
     * Settings > Apps can enable them again), and one compile pass so apps stop starting
     * interpreted. The compile job runs in the background for a few minutes.
     */
    const val TUNED_VERSION = "5"
    val FIRST_BOOT_SHELL: String = (
        // Software rendering: window/transition animations off (less to draw, feels
        // instant), in-app animator at half speed.
        listOf(
            // v1.5.2: scale 0 left dialog window transforms stuck mid-animation on
            // mesa software rendering (skewed/sheared dialog, user video 2026-12-25).
            // Half speed keeps dialogs correct and still feels fast.
            "settings put global window_animation_scale 0.5",
            "settings put global transition_animation_scale 0.5",
            "settings put global animator_duration_scale 0.5",
            "settings put global device_name 'VM Engine'",
            "settings put secure bluetooth_name 'VM Engine'",
            // Background blur is expensive on CPU rendering.
            "settings put global disable_window_blurs 1",
            "setprop persist.sys.sf.disable_blur true",
        ) +
            listOf(
                "org.lineageos.updater", "org.lineageos.recorder", "org.lineageos.etar", "org.lineageos.eleven",
                "org.lineageos.aperture", "com.android.egg", "com.android.traceur", "com.android.dreams.basic",
                "com.android.dreams.phototable", "com.android.wallpaper.livepicker", "com.android.bips",
                "com.android.bookmarkprovider", "com.android.emergency",
                // v1.3.2 debloat (user order: only system + Play Store + Settings
                // + Via + Root Checker). Reversible pm disable-user; user-installed
                // apps are never touched. Kept: launcher, SystemUI, Settings,
                // DocumentsUI (file picker), package installer, telephony/contacts/
                // dialer, clock, calculator, camera provider, GMS/GSF/Vending.
                "org.lineageos.jelly", "org.lineageos.twelve", "com.android.gallery3d",
                "com.android.calendar", "com.android.email", "com.android.messaging",
                "com.android.music", "com.android.quicksearchbox",
                "com.google.android.youtube", "com.google.android.gm",
                "com.google.android.apps.maps", "com.google.android.apps.photos",
                "com.google.android.apps.docs", "com.google.android.apps.tachyon",
                "com.google.android.apps.wellbeing", "com.google.android.apps.youtube.music",
                "com.google.android.videos", "com.google.android.apps.magazines",
                "com.google.android.apps.books", "com.google.android.apps.podcasts",
                "com.google.android.apps.subscriptions.red", "com.google.android.apps.turbo",
                "com.google.android.apps.restore", "com.google.android.apps.googleassistant",
                "com.google.android.apps.messaging", "com.google.android.apps.nbu.files",
                "com.google.android.apps.recorder", "com.google.android.apps.wallpaper",
                "com.google.android.apps.bard", "com.google.android.apps.gemini",
            ).map { "pm disable-user --user 0 $it >/dev/null 2>&1" } +
            // Heavy GMS background components that Play Store does not need:
            // ads + measurement + feedback. Core GMS/GSF/Vending stay enabled,
            // so Play Store and Google sign-in keep working. Reversible with
            // pm enable. Packages absent from the image fail silently.
            listOf(
                "com.google.android.gms/com.google.android.gms.ads.AdActivity",
                "com.google.android.gms/com.google.android.gms.ads.identifier.service.AdvertisingIdService",
                "com.google.android.gms/com.google.android.gms.measurement.service.MeasurementBrokerService",
                "com.google.android.feedback",
                "com.google.android.setupwizard",
            ).map { "pm disable $it >/dev/null 2>&1" } +
            "(sleep 120; cmd package bg-dexopt-job) </dev/null >/dev/null 2>&1 &"
        ).joinToString("; ")

    fun release(sdk: Int) = when (sdk) { 29 -> "10"; 30 -> "11"; 31, 32 -> "12"; 33 -> "13"; 34 -> "14"; 35 -> "15"; 36 -> "16"; else -> "17" }

    /**
     * The machine's overlay, applied before every boot (the first one included) by NestBox's build
     * of the rootless helper (scripts/patch_helper.py):
     * - nestbox.prop: system properties (low memory mode, the ROM's tuning, spoofing)
     * - nestbox.remove: guest paths to delete (bloat apps; su when root is off)
     * - nestbox.files/: files copied into the guest with their modes (su, nb-runas)
     * - nestbox.shared: the phone folder mounted at the guest's /sdcard/Host
     */
    fun writeOverlay(
        guest: File, rom: app.nestbox.vm.Catalog.Rom, lowMemory: Boolean, vm: VmConfig, libDir: String,
        assets: android.content.res.AssetManager, overlayDir: File? = null,
    ) {
        guest.mkdirs()
        val props = (if (lowMemory) LOW_MEMORY else emptyList()) + rom.props + GRAPHICS + Spoof.bootProps(vm.spoof)
        File(guest, "nestbox.prop").writeText(props.joinToString(NL, postfix = NL))
        val remove = rom.remove + (if (vm.root) emptyList() else listOf(SU))
        File(guest, "nestbox.remove").writeText(remove.joinToString(NL, postfix = NL))
        // Left by the removed Android 10 port
        File(guest, "nestbox.compat-q").delete()

        val files = File(guest, "nestbox.files")
        files.deleteRecursively()
        // assets/guest/<rom id>/ mirrors the guest: files a ROM needs on top of its images
        if (assets.list("guest/${rom.id}").orEmpty().isNotEmpty()) copyAssetTree(assets, "guest/${rom.id}", files)
        // Slim ROM core Google overlay (downloaded, SHA-verified, extracted by
        // RomStore): mirrors the guest tree, e.g. product/priv-app/Phonesky.
        if (overlayDir != null && overlayDir.isDirectory) copyTree(overlayDir, files)
        val nbsu = File(libDir, "libnbsu.so")
        if (nbsu.isFile) {
            // nb-runas lets NestBox's own root commands run as another user (location as shell).
            install(nbsu, File(files, "system/bin/nb-runas"), 0b111_101_101)          // 0755
            // tawcroot honours the setuid bit: su makes its caller root inside the guest only.
            if (vm.root) install(nbsu, File(files, SU.removePrefix("/")), 0b100_111_101_101) // 04755
        }

        val shared = File(guest, "nestbox.shared")
        if (vm.shared) {
            val host = SharedFolder.hostDir()
            if (host.isDirectory || host.mkdirs()) shared.writeText(host.absolutePath + NL) else shared.delete()
        } else shared.delete()
    }

    private const val SU = "/system/xbin/su"
    private const val NL = "\n"

    /** Copies a downloaded overlay tree into [dst]; bin/ files 0755, others 0644. */
    private fun copyTree(src: File, dst: File) {
        src.walkTopDown().forEach { f ->
            if (f.isFile && f.name != ".done") {
                val out = File(dst, f.relativeTo(src).path)
                out.parentFile?.mkdirs()
                f.copyTo(out, overwrite = true)
                Os.chmod(out.path, if ("/bin/" in out.path) 0b111_101_101 else 0b110_100_100)
            }
        }
    }

    /** Copies an asset folder into [dst]; files under a bin/ folder get 0755, others 0644. */
    private fun copyAssetTree(assets: android.content.res.AssetManager, path: String, dst: File) {
        val children = assets.list(path).orEmpty()
        if (children.isEmpty()) {
            dst.parentFile?.mkdirs()
            assets.open(path).use { i -> dst.outputStream().use { i.copyTo(it) } }
            Os.chmod(dst.path, if ("/bin/" in path) 0b111_101_101 else 0b110_100_100)
            return
        }
        for (c in children) copyAssetTree(assets, "$path/$c", File(dst, c))
    }

    private fun install(src: File, dst: File, mode: Int) {
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
        Os.chmod(dst.path, mode)
    }

    /** Writes or removes the block. Returns false when the rootfs is not extracted yet. */
    fun apply(rootfs: File, lowMemory: Boolean): Boolean {
        if (!File(rootfs, "system/bin/init").exists()) return false
        val prop = resolve(rootfs, "/product/etc/build.prop") ?: return false
        val old = if (prop.isFile) prop.readText() else ""
        val kept = old.replace(Regex("(?s)\\n?$BEGIN.*?$END\\n?"), "\n").trimEnd()
        val block = if (lowMemory) "\n$BEGIN\n" + LOW_MEMORY.joinToString("\n") + "\n$END\n" else "\n"
        val text = kept + block
        if (text != old) {
            prop.parentFile?.mkdirs()
            prop.writeText(text)
        }
        return true
    }

    /** Resolves a guest path inside [rootfs], following guest symlinks (e.g. /product → /system/product). */
    private fun resolve(rootfs: File, guestPath: String, depth: Int = 0): File? {
        if (depth > 8) return null
        var cur = rootfs
        val parts = guestPath.trim('/').split('/')
        for ((i, part) in parts.withIndex()) {
            val next = File(cur, part)
            val target = runCatching { Os.readlink(next.path) }.getOrNull()
            if (target != null) {
                val rest = parts.drop(i + 1).joinToString("/")
                val guestTarget = if (target.startsWith("/")) target
                else "/" + cur.relativeTo(rootfs).path.replace('\\', '/') + "/" + target
                return resolve(rootfs, "$guestTarget/$rest".replace("//", "/"), depth + 1)
            }
            cur = next
        }
        return cur
    }
}
