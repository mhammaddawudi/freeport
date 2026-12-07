package io.github.mhammaddawudi.freeport.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import io.github.mhammaddawudi.freeport.BuildConfig
import kotlinx.coroutines.CoroutineExceptionHandler
import java.io.File

/**
 * Keeps one failed background task from taking the whole app down, and
 * keeps a record of anything that still does.
 *
 * A coroutine scope without a handler hands an uncaught exception to the
 * thread, and on Android that ends the process: the app simply vanishes.
 * Older Android versions throw from places newer ones do not (sockets,
 * the connectivity service, package lookups), which is how old phones kept
 * closing the app. Every long-lived scope now carries [handler], which logs
 * the failure instead. What still escapes is written to `crash.txt` by
 * [install] and shown in the Logs tab on the next start, so a report from
 * an affected phone says exactly where it broke.
 */
object CrashGuard {

    private const val FILE = "crash.txt"
    private const val SHOWN_LINES = 25

    /** A handler for a scope that should log a failure and carry on; [then] runs after the log. */
    fun handler(where: String, then: (Throwable) -> Unit = {}): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, error ->
            CoreLog.error("[!] $where: ${describe(error)}")
            runCatching { then(error) }
        }

    /** Records any crash to a file before the system ends the process. */
    fun install(context: Context) {
        val file = File(context.filesDir, FILE)
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { file.writeText(report(thread, error)) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Puts the last crash, if there was one, into the log, once. */
    fun reportLast(context: Context) {
        val file = File(context.filesDir, FILE)
        if (!file.isFile) return
        val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
        runCatching { file.delete() }
        if (lines.isEmpty()) return
        CoreLog.error("[!] Freeport closed unexpectedly last time; send this log to the developer:")
        lines.take(SHOWN_LINES).forEach { CoreLog.error(it) }
    }

    /**
     * A phone with little memory, where the heavy background work (thousands
     * of config knocks, large Xray batches) is cut down so the system does
     * not kill the app to free memory.
     */
    fun isLowEnd(context: Context): Boolean {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val memory = ActivityManager.MemoryInfo().also { runCatching { manager.getMemoryInfo(it) } }
        return manager.isLowRamDevice || memory.totalMem in 1 until LOW_END_BYTES || Build.SUPPORTED_64_BIT_ABIS.isEmpty()
    }

    private const val LOW_END_BYTES = 3L * 1024 * 1024 * 1024

    private fun describe(error: Throwable): String {
        val origin = error.stackTrace.firstOrNull { it.className.startsWith("io.github.mhammaddawudi") }
        return "${error::class.java.simpleName}: ${error.message.orEmpty().take(200)}" +
            (origin?.let { " (${it.fileName}:${it.lineNumber})" } ?: "")
    }

    private fun report(thread: Thread, error: Throwable): String = buildString {
        appendLine("Freeport ${BuildConfig.VERSION_NAME} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL} · ${Build.SUPPORTED_ABIS.firstOrNull()}")
        appendLine("thread ${thread.name}")
        appendLine(error.stackTraceToString())
    }
}
