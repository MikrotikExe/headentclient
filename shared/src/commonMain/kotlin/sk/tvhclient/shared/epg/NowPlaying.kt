package sk.tvhclient.shared.epg

import sk.tvhclient.shared.model.EpgEvent

/** What a station plays at a moment, from its programme guide (the background radio, M886 / M895). */
object NowPlaying {

    /**
     * The programme running at [nowSec], or null when none does (a gap in the guide). When two
     * programmes cover the moment — a song pushed before the previous one's announced end (M895,
     * issue #54) — the one that started last is what plays. Programmes without a title are skipped.
     */
    fun pick(events: List<EpgEvent>?, nowSec: Long): EpgEvent? =
        events?.filter { it.title.isNotBlank() && it.start <= nowSec && it.stop > nowSec }
            ?.maxByOrNull { it.start }
}
