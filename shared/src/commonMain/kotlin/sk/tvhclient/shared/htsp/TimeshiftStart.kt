package sk.tvhclient.shared.htsp

/**
 * Whether a live HTSP subscription asks for timeshift (issues #101, #120). Normally that is known
 * before the stream is opened. When the server could not be asked then, the stream's own connection
 * tells: its `hello` lists what the server can do, before the subscription is made.
 */
object TimeshiftStart {
    /** The timeshift buffer the app asks for (s). */
    const val PERIOD_SEC = 3600

    /**
     * The answer from the open connection: does the server have timeshift. Null = nothing to decide,
     * the subscription goes as planned: either the answer was known before ([asked]), or the stream
     * was [paused] while it was connecting — such a stream is dropped and Play starts it afresh, which
     * decides again.
     */
    fun fromConnection(asked: Boolean, paused: Boolean, capabilities: List<String>): Boolean? =
        if (asked || paused) null else "timeshift" in capabilities
}
