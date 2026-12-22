package sk.tvhclient.android

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import sk.tvhclient.shared.storage.initSecureStorage

class TvhApplication : Application() {
    // Screen wake-up -> if enabled in the settings, open the app.
    // Works only if the box does not kill the process during sleep (hence "may not work everywhere").
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            val a = intent?.action ?: return
            if (a == Intent.ACTION_SCREEN_OFF) {
                WakeTracker.lastScreenOffAt = android.os.SystemClock.elapsedRealtime()   // M540
                ConnSlotGuard.onScreenOff()   // MXC3: standby = no connection on the server
                return
            }
            // MXC3: the TV screensaver (dream) counts as standby; its end as the screen coming on
            if (a == Intent.ACTION_DREAMING_STARTED) { ConnSlotGuard.onScreenOff(); return }
            if (a == Intent.ACTION_DREAMING_STOPPED) { ConnSlotGuard.onScreenOn(); return }
            if (a != Intent.ACTION_SCREEN_ON && a != Intent.ACTION_USER_PRESENT) return
            ConnSlotGuard.onScreenOn()   // MXC3
            if (!AutostartPref.isWakeEnabled(context)) return
            // M535: just bring a running task to the front (do not tear the player down), otherwise start
            AutostartLaunch.bringToFrontOrStart(context)
            // M716: the box can open its home screen a moment after waking — then once more
            wakeRetry.removeCallbacksAndMessages(null)
            wakeRetry.postDelayed({
                if (resumedActivities == 0 && AutostartPref.isWakeEnabled(context)) {
                    AutostartLaunch.bringToFrontOrStart(context)
                }
            }, 4000)
        }
    }

    private val wakeRetry = android.os.Handler(android.os.Looper.getMainLooper())
    /** M716: activities of the app currently resumed (0 = the app is not in front). M720: AppForeground. */
    private var resumedActivities: Int
        get() = AppForeground.resumedActivities
        set(v) { AppForeground.resumedActivities = v }

    // Change of the system 12/24 hour setting (M423-fix). Android reports it
    // via ACTION_TIME_CHANGED — the system TextClock handles it the same way.
    private val timeFormatReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_TIME_CHANGED) return
            ClockPref.onSystemFormatChanged(context)
        }
    }

    /**
     * M761 (audit S6): running low on memory (or the app went to the background and the system
     * wants memory back) — drop the decoded picons instead of letting the system kill the process.
     * Not on UI_HIDDEN alone: the player may be in picture-in-picture.
     */
    @Suppress("DEPRECATION")   // the trim levels are deprecated since API 34, still delivered
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_RUNNING_LOW || level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_BACKGROUND) {
            PiconImageLoader.trimMemory()
        }
        // MXM5: the app is in the background and the system is collecting memory from such
        // processes (this level is not sent while a stream, picture-in-picture or the radio keeps
        // the process in use) — the big in-memory copies that the disk also holds are let go
        if (level >= TRIM_MEMORY_BACKGROUND) {
            MemoryPressure.backgroundTrims.value = MemoryPressure.backgroundTrims.value + 1
        }
    }

    override fun onCreate() {
        super.onCreate()
        runCatching { DownloadStore.init(this) }   // M802: downloaded recordings (and the proxy that serves them)
        // M440: version into the unified client identity (User-Agent, HTSP clientname)
        sk.tvhclient.shared.ClientIdent.version =
            runCatching { packageManager.getPackageInfo(packageName, 0).versionName }
                .getOrNull() ?: "?"
        // M511: language preference for the EPG — Tvheadend uses it to pick the language
        // variant of an event (OTA vs XMLTV). Without it we get the server default.
        runCatching {
            val loc = java.util.Locale.getDefault()
            val l2 = loc.language.lowercase()
            if (l2.isNotBlank()) {
                // RFC 2616 list: own language, English as the fallback
                sk.tvhclient.shared.ClientIdent.lang2 = if (l2 == "en") "en" else "$l2,en"
                sk.tvhclient.shared.ClientIdent.lang3 = loc.isO3Language.lowercase()
            }
        }
        CrashLogger.install(this)   // crash diagnostics (M353)
        // M692: connection-limit refusals into the diagnostic log (HtspData throttles it to 1 per 5 min)
        sk.tvhclient.shared.htsp.HtspData.onConnLimit = { msg -> CrashLogger.report(this, "HTSP.connlimit", msg) }
        ConnSlotGuard.install(this)   // MXC2 / MXC3: the account's connection slot (diagnostic tag ConnSlot)
        // M697: the HTSP grid asks for the range chosen in the Settings (was a fixed 3 days / 80 events)
        sk.tvhclient.shared.htsp.HtspData.epgDaysForward = EpgRangePref.daysForward(this)
        initSecureStorage(this)
        // M688: open the encrypted storage on a background thread right at process start.
        // Its first use (MainActivity.onCreate -> Tvh.store) creates the Keystore master key and
        // the Tink keysets — Binder calls into the keystore daemon that take seconds on slow
        // boxes shortly after boot, and on the main thread that ended in an ANR (Play vitals
        // 1.0.6: SecureSettings.buildEncrypted, "Input dispatching timed out"). Tvh.store is a
        // synchronized lazy, so the activity either gets it ready or waits for this same
        // initialization — never worse than before. Failures are left to the regular first
        // access (M512 recovery included), which rethrows exactly as it did until now.
        Thread({
            runCatching { sk.tvhclient.shared.Tvh.store.list() }
            // M822: the background refresh of the TV home row — (re)schedule it while the option is
            // on, cancel it when the row or the server is gone. Here, because it reads the server
            // store, which must not be opened on the main thread (above).
            runCatching { if (TvHomeRefreshPref.get(this)) TvHomeRefresh.sync(this) }
        }, "HeadentClient:storeWarmup").apply { isDaemon = true }.start()
        // M743 (Play vitals 1.0.6: ANR in PlayerActivity.createPlayer / libvlc init): the first
        // `LibVLC(...)` loads the native libraries (libvlc.so is tens of MB) on the main thread.
        // Loading them here on a background thread takes that part off the player start; loading a
        // library that is already loaded is a no-op, and any failure is left to libVLC's own load.
        Thread({
            for (lib in arrayOf("c++_shared", "vlc", "vlcjni")) {
                if (runCatching { System.loadLibrary(lib) }.isFailure) break
            }
        }, "HeadentClient:vlcPreload").apply { isDaemon = true }.start()
        ClockPref.apply(this)       // clock format into the shared module (M423)
        // Since Android 8 SCREEN_ON cannot be registered in the manifest — only at runtime.
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)   // M540: when the box went to sleep (the player swaps the audio output)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_DREAMING_STARTED)   // MXC3
            addAction(Intent.ACTION_DREAMING_STOPPED)   // MXC3
        }
        runCatching { registerReceiver(screenOnReceiver, filter) }
        // M716: the app in front -> (re)start WakeKeeperService when "start on wake" is on; a
        // foreground service may only be started from the foreground, so this is the place
        registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: android.app.Activity) {
                resumedActivities++
                WakeKeeperService.ensure(a)
                runCatching { DownloadStore.kick(a) }   // M903 (issue #70)
            }
            override fun onActivityPaused(a: android.app.Activity) { if (resumedActivities > 0) resumedActivities-- }
            // MXC3: a deep link / shortcut creates its activity — its loaders (started in onCreate) may connect
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) { ConnSlotGuard.onActivityStarted() }
            override fun onActivityStarted(a: android.app.Activity) {
                AppForeground.startedActivities++   // M822
                ConnSlotGuard.onActivityStarted()   // MXC3
            }
            override fun onActivityStopped(a: android.app.Activity) {
                if (AppForeground.startedActivities > 0) AppForeground.startedActivities--   // M822
                ConnSlotGuard.onActivityStopped(AppForeground.startedActivities)   // MXC3
            }
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
        runCatching {
            registerReceiver(timeFormatReceiver, IntentFilter(Intent.ACTION_TIME_CHANGED))
        }
    }
}

/**
 * MXM5: counts the system's requests for memory while the app is in the background
 * (TvhApplication.onTrimMemory, level TRIM_MEMORY_BACKGROUND and above). Holders that can read their
 * data back from disk collect it and let the data go (EpgGridViewModel).
 */
object MemoryPressure {
    val backgroundTrims = kotlinx.coroutines.flow.MutableStateFlow(0)
}

/** M720: is any activity of the app resumed? (the EPG feeds wake a connection only in front) */
object AppForeground {
    @Volatile var resumedActivities = 0
    val isForeground: Boolean get() = resumedActivities > 0
    /** M822: activities started and not yet stopped — also counts a visible but not resumed one
     *  (picture-in-picture, a dialog of another app over it); the background refresh keeps away. */
    @Volatile var startedActivities = 0
}

/**
 * M540: the time the screen last went off (standby). PlayerActivity uses it
 * in onStart to tell a return from the background after standby (after which AudioTrack is
 * dead on Amlogic -> straight to a new player, without waiting for the watchdog) from an ordinary
 * return (TV guide, PiP, another app).
 */
object WakeTracker {
    @Volatile var lastScreenOffAt = 0L
    /** Did the screen go off since (or just before) the given time? */
    fun screenWentOffSince(sinceElapsed: Long): Boolean =
        lastScreenOffAt > 0L && lastScreenOffAt >= sinceElapsed - 3000L
}
