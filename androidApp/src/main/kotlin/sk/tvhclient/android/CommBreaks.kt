package sk.tvhclient.android

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * M798 (issue #44): commercial breaks of a recording, as Tvheadend knows them from Comskip (the EDL
 * file next to the recording, handed to clients by HTSP getDvrCutpoints).
 *
 * [CommSkipPref] — off / mark the breaks on the seek bar and offer to skip (default) / skip by itself.
 * [CommBreaks] — the breaks of the recording being played (ms from the start of the file) and the
 * break the player currently offers to skip; the seek bar and the offer read them from here.
 * Only over HTSP: the HTTP API has no call for the cut points.
 */
object CommSkipPref {
    private const val PREFS = "app_prefs"
    private const val KEY = "comm_skip"

    const val OFF = "off"
    const val MARK = "mark"
    const val AUTO = "auto"
    val options = listOf(OFF, MARK, AUTO)

    fun get(c: Context): String =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, MARK)?.takeIf { it in options } ?: MARK

    fun set(c: Context, v: String) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, v).apply()
    }
}

object CommBreaks {
    /** The breaks of the recording being played, sorted, in ms from the start of the file. */
    val ranges: MutableState<List<LongRange>> = mutableStateOf(emptyList())
    /** The end (ms) of the break the player offers to skip right now, null = no offer. */
    val offerEnd: MutableState<Long?> = mutableStateOf(null)
    /** Skips to [offerEnd]; set by the player that owns the recording. */
    var onSkip: ((Long) -> Unit)? = null

    /** M829: the player instance that took the breaks over last ([claim]). */
    private var owner: Any? = null

    fun reset() {
        ranges.value = emptyList()
        offerEnd.value = null
        onSkip = null
        owner = null
    }

    /** M829: a starting player empties the breaks and becomes their owner. */
    fun claim(owner: Any) {
        reset()
        this.owner = owner
    }

    /** M829: resets only when [owner] is still the owner — a late onDestroy of an old player keeps the new player's breaks. */
    fun release(owner: Any) {
        if (this.owner === owner) reset()
    }

    /** The offer was taken (OK on the remote, a tap on the pill). Returns false when there was none. */
    fun skipNow(): Boolean {
        val end = offerEnd.value ?: return false
        offerEnd.value = null
        onSkip?.invoke(end)
        return true
    }

    /** Cut points of the server -> breaks worth skipping: commercials and cuts, at least 5 s long. */
    fun fromCutpoints(cuts: List<sk.tvhclient.shared.api.DvrCutpoint>, durationMs: Long): List<LongRange> =
        cuts.asSequence()
            .filter { it.type == sk.tvhclient.shared.api.DvrCutpoint.COMM || it.type == sk.tvhclient.shared.api.DvrCutpoint.CUT }
            .filter { it.endMs - it.startMs >= 5_000L && it.startMs >= 0L }
            .filter { durationMs <= 0L || it.startMs < durationMs }
            .map { it.startMs..(if (durationMs > 0L) it.endMs.coerceAtMost(durationMs) else it.endMs) }
            .sortedBy { it.first }
            .toList()
}

/** The "Skip commercials" offer: bottom right, above the control bar. OK on the remote takes it too. */
@Composable
internal fun CommSkipOffer() {
    if (CommBreaks.offerEnd.value == null) return
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 40.dp, bottom = 190.dp)
                .clip(shape)
                .background(Color(0xE6102A30))
                .border(2.dp, MaterialTheme.colorScheme.primary, shape)
                .clickable { CommBreaks.skipNow() }
                .padding(horizontal = 22.dp, vertical = 12.dp)
        ) {
            Text(
                stringResource(R.string.comm_skip) + "  ›",
                color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp
            )
        }
    }
}
