package app.nestbox.vm

/** VM Engine catalog: exactly ONE system — Android 11.0.0 (LineageOS 18.1 GAPPS, Waydroid image). */
object Catalog {
    const val MODERN = "modern"

    data class Mode(val id: String, val name: String, val sub: String)

    sealed interface Source {
        data class File(val url: String, val sha256: String, val bytes: Long) : Source
        data class Waydroid(val system: File, val vendor: File) : Source {
            val bytes get() = system.bytes + vendor.bytes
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
        Mode(MODERN, "Modern", "Wayondroid engine · Android 11 · one machine"),
    )

    // Verified 2026-12-24 from Waydroid OTA JSON (ota.waydro.id) + SourceForge listing:
    // latest/last LineageOS 18.1 arm64 build 20250628. Real size 1.02 GB total (not X8's 401M).
    val roms = listOf(
        Rom(
            "a11gapps", MODERN, "Android 11.0.0", "ROOT", "11 GApps",
            "LineageOS 18.1 · Play Store · root (su) · 1.02 GB download", "1.02 GB",
            Source.Waydroid(
                Source.File(
                    "$WAYDROID/system/lineage/waydroid_arm64/lineage-18.1-20250628-GAPPS-waydroid_arm64-system.zip/download",
                    "7bd5894ffe8a0c20fe6cfdf139d2b0da9ee462ece2b92ede58d67a31725bdc83", 884_683_409,
                ),
                Source.File(
                    "$WAYDROID/vendor/waydroid_arm64/lineage-18.1-20250628-MAINLINE-waydroid_arm64-vendor.zip/download",
                    "e3b81b0c7f86d316350081a5d43622dd5dc2f9e028f10a715422133853ba886c", 133_661_506,
                ),
            ),
            gms = true, sdk = 30,
        ),
    )

    private const val WAYDROID = "https://sourceforge.net/projects/waydroid/files/images"

    // Android 11 guest renders in software (mesa, no ANGLE), so the default "balanced"
    // preset is tuned for smoothness, not headline fps: 6 cores feed the software
    // renderer, a steady 30 fps target avoids the jank of missing a 60 fps deadline,
    // and existing machines (preset id "balanced") pick this up automatically.
    val presets = listOf(
        Preset("battery", "Battery", 2, 2, 30, "2 cores · 2 GB cap · 30 fps · pauses when hidden"),
        Preset("balanced", "Smooth", 6, 4, 30, "6 cores · 4 GB cap · 30 fps · smoothest on software rendering"),
        Preset("perf", "Performance", 6, 4, 60, "6 cores · 4 GB cap · 60 fps · may stutter in software rendering"),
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
