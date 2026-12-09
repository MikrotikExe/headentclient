package sk.tvhclient.android

import android.content.Context
import android.os.Debug
import android.os.SystemClock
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

    /**
     * MXM1: a big in-memory holder (the archive, the guide, the now/next map) that tells its size
     * in the measurement — so a heap that stays high after a server switch shows WHAT holds it.
     */
    interface Holder {
        fun memLine(): String
    }

    // weakly referenced: the measurement must never keep a ViewModel (and its data) alive
    private val holders = ArrayList<java.lang.ref.WeakReference<Holder>>()

    fun register(h: Holder) {
        synchronized(holders) {
            holders.removeAll { it.get() == null }
            holders.add(java.lang.ref.WeakReference(h))
        }
    }

    /** MXM1: the number of programmes in an EPG map (channel -> list), for the holders' lines. */
    fun events(m: Map<String, List<*>>): Int {
        var n = 0
        for (l in m.values) n += l.size
        return n
    }

    /** MXM1: what the big holders keep right now (HTSP snapshots, live windows, the ViewModels). */
    private fun dataLine(): String {
        val names = HashMap<String, String>()
        runCatching {
            if (sk.tvhclient.shared.Tvh.isStoreReady) {
                for (sv in sk.tvhclient.shared.Tvh.store.list()) names[sv.id] = sv.name.ifBlank { sv.id.take(4) }
            }
        }
        val out = ArrayList<String>()
        runCatching { out.add(sk.tvhclient.shared.htsp.HtspData.memSummary()) }
        runCatching { out.add(sk.tvhclient.shared.epg.LiveEpg.memSummary(names)) }
        val live = synchronized(holders) { holders.mapNotNull { it.get() } }
        for (h in live) runCatching { out.add(h.memLine()) }
        return out.joinToString("; ")
    }

    /** Blocking (GC pauses, /proc reads) — call it off the main thread. Returns the text to show. */
    fun measure(context: Context): String {
        val t0 = SystemClock.elapsedRealtime()
        val rt = Runtime.getRuntime()
        // MXM2: two passes with 150 ms each. System.runFinalization() is gone: it blocks until the
        // whole finalizer queue has run (seconds after a GC that freed a player or HTTP clients);
        // the finalizer thread runs during the pause anyway and the second pass collects what it freed.
        for (i in 0 until 2) {
            System.gc()
            rt.gc()
            runCatching { Thread.sleep(150) }
        }
        val heapUsed = rt.totalMemory() - rt.freeMemory()
        val heapMax = rt.maxMemory()
        val nativeAlloc = Debug.getNativeHeapAllocatedSize()
        val t1 = SystemClock.elapsedRealtime()
        // MXM2: Debug.getMemoryInfo walks every mapping of the process (/proc/self/smaps, seconds on
        // a box); the total PSS comes from the kernel's summary (smaps_rollup) in milliseconds. The
        // graphics / java / native split of the PSS is left out (both heaps are measured above).
        val pssKb = runCatching { Debug.getPss() }.getOrDefault(-1L)
        val t2 = SystemClock.elapsedRealtime()

        val javaThreads = javaThreadCount()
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

        val data = dataLine()
        val t3 = SystemClock.elapsedRealtime()
        val parts = listOf(
            "Java heap: " + mb(heapUsed) + " / " + mb(heapMax) + " MB",
            "Native heap: " + mb(nativeAlloc) + " MB",
            "PSS: " + kbMb(pssKb) + " MB",
            "Threads: java " + javaThreads + ", native " + tids.size,
            "Thread groups: " + top,
            "Data: " + data,
            "Took: " + (t3 - t0) + " ms (GC " + (t1 - t0) + ", PSS " + (t2 - t1) + ")"
        )
        val line = parts.joinToString(" | ")
        runCatching { Log.i(TAG, line) }
        CrashLogger.info(context, TAG, line)   // MXM2: not a warning
        return parts.joinToString("\n")
    }

    /**
     * MXM2: the number of Java threads without Thread.getAllStackTraces(), which stops every thread
     * and walks its stack only to count them.
     */
    private fun javaThreadCount(): Int = runCatching {
        var g: ThreadGroup = Thread.currentThread().threadGroup ?: return@runCatching -1
        while (true) {
            val parent = g.parent ?: break
            g = parent
        }
        var arr = arrayOfNulls<Thread>(g.activeCount() + 16)
        var n = g.enumerate(arr, true)
        while (n >= arr.size) {
            arr = arrayOfNulls(arr.size * 2)
            n = g.enumerate(arr, true)
        }
        n
    }.getOrDefault(-1)

    /** A thread name without its number: "pool-3-thread-1" -> "pool", "binder:1234_2" -> "binder". */
    private fun groupName(name: String): String {
        val cut = name.indexOfFirst { it.isDigit() }
        val head = (if (cut >= 0) name.substring(0, cut) else name).trimEnd(' ', '-', '_', ':', '#', '.')
        return if (head.isEmpty()) name else head
    }

    private fun mb(bytes: Long): String = String.format(Locale.US, "%.1f", bytes / 1048576.0)

    private fun kbMb(kb: Long): String = if (kb < 0) "?" else String.format(Locale.US, "%.1f", kb / 1024.0)
}
