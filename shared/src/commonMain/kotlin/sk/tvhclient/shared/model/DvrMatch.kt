package sk.tvhclient.shared.model

/**
 * M915 (issue #88): does a recording belong to a programme? An entry made by hand or by a time rule
 * has no event, so the times decide. Any overlap used to be enough: "Record" on a programme then
 * cancelled another recording on the same channel that only touched it.
 */
object DvrMatch {
    /** The common time as a share of the longer of the two; 0 = no overlap. */
    fun share(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Float {
        val common = minOf(aStop, bStop) - maxOf(aStart, bStart)
        val longer = maxOf(aStop - aStart, bStop - bStart)
        return if (common <= 0 || longer <= 0) 0f else common.toFloat() / longer
    }

    /** The recording is of this programme: most of the time is common to both. */
    fun same(aStart: Long, aStop: Long, bStart: Long, bStop: Long): Boolean =
        share(aStart, aStop, bStart, bStop) >= SAME_SHARE

    /**
     * The recording that runs now also takes the programme that runs now: it is of that programme, or
     * goes on to its end (a longer one by hand). Not the previous programme's one still in its padding.
     */
    fun coversRunning(recStart: Long, recStop: Long, start: Long, stop: Long): Boolean =
        same(recStart, recStop, start, stop) || (recStart < stop && recStop >= stop)

    private const val SAME_SHARE = 0.6f
}
