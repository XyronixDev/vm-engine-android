package app.nestbox.engine.modern

/**
 * Vulkan probe reporting (v1.3.0): the app-process JNI probe was removed — loading
 * native code / dlopening the Vulkan loader inside the UI process is a crash
 * candidate and must never block the app from opening. The probe now runs only
 * as a separate executable in the helper's exec context (scripts/vkprobe.c),
 * whose output lands in the boot log. These functions never load native code.
 */
object VkProbe {
    fun summaryLine(): String =
        "[vmengine] vkprobe app: skipped in UI process (exec probe runs in helper)"

    fun fullText(): String = summaryLine()
}
