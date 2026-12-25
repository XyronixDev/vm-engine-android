package app.nestbox

import android.content.Context
import android.os.Build
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Last-crash recorder. Installed in every process (UI and machine services) before
 * anything else, so a host crash while the guest is running leaves a file behind
 * instead of only Android's "keeps stopping" dialog. The next launch shows the
 * reason on the home screen with a Share button.
 */
object CrashLog {
    fun file(context: Context) = File(context.filesDir, "crash/last-crash.txt")

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val f = file(context)
                f.parentFile?.mkdirs()
                val sw = StringWriter()
                error.printStackTrace(PrintWriter(sw))
                val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                f.writeText(
                    "VM Engine crash\n" +
                        "time: $stamp\n" +
                        "process: ${runCatching { android.app.Application.getProcessName() }.getOrNull() ?: "?"}\n" +
                        "thread: ${thread.name}\n" +
                        "device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n" +
                        "error: ${error.javaClass.name}: ${error.message ?: ""}\n\n" +
                        sw.toString().take(12_000),
                )
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Short reason for the home banner, or null when there is no unseen crash. */
    fun summary(context: Context): String? {
        val f = file(context)
        if (!f.isFile) return null
        val lines = runCatching { f.readLines() }.getOrNull() ?: return null
        val time = lines.firstOrNull { it.startsWith("time:") }?.removePrefix("time:")?.trim()
        val error = lines.firstOrNull { it.startsWith("error:") }?.removePrefix("error:")?.trim()
        return listOfNotNull(time, error).joinToString(" · ").ifBlank { "Unknown crash" }
    }

    fun text(context: Context): String =
        runCatching { file(context).readText() }.getOrNull()?.take(12_000) ?: ""

    fun clear(context: Context) {
        runCatching { file(context).delete() }
    }
}
