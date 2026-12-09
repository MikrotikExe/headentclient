package sk.tvhclient.android

import android.content.Context
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash and error diagnostics (M353). Writes both uncaught exceptions and
 * manually reported errors from critical places into a file in the app's
 * internal storage (filesDir/diag/crash.log). The user can view the log and
 * send it by e-mail from Settings → About → Diagnostic log.
 *
 * The file is in the app's private storage and is shared via FileProvider (no
 * storage permissions needed).
 */
object CrashLogger {
    private const val DIR = "diag"
    private const val FILE = "crash.log"
    private const val MAX_BYTES = 256 * 1024   // rotation after 256 kB

    fun logFile(context: Context): File {
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        return File(dir, FILE)
    }

    /** Installs the global uncaught exception handler (called from Application). */
    fun install(context: Context) {
        val appContext = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                write(appContext, "FATAL", "thread=${thread.name}", throwable)
            }
            // hand over to the original handler (system "app crashed" dialog)
            previous?.uncaughtException(thread, throwable)
        }
    }

    /** Manual report of a caught error from a critical place (the app does not crash). */
    fun report(context: Context, where: String, throwable: Throwable) {
        val app = context.applicationContext
        val at = Date()
        async { write(app, "ERROR", where, throwable, at = at) }
    }

    fun report(context: Context, where: String, message: String) {
        val app = context.applicationContext
        val at = Date()
        async { write(app, "WARN", where, null, message, at) }
    }

    /** MXM2: an informational entry (a measurement asked for by the user), not a problem. */
    fun info(context: Context, where: String, message: String) {
        val app = context.applicationContext
        val at = Date()
        async { write(app, "INFO", where, null, message, at) }
    }

    /**
     * M759 (audit S7): reports are written on one background thread — they used to do file I/O on
     * the caller's thread, usually the main one. A fatal crash is still written synchronously
     * ([install]), the process ends right after it.
     */
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "HeadentClient:diagLog").apply { isDaemon = true }
    }

    private fun async(job: () -> Unit) {
        val queued = runCatching { writer.execute { runCatching { job() } } }.isSuccess
        if (!queued) runCatching { job() }
    }

    @Synchronized
    private fun write(
        context: Context, level: String, where: String,
        throwable: Throwable?, message: String? = null, at: Date = Date()
    ) {
        val f = logFile(context)
        if (f.exists() && f.length() > MAX_BYTES) {
            // simple rotation — keep only the header, discard the old content
            runCatching { f.writeText(header(context) + "\n[log rotated]\n") }
        } else if (!f.exists()) {
            runCatching { f.writeText(header(context) + "\n") }
        }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(at)
        noteVersion(context, f, ts)
        val sb = StringBuilder()
        sb.append("\n[$ts] $level @ $where\n")
        message?.let { sb.append("  $it\n") }
        throwable?.let {
            sb.append("  ").append(it.toString()).append("\n")
            it.stackTrace.take(12).forEach { st -> sb.append("    at $st\n") }
            it.cause?.let { c ->
                sb.append("  caused by: ").append(c.toString()).append("\n")
                c.stackTrace.take(6).forEach { st -> sb.append("    at $st\n") }
            }
        }
        runCatching { f.appendText(sb.toString()) }
    }

    /** M836: the version line was looked at in this process (the app cannot be updated while it runs). */
    private var versionNoted = false

    /**
     * M836: the header is written once, when the file is created, so after an update of the app the
     * log went on saying the old version. The first write of a process compares the running version
     * with the last one the file names (the header's "app=" line or the last marker) and, when they
     * differ, appends one marker line. Called from [write] (on the writer thread, M759); the file is
     * at most [MAX_BYTES] + one entry long, it is read once per process.
     */
    private fun noteVersion(context: Context, f: File, ts: String) {
        if (versionNoted) return
        versionNoted = true
        runCatching {
            val v = appVersion(context)
            if (v == "?") return
            val text = f.readText()
            val mark = text.lastIndexOf(UPDATED_MARK)
            val known = if (mark >= 0) text.substring(mark + UPDATED_MARK.length).substringBefore(" ---")
                else text.substringAfter("\napp=", "").substringBefore('\n')
            if (known.trim() != v) f.appendText("\n[$ts] $UPDATED_MARK$v ---\n")
        }
    }

    private const val UPDATED_MARK = "--- updated to "

    private fun appVersion(context: Context): String = runCatching {
        val pi = context.packageManager.getPackageInfo(context.packageName, 0)
        "${pi.versionName} (${if (Build.VERSION.SDK_INT >= 28) pi.longVersionCode else @Suppress("DEPRECATION") pi.versionCode.toLong()})"
    }.getOrDefault("?")

    private fun header(context: Context): String {
        val v = appVersion(context)
        return "HeadentClient diagnostic log\n" +
            "app=$v\n" +
            "device=${Build.MANUFACTURER} ${Build.MODEL}\n" +
            "android=${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "tv=${context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)}"
    }

    fun readText(context: Context): String =
        runCatching { logFile(context).readText() }.getOrDefault("")

    /**
     * MXM2: the log for the screen — its entries newest first, as many whole entries as fit into
     * [maxChars] (the newest one is cut when it alone is longer). An entry starts with "[" at the
     * beginning of a line ("[date time] LEVEL @ where", see [write]); what stands before the first
     * one (the header) counts as the oldest entry.
     */
    fun newestFirst(text: String, maxChars: Int): String {
        val out = StringBuilder()
        var end = text.length
        while (end > 0 && out.length < maxChars) {
            val nl = text.lastIndexOf("\n[", end - 1)
            val start = if (nl < 0) 0 else nl + 1
            val entry = text.substring(start, end).trim()
            if (entry.isNotEmpty()) {
                if (out.isNotEmpty()) {
                    if (out.length + 2 + entry.length > maxChars) break   // only whole older entries
                    out.append("\n\n")
                }
                out.append(entry)
            }
            end = if (nl < 0) 0 else nl
        }
        return if (out.length > maxChars) out.substring(0, maxChars) else out.toString()
    }

    fun clear(context: Context) {
        runCatching { logFile(context).delete() }
    }
}
