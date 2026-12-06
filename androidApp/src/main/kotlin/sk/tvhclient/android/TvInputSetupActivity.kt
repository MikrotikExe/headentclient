package sk.tvhclient.android

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * M821: the setup activity of the experimental TV input (see [TvInputProbe]) — the TV input
 * framework needs one for an input to count as set up. The device's TV app starts it; it writes
 * the channels to the TV provider and finishes with RESULT_OK. No UI of its own.
 *
 * Declared disabled in the manifest, like the service; enabled only with the setting.
 */
class TvInputSetupActivity : Activity() {

    @Volatile private var done = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(RESULT_CANCELED)
        if (!TvInputPref.get(this) || !TvInputProbe.supported(this)) { finish(); return }
        val app = applicationContext
        val main = Handler(Looper.getMainLooper())
        val started = runCatching {
            Thread({
                val count = runCatching { TvInputProbe.syncBlocking(app) }.getOrNull()
                main.post { finishWith(count) }
            }, "HeadentClient:tvInputSetup").apply { isDaemon = true }.start()
        }.isSuccess
        if (!started) finish()
    }

    private fun finishWith(count: Int?) {
        if (done || isFinishing) return
        done = true
        CrashLogger.report(this, "TvInputProbe", "setup finished, channels: ${count ?: "sync failed"}")
        if (count != null) setResult(RESULT_OK)
        finish()
    }
}
