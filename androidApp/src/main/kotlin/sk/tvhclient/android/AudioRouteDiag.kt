package sk.tvhclient.android

import android.content.Context
import android.media.AudioManager
import android.provider.Settings

/**
 * M877: one diagnostic entry about where the sound goes — the output devices with the formats they
 * accept, the system's surround format mode and the output delay the system reports. A report from
 * the field (12 Dec 2026): on a TV box with a soundbar the sound stayed behind the picture until the
 * system setting was switched from the automatic format choice to the direct one, while the app
 * already sent PCM. The box then processes the sound once more and the delay of that step is not
 * visible to the player. Nothing is changed here; the entry only says what a device reports, so a
 * correction can be built on measured values. Written once per player and again when it changes.
 */
internal object AudioRouteDiag {
    private var last: String? = null

    fun log(ctx: Context, engine: String) {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString("; ") { d ->
                val enc = d.encodings.filter { it != 0 }.joinToString(",") { encodingName(it) }
                val ch = d.channelCounts.maxOrNull() ?: 0
                typeName(d.type) + (if (ch > 0) " ${ch}ch" else "") + (if (enc.isNotEmpty()) " [$enc]" else "")
            }
            val surround = runCatching {
                Settings.Global.getInt(ctx.contentResolver, "encoded_surround_output", -1)
            }.getOrDefault(-1)
            // the same hidden call other players use to learn the delay of the output path
            val latency = runCatching {
                AudioManager::class.java.getMethod("getOutputLatency", Int::class.javaPrimitiveType)
                    .invoke(am, AudioManager.STREAM_MUSIC) as? Int
            }.getOrNull()
            // M878: the reported latency wanders by a few ms from one start to the next — it is not
            // part of what makes an entry new (measured on the box: one entry per recording opened)
            val route = "engine=$engine, app output=${AudioOutputPref.get(ctx)}/${AudioModulePref.get(ctx)}, " +
                "system surround mode=${surroundName(surround)}, outputs: ${outs.ifEmpty { "none" }}"
            if (route == last) return
            last = route
            CrashLogger.info(ctx, "AudioRoute", "$route, reported output latency=${latency?.let { "$it ms" } ?: "unknown"}")
        }
    }

    private fun surroundName(v: Int): String = when (v) {
        0 -> "auto"
        1 -> "never"
        2 -> "always"
        3 -> "manual"
        -1 -> "unknown"
        else -> v.toString()
    }

    private fun typeName(t: Int): String = when (t) {
        1 -> "earpiece"
        2 -> "speaker"
        3 -> "wired headset"
        4 -> "wired headphones"
        5 -> "line analog"
        6 -> "line digital"
        7 -> "bluetooth sco"
        8 -> "bluetooth a2dp"
        9 -> "hdmi"
        10 -> "hdmi arc"
        11 -> "usb device"
        12 -> "usb accessory"
        13 -> "dock"
        19 -> "aux line"
        22 -> "usb headset"
        24 -> "speaker safe"
        26 -> "ble headset"
        27 -> "ble speaker"
        29 -> "hdmi earc"
        else -> "type $t"
    }

    private fun encodingName(e: Int): String = when (e) {
        2 -> "pcm16"
        3 -> "pcm8"
        4 -> "pcm float"
        5 -> "ac3"
        6 -> "eac3"
        7 -> "dts"
        8 -> "dts-hd"
        10 -> "aac-lc"
        13 -> "iec61937"
        14 -> "truehd"
        17 -> "ac4"
        18 -> "eac3-joc"
        19 -> "dolby mat"
        21 -> "pcm24"
        22 -> "pcm32"
        else -> "enc $e"
    }
}
