package sk.tvhclient.android

import android.content.Context
import android.os.Debug
import android.util.Log
import java.io.File
import java.util.Locale

/**
 * MXS3: the memory tool of the diagnostics (Settings → Advanced → Diagnostics). Asks for a garbage
 * collection, then measures the Java heap, the native heap, the PSS of the process and its threads.
 * The result goes to the screen, to the diagnostic log and to logcat (`adb logcat -d -s MemStat`).
 */
object MemStat {
    const val TAG = "MemStat"

    /** Blocking (GC pauses, /proc reads) — call it off the main thread. Returns the text to show. */
    fun measure(context: Context): String {
        val rt = Runtime.getRuntime()
        for (i in 0 until 2) {
            System.gc()
            rt.gc()
            runCatching { @Suppress("DEPRECATION") System.runFinalization() }
            runCatching { Thread.sleep(300) }
        }
        val heapUsed = rt.totalMemory() - rt.freeMemory()
        val heapMax = rt.maxMemory()
        val nativeAlloc = Debug.getNativeHeapAllocatedSize()
        val mi = Debug.MemoryInfo()
        val pssOk = runCatching { Debug.getMemoryInfo(mi) }.isSuccess
        val pssKb = if (pssOk) mi.totalPss.toLong() else -1L
        fun statKb(key: String): Long = runCatching { mi.getMemoryStat(key)?.trim()?.toLong() }.getOrNull() ?: -1L
        val gfxKb = if (pssOk) statKb("summary.graphics") else -1L
        val javaKb = if (pssOk) statKb("summary.java-heap") else -1L
        val nativeKb = if (pssOk) statKb("summary.native-heap") else -1L

        val javaThreads = runCatching { Thread.getAllStackTraces().size }.getOrDefault(-1)
        val taskDir = File("/proc/self/task")
        val tids: Array<String> = runCatching { taskDir.list() }.getOrNull() ?: emptyArray()
        val groups = HashMap<String, Int>()
        for (tid in tids) {
            val name = runCatching { File(File(taskDir, tid), "comm").readText().trim() }.getOrNull() ?: continue
            val key = groupName(name)
            groups[key] = (groups[key] ?: 0) + 1
        }
        val top = groups.entries.sortedByDescending { it.value }.take(12)
            .joinToString(", ") { it.key + " ×" + it.value }

        val parts = listOf(
            "Java heap: " + mb(heapUsed) + " / " + mb(heapMax) + " MB",
            "Native heap: " + mb(nativeAlloc) + " MB",
            "PSS: " + kbMb(pssKb) + " MB (graphics " + kbMb(gfxKb) + ", java " + kbMb(javaKb) +
                ", native " + kbMb(nativeKb) + ")",
            "Threads: java " + javaThreads + ", native " + tids.size,
            "Thread groups: " + top
        )
        val line = parts.joinToString(" | ")
        runCatching { Log.i(TAG, line) }
        CrashLogger.report(context, TAG, line)
        return parts.joinToString("\n")
    }

    /** A thread name without its number: "pool-3-thread-1" -> "pool", "binder:1234_2" -> "binder". */
    private fun groupName(name: String): String {
        val cut = name.indexOfFirst { it.isDigit() }
        val head = (if (cut >= 0) name.substring(0, cut) else name).trimEnd(' ', '-', '_', ':', '#', '.')
        return if (head.isEmpty()) name else head
    }

    private fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / 1048576.0)

    private fun kbMb(kb: Long): String = if (kb < 0) "?" else String.format(Locale.US, "%.1f", kb / 1024.0)
}
