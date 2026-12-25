package app.nestbox.vm

/** VM Engine catalog: exactly ONE system — Android 13 (LineageOS 20 GAPPS arm64_only, the image this engine was built and tested with). */
object Catalog {
    const val MODERN = "modern"

    data class Mode(val id: String, val name: String, val sub: String)

    sealed interface Source {
        data class File(val url: String, val sha256: String, val bytes: Long) : Source
        data class Waydroid(val system: File, val vendor: File, val overlay: File? = null) : Source {
            val bytes get() = system.bytes + vendor.bytes + (overlay?.bytes ?: 0)
        }
        data object Import : Source
    }

    data class Rom(
        val id: String, val engine: String, val name: String, val tag: String, val short: String,
        val sub: String, val size: String, val source: Source, val gms: Boolean = false,
        val sdk: Int = 33,
        val props: List<String> = emptyList(),
        val remove: List<String> = emptyList(),
        val afterBoot: List<List<String>> = emptyList(),
        val hidden: Boolean = false,
    )
    data class Preset(val id: String, val name: String, val cores: Int, val ramGb: Int, val fps: Int, val sub: String)
    data class Place(val name: String, val coords: String, val lat: Double?, val lng: Double?)
    data class Region(val code: String, val carrier: String, val mcc: String, val tz: String, val locale: String)

    val modes = listOf(
        Mode(MODERN, "Modern", "Wayondroid engine · Android 13 · one machine"),
    )

    // Verified 2026-12-25 from Waydroid OTA JSON (ota.waydro.id system/vendor
    // waydroid_arm64_only): latest GAPPS system 20260927 + same-date MAINLINE vendor.
    // arm64_only: no 32-bit guest code at all, matching the arm64-only tawcroot loader.
    // NestBox's own tested default is this LineageOS 20 GAPPS image (their catalog
    // a13gapps, 1.2 GB); the Android 11 image was never an engine-tested image.
    val roms = listOf(
        // v1.4.0 slim ROM: VANILLA system (733 MB) + core Google overlay
        // (Play Store / GMS / GSF only, extracted from the GAPPS image) +
        // same vendor. Total download is on the card, measured, not guessed.
        Rom(
            "a13slim", MODERN, "Android 13 Slim", "ROOT", "13 Slim",
            "LineageOS 20 slim · Play Store · root (su) · 810 MB + Google core download", "810 MB + core",
            Source.Waydroid(
                Source.File(
                    "$WAYDROID/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-VANILLA-waydroid_arm64_only-system.zip/download",
                    "a7806741ea8ca5be917d0c66b031d97a60abb7a95031ca5b35c40620b6273ccd", 733_009_660,
                ),
                Source.File(
                    "$WAYDROID/vendor/waydroid_arm64_only/lineage-20.0-20260927-MAINLINE-waydroid_arm64_only-vendor.zip/download",
                    "bd502c53ada5019e0fad3beb6feb248ce45c9ea500870f4725e0d12624baef0a", 77_357_342,
                ),
                Source.File(
                    "https://github.com/XyronixDev/vm-engine-android/releases/download/v1.4.0-core/core-gapps-overlay.zip",
                    "", 0,
                ),
            ),
            gms = true, sdk = 33,
        ),
        // ROM zip imported from phone storage (Select System > Import ROM).
        Rom(
            "a13import", MODERN, "Imported ROM", "ROOT", "Imported",
            "Imported from storage · root (su)", "", Source.Import,
            gms = true, sdk = 33, hidden = true,
        ),
        Rom(
            "a13gapps", MODERN, "Android 13", "ROOT", "13 GApps",
            "LineageOS 20 · Play Store · root (su) · 1.25 GB download", "1.25 GB",
            Source.Waydroid(
                Source.File(
                    "$WAYDROID/system/lineage/waydroid_arm64_only/lineage-20.0-20260927-GAPPS-waydroid_arm64_only-system.zip/download",
                    "29bf7d8b0a795f2b6972acc6bebb3607afc357b8d91a5e95310335bda87a728d", 1_176_311_793,
                ),
                Source.File(
                    "$WAYDROID/vendor/waydroid_arm64_only/lineage-20.0-20260927-MAINLINE-waydroid_arm64_only-vendor.zip/download",
                    "bd502c53ada5019e0fad3beb6feb248ce45c9ea500870f4725e0d12624baef0a", 77_357_342,
                ),
            ),
            gms = true, sdk = 33,
        ),
    )

    private const val WAYDROID = "https://sourceforge.net/projects/waydroid/files/images"

    // v1.2.0: Smooth is 30 fps. On phones whose GPU driver fails (DN2101/MT6893
    // phone-proven: vkCreateInstance not found) the guest renders on CPU, and
    // 720x1600@60 was visibly laggy with frame tearing (Ashok video 2026-12-25).
    // 540x1200@30 is ~72% fewer pixels per second. Preset id "balanced" stays so
    // the existing machine picks the new tuning up with no migration.
    // The engine also caps cores/RAM/fps to what the actual phone has.
    val presets = listOf(
        Preset("battery", "Battery", 2, 2, 30, "2 cores · 2 GB cap · 30 fps · pauses when hidden"),
        Preset("balanced", "Smooth", 6, 4, 30, "6 cores · 4 GB cap · 30 fps · smoothest"),
        Preset("perf", "Performance", 8, 6, 60, "8 cores · 6 GB cap · 60 fps · for strong phones"),
        Preset("max", "Max", 8, 6, 90, "8 cores · 6 GB cap · up to 90 fps · runs hot"),
    )

    val resolutions = listOf("540×1200", "720×1600", "900×2000", "1080×2400")

    val places = listOf(
        Place("Real location", "device GPS", null, null),
        Place("Tokyo", "35.6812, 139.7671", 35.6812, 139.7671),
        Place("London", "51.5072, -0.1276", 51.5072, -0.1276),
        Place("New York", "40.7128, -74.0060", 40.7128, -74.0060),
        Place("Dhaka", "23.8103, 90.4125", 23.8103, 90.4125),
    )

    val regions = listOf(
        Region("Off", "Real SIM", "—", "Device", "Device"),
        Region("JP", "NTT docomo", "440 / 10", "Asia/Tokyo", "ja-JP"),
        Region("US", "T-Mobile", "310 / 260", "America/New_York", "en-US"),
        Region("GB", "EE", "234 / 30", "Europe/London", "en-GB"),
        Region("BD", "Grameenphone", "470 / 01", "Asia/Dhaka", "bn-BD"),
    )

    val devices = listOf("Real device", "Xiaomi 14", "Pixel 8", "Galaxy S24")

    data class Identity(val brand: String, val manufacturer: String, val model: String, val device: String, val product: String)

    fun identity(device: String): Identity? = when (device) {
        "Xiaomi 14" -> Identity("Xiaomi", "Xiaomi", "23127PN0CG", "houji", "houji_global")
        "Pixel 8" -> Identity("google", "Google", "Pixel 8", "shiba", "shiba")
        "Galaxy S24" -> Identity("samsung", "samsung", "SM-S921B", "e1s", "e1sxxx")
        else -> null
    }

    fun numeric(r: Region) = r.mcc.filter { it.isDigit() }
    fun country(r: Region) = r.code.lowercase(java.util.Locale.ROOT)

    fun mirrorOf(url: String): String? = null

    fun rom(id: String) = roms.firstOrNull { it.id == id } ?: roms.first()
    fun romsFor(engine: String) = roms.filter { it.engine == engine && !it.hidden }
    fun mode(id: String) = modes.firstOrNull { it.id == id } ?: modes.first()
    fun preset(id: String) = presets.firstOrNull { it.id == id } ?: presets[1]
    fun place(name: String) = places.firstOrNull { it.name == name } ?: places.first()
    fun region(code: String) = regions.firstOrNull { it.code == code } ?: regions.first()
}
