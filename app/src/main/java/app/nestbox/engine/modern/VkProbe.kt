package app.nestbox.engine.modern

/**
 * App-process half of the Vulkan probe (scripts/vkprobe.c, v1.2.1): dlopens the host
 * Vulkan loader in this process — the context every Vulkan game runs in — and reports
 * whether the global commands and a physical device resolve. The helper spawns the
 * same probe as an executable in kumquat's exec context; comparing the two boot-log
 * lines decides whether the GPU failure is a linker-namespace problem.
 */
object VkProbe {
    private val loaded: Boolean = runCatching { System.loadLibrary("vkprobe_jni") }.isSuccess

    private external fun nativeProbe(): String

    /** Summary line for the boot log; detail lines stay in the saved logs. */
    fun summaryLine(): String {
        if (!loaded) return "[vmengine] vkprobe app: probe library missing in this build"
        return runCatching { nativeProbe() }.getOrElse { "[vmengine] vkprobe app: probe crashed (${it.javaClass.simpleName})" }
            .lineSequence().firstOrNull { it.startsWith("[vmengine] vkprobe app:") }
            ?: "[vmengine] vkprobe app: no result"
    }

    /** Full probe output (summary + detail) for collectLogs. */
    fun fullText(): String {
        if (!loaded) return "[vmengine] vkprobe app: probe library missing in this build"
        return runCatching { nativeProbe() }.getOrElse { "[vmengine] vkprobe app: probe crashed (${it.javaClass.simpleName})" }
    }
}
