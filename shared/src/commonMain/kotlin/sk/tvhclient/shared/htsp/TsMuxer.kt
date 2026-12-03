package sk.tvhclient.shared.htsp

/**
 * Minimal MPEG-TS muxer. From the subscriptionStart tracks and HTSP muxpkt packets
 * (payload = raw ES, pts/dts in the 90kHz timebase — we subscribe asking for 90khz=1)
 * it assembles a valid TS stream that libVLC can demux from a local pipe.
 *
 * It generates PAT (PID 0) + PMT (PID 0x1000) periodically, PES packets with PTS/DTS and
 * PCR on the PCR PID (the first video track, otherwise the first track). It does not aim for perfection — the goal
 * is to get playback of an HTSP source through libVLC working (the basis for timeshift).
 *
 * Subtitles/unknown track types are skipped for now.
 */
class TsMuxer(streams: List<Stream>) {

    data class Stream(
        val index: Int,
        val type: String,
        val language: String = "",
        val compositionId: Int = 0,
        val ancillaryId: Int = 0,
        val channels: Int = 0,
        val sampleRateIndex: Int = 0
    )

    private class Track(
        val esIndex: Int,
        val pid: Int,
        val streamType: Int,
        val streamId: Int,
        val isVideo: Boolean,
        val language: String,
        val isSubtitle: Boolean = false,
        val compositionId: Int = 0,
        val ancillaryId: Int = 0,
        val channels: Int = 0,
        val sampleRateIndex: Int = 0
    ) {
        var cc = 0
        val isAac: Boolean get() = streamType == 0x0F
    }

    private val patPid = 0x0000
    private val pmtPid = 0x1000
    private val programNumber = 1
    private val siInterval = 20   // re-emit PAT/PMT after every N muxpkt

    /** M463: by how much the PCR leads the DTS (90 kHz). The server's stream (HTTP pass)
     *  keeps a stable 700-780 ms, we stick to that. */
    private val PCR_LEAD = 63_000L

    /** M659: the start of the output timeline (90 kHz, 1 s). Until now it started at 0 = the pts of
     *  the FIRST received packet. Two consequences: (1) PCR = DTS - PCR_LEAD was clamped to 0 for the first
     *  700 ms, so libVLC saw a standing PCR with rising PTS and derived pts_delay wrongly
     *  (resync, audio ahead of video after a channel switch); (2) the first packet is usually audio,
     *  video with a smaller DTS was clamped to 0 and the first frames had flattened timestamps. With the start
     *  at 1 s nothing gets clamped; libVLC's time is relative to the first pts, so the position,
     *  timeshift and subtitles do not shift ([timelineOriginPts] returns the original pts). */
    private val START_BASE = 90_000L

    /** M463: at most this many TS packets between two PCR marks. At 1080p50
     *  HEVC a keyframe is up to ~480 packets — without intermediate marks the decoder
     *  has no reference for half a second and its clock regulation goes off
     *  exactly once per GOP. The server's stream has a mark every ~235 packets. */
    private val PCR_MAX_GAP_PKT = 200

    /** M463: the DTS of the previous frame — for interpolating the PCR within a frame. */
    private var lastPcrDts: Long? = null
    /** M674: the last written PCR (90 kHz) — the PCR must not go backwards, not even after a PCR-only packet. */
    private var lastPcrOut: Long = -1L
    /** M674: if audio gets ahead of the last PCR (the video PID is silent — an outage, scrambling, waiting for a
     *  keyframe) by more than this, I send a PCR-only packet on the PCR PID so that libVLC's clock does not stall.
     *  M732 (audit R2): 500 ms, was 250 ms — with HEVC and a deep B-pyramid (DVB-T2, issue #25) the
     *  audio lead is 160-200 ms plus the server parsers' delay, so the 250 ms threshold tripped in
     *  ordinary playback: the PCR jumped ahead and then stood until the video caught up. A real
     *  outage still shows within half a second. */
    private val PCR_STALL_TICKS = 45_000L

    /**
     * M763 (issue #25): the PCR also has to stay BEHIND the audio. It is derived from the video DTS
     * minus [PCR_LEAD], which assumes the video runs at most that far ahead of the sound in the
     * multiplex. On broadcasts with a long video buffer (HEVC in DVB-T2: the video DTS 1-2 s ahead
     * of the audio arriving at the same moment) the PCR was then LATER than the audio's PTS — to
     * the player the sound arrived after its time, and once that exceeded its buffer the sound
     * lagged behind the picture. The PCR is now held at least [AUDIO_PCR_LEAD] before the newest
     * audio PTS, as long as audio is flowing ([AUDIO_FRESH_FRAMES] video frames without an audio
     * packet = the audio is silent, the video alone drives the clock again).
     */
    private val AUDIO_PCR_LEAD = 27_000L
    private val AUDIO_FRESH_FRAMES = 12
    private var lastAudioOut: Long? = null
    private var videoSinceAudio = 0

    /** M732: the last INPUT pts of audio / video (90 kHz) — the A/V offset for the diagnostic log. */
    private var lastAudioPtsIn: Long? = null
    private var lastVideoPtsIn: Long? = null
    /** Audio pts minus video pts of the last packets, in ms; null until both have arrived. */
    fun avDeltaMs(): Long? {
        val a = lastAudioPtsIn ?: return null
        val v = lastVideoPtsIn ?: return null
        return (a - v) / 90L
    }

    private val tracks = ArrayList<Track>()
    private var trackByEs: Map<Int, Track> = emptyMap()
    private val pendingSubs = ArrayList<Track>()   // DVB subtitles waiting for the first packet
    private var pcrPid: Int = 0x1001
    private var patCc = 0
    private var pmtCc = 0
    private var psiCounter = 0
    private var pmtVersion = 0
    private var selectedSubEs = -1   // only this subtitle track flows into libVLC (-1 = none)

    // Suppressing a pointless "clear" set right before "content": the broadcast sends a pair
    // (an empty clear + content ~120 ms behind it). In dense dialogue this doubles the number of
    // subtitle events and libVLC starts dropping them. We hold the clear back: if content arrives right away,
    // we discard it (content redraws the whole page anyway); if not (a real pause), we send it.
    private var heldClearPayload: ByteArray? = null
    private var heldClearTrack: Track? = null
    private var heldClearPts: Long? = null
    private var heldClearDts: Long? = null
    private val subClearHold = 27000L   // a ~300 ms window for a possible following content

    // Rewriting the timestamps onto a continuous output timeline — so that libVLC does not see a backwards/forwards
    // jump on subscriptionSkip (RW/FF). In normal live the offset is constant (= pass-through).
    private var hasOffset = false
    private var tsOffset = 0L
    private var lastOut = 0L
    private val discontTicks = 90000L * 4   // 4 s = discontinuity -> re-base
    private val frameGapTicks = 3000L        // a ~33 ms gap after a seek

    /** The stream list the tracks were built from (M732: compared on the next subscriptionStart). */
    private var layout: List<Stream> = emptyList()

    init { buildTracks(streams) }

    /**
     * M732 (audit B2): a LATER subscriptionStart with a different stream list (the server restarted
     * the service: a PMT change, a retune, another tuner — new indexes or codecs). Until now only
     * PAT/PMT were re-sent for the OLD tracks, so packets of unknown indexes were dropped and known
     * indexes with another codec were muxed under the old type — sound only, a black picture or
     * artefacts until the next channel change (issue #25: "sometimes fine, back after a few
     * switches"). The tracks are rebuilt (new PIDs, PMT version + 1), the output timeline is kept so
     * libVLC sees a track change, not a jump. Returns true when the layout changed.
     */
    fun replaceStreams(streams: List<Stream>): Boolean {
        if (streams == layout) return false
        tracks.clear(); pendingSubs.clear()
        buildTracks(streams)
        pmtVersion = (pmtVersion + 1) and 0x1F
        heldClearPayload = null; heldClearTrack = null
        return true
    }

    private fun buildTracks(streams: List<Stream>) {
        layout = streams
        var nextPid = 0x1001
        for (s in streams) {
            if (s.type == "DVBSUB") {
                // We do NOT announce DVB subtitles right away — libVLC over a pipe crashes if the track is
                // silent at startup (subtitles come sparsely). We add it only when the first subtitle packet arrives.
                pendingSubs.add(Track(
                    esIndex = s.index, pid = nextPid++, streamType = 0x06, streamId = 0xBD,
                    isVideo = false, language = s.language, isSubtitle = true,
                    compositionId = s.compositionId, ancillaryId = s.ancillaryId
                ))
                continue
            }
            val m = mapType(s.type) ?: continue
            tracks.add(Track(
                s.index, nextPid++, m.first, m.second, m.third, s.language,
                channels = s.channels, sampleRateIndex = s.sampleRateIndex
            ))
        }
        trackByEs = tracks.associateBy { it.esIndex }
        pcrPid = (tracks.firstOrNull { it.isVideo } ?: tracks.firstOrNull())?.pid ?: 0x1001
    }

    fun hasTracks(): Boolean = tracks.isNotEmpty()

    /** The timeline origin (the first pts), which mediaPlayer.time is aligned to. null = not yet known. */
    fun timelineOriginPts(): Long? = if (hasOffset) tsOffset + START_BASE else null   // M659: the original pts of the first packet


    /** Identification of a subtitle track from subscriptionStart (the complete list, independently
     *  of whether it has already "spoken" and is in libVLC). esIndex = the HTSP stream index. */
    data class SubtitleInfo(val esIndex: Int, val language: String)

    /** All DVB subtitle tracks of the channel (active as well as waiting), in stream index order.
     *  Used to build a complete menu that is the same on all devices. */
    fun subtitleStreams(): List<SubtitleInfo> {
        val subs = ArrayList<SubtitleInfo>()
        for (t in tracks) if (t.isSubtitle) subs.add(SubtitleInfo(t.esIndex, t.language))
        for (t in pendingSubs) subs.add(SubtitleInfo(t.esIndex, t.language))
        subs.sortBy { it.esIndex }
        return subs
    }

    /** Selection of the subtitle track that is actually to be sent to libVLC (esIndex; -1 = none).
     *  Only ever one is sent — the decoder mixes several DVB subtitles at once. */
    fun selectSubtitle(esIndex: Int) { selectedSubEs = esIndex }

    /** stream_type, PES stream_id, isVideo. null = unsupported type (skip). */
    private fun mapType(t: String): Triple<Int, Int, Boolean>? = when (t) {
        "MPEG2VIDEO" -> Triple(0x02, 0xE0, true)
        "H264" -> Triple(0x1B, 0xE0, true)
        "HEVC" -> Triple(0x24, 0xE0, true)
        "MPEG2AUDIO" -> Triple(0x03, 0xC0, false)
        "AC3" -> Triple(0x81, 0xBD, false)
        "EAC3" -> Triple(0x87, 0xBD, false)
        "AAC" -> Triple(0x0F, 0xC0, false)
        // M732 (audit R5): Tvheadend's LATM parser hands over ADTS frames too (parser_latm), so the
        // same ADTS stream type; until now the track was missing from the PMT -> a mute channel
        "AAC-LATM" -> Triple(0x0F, 0xC0, false)
        else -> null
    }

    /** The initial PAT+PMT (send right after subscriptionStart). */
    fun start(): ByteArray {
        psiCounter = siInterval
        return flatten(listOf(pat(), pmt()))
    }

    /** One muxpkt → TS bytes. Empty if the track is unsupported. */
    fun mux(esIndex: Int, payload: ByteArray, pts: Long?, dts: Long?, randomAccess: Boolean): ByteArray =
        mux(esIndex, payload, 0, payload.size, pts, dts, randomAccess)

    /**
     * M673: ES as a slice (off, len) of a bigger array (the body of the HTSP message) — video/audio is
     * copied out of it straight into TS packets without an intermediate copy (Htsmsg.Bin). Subtitles and AAC
     * (the ADTS wrapper) copy the slice, they are small packets.
     */
    fun mux(esIndex: Int, buf: ByteArray, off: Int, len: Int, pts: Long?, dts: Long?, randomAccess: Boolean): ByteArray {
        var t = trackByEs[esIndex]
        var activated = ByteArray(0)
        if (t == null) {
            val pend = pendingSubs.firstOrNull { it.esIndex == esIndex } ?: return ByteArray(0)
            // Subtitles: we push ONLY the one selected track into libVLC. Several DVB subtitle
            // streams at once get mixed by the decoder and every second set is dropped. Ignore unselected ones.
            if (esIndex != selectedSubEs) return ByteArray(0)
            pendingSubs.remove(pend)
            tracks.add(pend)
            trackByEs = tracks.associateBy { it.esIndex }
            pmtVersion = (pmtVersion + 1) and 0x1F
            t = pend
            activated = flatten(listOf(pat(), pmt()))
            psiCounter = siInterval
        } else if (t.isSubtitle && esIndex != selectedSubEs) {
            return ByteArray(0)   // the subtitle track is no longer selected -> do not mux
        }

        // Subtitles: the bare segments from HTSP have to be wrapped into a PES data-field; timing via
        // remapSub (it must not overwrite the common timeline). A pointless clear before content is suppressed.
        if (t.isSubtitle) {
            val payload = buf.copyOfRange(off, off + len)
            if (isSubtitleClear(payload)) {
                // hold the clear back; if we are already holding something, send that first
                var pre = ByteArray(0)
                val hp = heldClearPayload; val ht = heldClearTrack
                if (hp != null && ht != null) {
                    val (op, od) = remapSub(heldClearPts, heldClearDts)
                    pre = emitPes(ht, wrapDvbSub(hp), op, od, false)
                }
                heldClearPayload = payload; heldClearTrack = t
                heldClearPts = pts; heldClearDts = dts
                return activated + pre
            } else {
                heldClearPayload = null; heldClearTrack = null   // content -> the clear is not needed
                val (op, od) = remapSub(pts, dts)
                return activated + emitPes(t, wrapDvbSub(payload), op, od, false)
            }
        }

        // Video/audio: if we are holding a clear and the pause has elapsed (no content arrived), send it
        // at the current time, so it does not hang in the past. AAC: an ADTS header in front of every frame.
        var flushed = ByteArray(0)
        val hp = heldClearPayload; val ht = heldClearTrack; val hpts = heldClearPts
        if (hp != null && ht != null && pts != null && hpts != null && pts - hpts >= subClearHold) {
            val (op, od) = remapSub(pts, dts)
            flushed = emitPes(ht, wrapDvbSub(hp), op, od, false)
            heldClearPayload = null; heldClearTrack = null
        }
        val (op, od) = remap(pts, dts)
        // M732 (audit R3): the input A/V offset for the diagnostic log (issue #25)
        if (pts != null) { if (t.isVideo) lastVideoPtsIn = pts else lastAudioPtsIn = pts }
        // M763: the newest audio time on the output timeline (the PCR stays behind it)
        if (t.isVideo) videoSinceAudio++ else { (op ?: od)?.let { lastAudioOut = it }; videoSinceAudio = 0 }
        // M713: Tvheadend's parsers already deliver AAC as ADTS frames (parse_mp4a_data keeps the
        // whole ADTS frame, parser_latm builds a 7-byte ADTS header). Only raw AAC (e.g. from a
        // transcoding profile) gets our header; a second header broke the audio on AAC channels.
        val body = if (t.isAac && !isAdtsFrame(buf, off, len)) {
            val au = adtsWrap(t, buf.copyOfRange(off, off + len))
            emitPes(t, au, 0, au.size, op, od, randomAccess)
        } else emitPes(t, buf, off, len, op, od, randomAccess)
        // M454: `a + b` on a ByteArray creates a new array and copies everything into it.
        // flushed/activated are empty for an ordinary frame, so the concatenation
        // meant a pointless copy of the WHOLE TS block on every frame (a large
        // array -> Large Object Space -> GC every 2-3 s for ~1 s on a Mi Box).
        return if (flushed.isEmpty() && activated.isEmpty()) body
        else flushed + activated + body
    }

    /** Builds the PES of one track into TS packets (+ periodic PAT/PMT). */


    /**
     * M453: the result is assembled into a SINGLE array.
     *
     * Originally a separate array was allocated for every 188-byte TS packet, those
     * were collected into an ArrayList and flatten() copied them into the result once more.
     * At 1080p50 HEVC that is ~7000 allocations per second + doubled copying —
     * on a Cortex-A53 (Xiaomi Mi Box S) it ate a whole core (94 % CPU
     * in `top`, while the hardware decoder had 11 %). Now the exact size is computed,
     * one array is allocated and the packets are written straight into it.
     */
    private fun emitPes(t: Track, es: ByteArray, outPts: Long?, outDts: Long?, rap: Boolean): ByteArray =
        emitPes(t, es, 0, es.size, outPts, outDts, rap)

    private fun emitPes(t: Track, es: ByteArray, esOff: Int, esLen: Int, outPts: Long?, outDts: Long?, rap: Boolean): ByteArray {
        psiCounter -= 1
        val withPsi = psiCounter <= 0
        val patPkt = if (withPsi) pat() else null
        val pmtPkt = if (withPsi) pmt() else null
        if (withPsi) psiCounter = siInterval

        val hdrLen = buildPesHeader(t, esLen, outPts, outDts)   // M668: only the header, the ES is not copied
        val pesLen = hdrLen + esLen
        // M457: the PCR must LEAD the DTS by the value of the decoding buffer.
        // Originally the PCR equalled the frame's DTS — the decoder thus got the frame exactly
        // at the moment it was supposed to display it already, with no margin for decoding. Ordinary
        // frames survived that, but a 10-bit HEVC keyframe (70+ kB) did not make it
        // and the picture stuttered ONCE PER GOP, i.e. once a second (Xiaomi Mi Box S; the audio
        // meanwhile ran smoothly, which showed that the data was arriving fine and the
        // problem is in the timing). Stronger boxes did not feel it, because they decode
        // faster than the deadline elapses. On the HTTP path Tvheadend generates the PCR
        // with a margin — that is why the picture was smooth there.
        val dtsNow = if (t.pid == pcrPid) (outDts ?: outPts) else null
        // M674: the PCR never goes backwards (after a PCR-only packet derived from audio)
        var pcrWanted = dtsNow?.let { (it - PCR_LEAD).coerceAtLeast(0L) }
        // M763 (issue #25): never later than shortly before the newest audio (while audio flows)
        val audioRef = lastAudioOut
        if (pcrWanted != null && t.isVideo && audioRef != null && videoSinceAudio <= AUDIO_FRESH_FRAMES) {
            pcrWanted = minOf(pcrWanted, (audioRef - AUDIO_PCR_LEAD).coerceAtLeast(0L))
        }
        val pcr = if (pcrWanted != null) maxOf(pcrWanted, lastPcrOut) else null
        // M674: the video PID is silent and audio has already got ahead of the last PCR -> a PCR-only packet before this PES
        // audio only — subtitles have a PTS (the display time) far ahead of the video, the PCR cannot be derived from them
        val otherDts = if (dtsNow == null && !t.isSubtitle) (outDts ?: outPts) else null
        val prevPcrDts = lastPcrDts
        val stallPcr: Long? = if (otherDts != null && prevPcrDts != null && otherDts - prevPcrDts > PCR_STALL_TICKS) {
            lastPcrDts = otherDts
            maxOf((otherDts - PCR_LEAD).coerceAtLeast(0L), lastPcrOut)
        } else null
        // the frame duration for interpolation (the first frame: 20 ms as a reasonable estimate)
        val frameSpan = if (dtsNow != null) {
            val prev = lastPcrDts
            val d = if (prev != null && dtsNow > prev) dtsNow - prev else 1_800L
            lastPcrDts = dtsNow
            d
        } else 0L

        val psiLen = (patPkt?.size ?: 0) + (pmtPkt?.size ?: 0)
        val stallLen = if (stallPcr != null) 188 else 0
        val out = ByteArray(psiLen + stallLen + tsPacketCount(pesLen, pcr != null, rap) * 188)
        var off = 0
        patPkt?.let { it.copyInto(out, off); off += it.size }
        pmtPkt?.let { it.copyInto(out, off); off += it.size }
        if (stallPcr != null) { writePcrOnly(stallPcr, out, off); off += 188 }
        writePackets(t, pesHdr, hdrLen, es, esOff, esLen, pcr, frameSpan, rap, out, off)
        return out
    }

    /**
     * How many 188-byte TS packets a PES of the given size takes. It has to exactly
     * mirror the decisions in writePackets, otherwise the resulting array would not match.
     */
    private fun tsPacketCount(pesSize: Int, hasPcr: Boolean, rap: Boolean): Int {
        var pos = 0
        var first = true
        var count = 0
        var sincePcr = 0
        while (pos < pesSize) {
            val remaining = pesSize - pos
            val pcrHere = hasPcr && (first || sincePcr >= PCR_MAX_GAP_PKT)
            val indicators = pcrHere || (first && rap)
            val take = if (!indicators && remaining >= 184) 184
            else if (!indicators && remaining == 183) 183
            else {
                val mandatory = if (pcrHere) 7 else 1
                val avail = 184 - 1 - mandatory
                if (remaining >= avail) avail else remaining
            }
            pos += take
            count++
            sincePcr = if (pcrHere) 0 else sincePcr + 1
            first = false
        }
        return count
    }

    /** A DVB subtitle display-set without a region (0x11) and an object (0x13) = an empty "clear". */
    private fun isSubtitleClear(p: ByteArray): Boolean {
        var i = 0
        while (i + 6 <= p.size) {
            if ((p[i].toInt() and 0xFF) != 0x0F) break
            val type = p[i + 1].toInt() and 0xFF
            if (type == 0x11 || type == 0x13) return false   // has a region/object -> content
            val segLen = ((p[i + 4].toInt() and 0xFF) shl 8) or (p[i + 5].toInt() and 0xFF)
            i += 6 + segLen
        }
        return true   // no region/object -> an empty set (clear)
    }

    /** Wraps the bare DVB subtitle payload from HTSP back into the PES data-field format. */
    private fun wrapDvbSub(payload: ByteArray): ByteArray {
        val out = ByteArray(payload.size + 3)
        out[0] = 0x20                       // data_identifier
        out[1] = 0x00                       // subtitle_stream_id
        payload.copyInto(out, 2)
        out[out.size - 1] = 0xFF.toByte()   // end_of_PES_data_field_marker
        return out
    }

    /**
     * M713: does the payload already start with an ADTS header? Sync word 0xFFF, layer 00 and a
     * frame length that fits the payload (one or more whole ADTS frames).
     */
    private fun isAdtsFrame(b: ByteArray, off: Int, len: Int): Boolean {
        if (len < 7) return false
        val b0 = b[off].toInt() and 0xFF
        val b1 = b[off + 1].toInt() and 0xFF
        if (b0 != 0xFF || (b1 and 0xF6) != 0xF0) return false
        val frameLen = ((b[off + 3].toInt() and 0x03) shl 11) or
            ((b[off + 4].toInt() and 0xFF) shl 3) or ((b[off + 5].toInt() and 0xE0) ushr 5)
        return frameLen in 7..len
    }

    /** Prepends a 7-byte ADTS header to a raw AAC frame (when Tvheadend sends it without ADTS).
     *  profile = AAC LC (object_type 2), sample-rate index and channels from subscriptionStart
     *  (rate = es_sri, channels). Without them the fallback is 48 kHz / 2 channels (usual for TV). */
    private fun adtsWrap(t: Track, au: ByteArray): ByteArray {
        val sfi = if (t.sampleRateIndex in 0..15) t.sampleRateIndex else 3   // 3 = 48 kHz
        val ch = if (t.channels in 1..7) t.channels else 2
        val frameLen = au.size + 7
        val out = ByteArray(au.size + 7)
        out[0] = 0xFF.toByte()
        out[1] = 0xF1.toByte()                                  // MPEG-4, no CRC
        out[2] = (((1 and 0x03) shl 6) or ((sfi and 0x0F) shl 2) or ((ch shr 2) and 0x01)).toByte()  // profile AAC LC=1
        out[3] = (((ch and 0x03) shl 6) or ((frameLen shr 11) and 0x03)).toByte()
        out[4] = ((frameLen shr 3) and 0xFF).toByte()
        out[5] = (((frameLen and 0x07) shl 5) or 0x1F).toByte() // + buffer_fullness hi
        out[6] = 0xFC.toByte()                                  // buffer_fullness lo + 1 block
        au.copyInto(out, 7)
        return out
    }

    /** Remap the subtitle time using the existing offset, without a re-base and without affecting the timeline. */
    private fun remapSub(pts: Long?, dts: Long?): Pair<Long?, Long?> {
        if (!hasOffset) return Pair(pts, dts)
        val outPts = pts?.let { (it - tsOffset).coerceAtLeast(0L) }
        val outDts = dts?.let { (it - tsOffset).coerceAtLeast(0L) }
        return Pair(outPts, outDts)
    }

    /**
     * Remote fork: the server confirmed a jump (subscriptionSkip) — the next packet re-bases the
     * timeline even when the jump is shorter than [discontTicks] (the seek cursor allows small jumps).
     */
    fun markSkip(waitingSince: kotlin.time.TimeMark? = null) {
        rebasePending = true
        rebaseWaitMark = waitingSince
    }
    private var rebasePending = false
    /**
     * Remote fork: when the data of the old position was dropped, nothing reached libVLC from the
     * moment the jump was requested until the new position arrives — but libVLC's clock kept
     * running. The new data must be placed that much later on the timeline, otherwise it arrives
     * "late": libVLC then drops the video frames (frozen picture, a key frame now and then) while
     * the audio resyncs by itself.
     */
    private var rebaseWaitMark: kotlin.time.TimeMark? = null
    /** Remote fork: the longest data gap a jump may add to the timeline. */
    private val maxRebaseWaitMs = 10_000L

    /** Remap the input pts/dts onto a continuous rising output timeline. */
    private fun remap(pts: Long?, dts: Long?): Pair<Long?, Long?> {
        val ref = pts ?: dts ?: return Pair(pts, dts)
        if (!hasOffset) { hasOffset = true; tsOffset = ref - START_BASE; lastOut = START_BASE }   // M659
        var out = ref - tsOffset
        val forced = rebasePending
        rebasePending = false
        val waitMark = rebaseWaitMark
        rebaseWaitMark = null
        if (forced || out < lastOut - discontTicks || out > lastOut + discontTicks) {
            // Remote fork: + the time libVLC got no data while the jump was being performed
            val waitedTicks = if (forced && waitMark != null)
                waitMark.elapsedNow().inWholeMilliseconds.coerceIn(0L, maxRebaseWaitMs) * 90L else 0L
            tsOffset = ref - (lastOut + frameGapTicks + waitedTicks)   // re-base after a seek
            out = ref - tsOffset
        }
        if (out > lastOut) lastOut = out
        val outPts = pts?.let { (it - tsOffset).coerceAtLeast(0L) }
        val outDts = dts?.let { (it - tsOffset).coerceAtLeast(0L) }
        return Pair(outPts, outDts)
    }

    // ---- PSI ----

    private fun pat(): ByteArray {
        val body = ArrayList<Byte>()
        body.add(0x00)                                  // table_id PAT
        val sectionLen = 5 + 4 + 4
        body.add((0xB0 or ((sectionLen ushr 8) and 0x0F)).toByte())
        body.add((sectionLen and 0xFF).toByte())
        body.add(0x00); body.add(0x01)                  // transport_stream_id = 1
        body.add(0xC1.toByte())                         // ver=0, current_next=1
        body.add(0x00); body.add(0x00)                  // section / last
        body.add(((programNumber ushr 8) and 0xFF).toByte())
        body.add((programNumber and 0xFF).toByte())
        body.add((0xE0 or ((pmtPid ushr 8) and 0x1F)).toByte())
        body.add((pmtPid and 0xFF).toByte())
        appendCrc(body)
        return psiToTs(patPid, body.toByteArray()) { val c = patCc; patCc = (patCc + 1) and 0x0F; c }
    }

    /** ES_info for a track: audio -> ISO_639_language_descriptor (0x0A); DVB subtitles ->
     *  subtitling_descriptor (0x59) with the language + composition/ancillary page id. */
    private fun esInfo(t: Track): ByteArray {
        if (t.isSubtitle && t.language.length == 3) {
            val l = t.language.lowercase()
            return byteArrayOf(
                0x59, 0x08,
                l[0].code.toByte(), l[1].code.toByte(), l[2].code.toByte(),
                0x10,                                       // subtitling_type = normal
                ((t.compositionId ushr 8) and 0xFF).toByte(), (t.compositionId and 0xFF).toByte(),
                ((t.ancillaryId ushr 8) and 0xFF).toByte(), (t.ancillaryId and 0xFF).toByte()
            )
        }
        if (!t.isVideo && t.language.length == 3) {
            val l = t.language.lowercase()
            return byteArrayOf(
                0x0A, 0x04,
                l[0].code.toByte(), l[1].code.toByte(), l[2].code.toByte(),
                0x00                                        // audio_type = undefined
            )
        }
        // M463: the registration descriptor for HEVC (05 04 "HEVC") — exactly as
        // Tvheadend sends it in the HTTP stream. Some demuxers/decoders use it to
        // recognize the format more reliably than by stream_type 0x24.
        if (t.isVideo && t.streamType == 0x24) {
            return byteArrayOf(0x05, 0x04, 0x48, 0x45, 0x56, 0x43)   // "HEVC"
        }
        return ByteArray(0)
    }

    private fun pmt(): ByteArray {
        val body = ArrayList<Byte>()
        body.add(0x02)                                  // table_id PMT
        // a section is at most 1021 bytes long (section_length): tracks beyond it are left out of the PMT
        val all = tracks.map { esInfo(it) }
        var esTotal = 0
        var fit = 0
        for (i in tracks.indices) {
            if (5 + 4 + esTotal + 5 + all[i].size + 4 > 1021) break
            esTotal += 5 + all[i].size; fit++
        }
        val esInfos = all.subList(0, fit)
        val sectionLen = 5 + 4 + esTotal + 4
        body.add((0xB0 or ((sectionLen ushr 8) and 0x0F)).toByte())
        body.add((sectionLen and 0xFF).toByte())
        body.add((programNumber ushr 8 and 0xFF).toByte())
        body.add((programNumber and 0xFF).toByte())
        body.add((0xC0 or ((pmtVersion and 0x1F) shl 1) or 0x01).toByte())  // version_number, current
        body.add(0x00); body.add(0x00)
        body.add((0xE0 or ((pcrPid ushr 8) and 0x1F)).toByte())
        body.add((pcrPid and 0xFF).toByte())
        body.add(0xF0.toByte()); body.add(0x00)         // program_info_length = 0
        for (i in esInfos.indices) {
            val t = tracks[i]
            val info = esInfos[i]
            body.add((t.streamType and 0xFF).toByte())
            body.add((0xE0 or ((t.pid ushr 8) and 0x1F)).toByte())
            body.add((t.pid and 0xFF).toByte())
            body.add((0xF0 or ((info.size ushr 8) and 0x0F)).toByte())  // ES_info_length (reserved 1111)
            body.add((info.size and 0xFF).toByte())
            for (b in info) body.add(b)
        }
        appendCrc(body)
        return psiToTs(pmtPid, body.toByteArray()) { val c = pmtCc; pmtCc = (pmtCc + 1) and 0x0F; c }
    }

    private fun appendCrc(body: ArrayList<Byte>) {
        val crc = crc32(body.toByteArray())
        body.add(((crc ushr 24) and 0xFF).toByte())
        body.add(((crc ushr 16) and 0xFF).toByte())
        body.add(((crc ushr 8) and 0xFF).toByte())
        body.add((crc and 0xFF).toByte())
    }

    /**
     * A PSI section into TS packets (AFC=01, the rest stuffing 0xFF): the first with PUSI=1 and the
     * pointer_field, then continuation packets with PUSI=0. M737 (audit K4): until now the section
     * always went into ONE packet (183 bytes) — a PMT of a channel with ~15 or more audio tracks ran
     * past the end of the packet and threw at subscriptionStart, so such a channel never played over
     * HTSP. [nextCc] gives the continuity counter of each packet.
     */
    private fun psiToTs(pid: Int, section: ByteArray, nextCc: () -> Int): ByteArray {
        val first = 188 - 5                              // header + pointer_field
        val rest = 188 - 4
        val count = if (section.size <= first) 1 else 1 + (section.size - first + rest - 1) / rest
        val out = ByteArray(count * 188) { 0xFF.toByte() }
        var src = 0
        for (k in 0 until count) {
            val o = k * 188
            out[o] = 0x47
            out[o + 1] = ((if (k == 0) 0x40 else 0x00) or ((pid ushr 8) and 0x1F)).toByte()
            out[o + 2] = (pid and 0xFF).toByte()
            out[o + 3] = (0x10 or (nextCc() and 0x0F)).toByte()
            var p = o + 4
            if (k == 0) { out[p++] = 0x00 }              // pointer_field
            val n = minOf(section.size - src, o + 188 - p)
            section.copyInto(out, p, src, src + n)
            src += n
        }
        return out
    }

    // ---- PES ----

    /**
     * M449: the PES is assembled directly into a ByteArray.
     *
     * Originally it was an ArrayList<Byte> and every byte of the elementary stream was
     * added individually (`for (b in es) out.add(b)`) — that is boxing and then
     * unboxing again in toByteArray(). With ordinary frames (tens of kB) nobody
     * felt it, but a 10-bit HEVC keyframe is 300-600 kB and on a
     * weaker 32-bit CPU (Xiaomi Mi Box S, Cortex-A53) that took hundreds of ms.
     * Result: once per GOP the whole data path stopped and libVLC then reported a
     * batch of "picture is too late to be displayed (missing ~380 ms)". Now
     * exactly one array is allocated and the body is copied in one go (copyInto).
     */
    /** M454: a reused buffer for the PES — an array is not allocated for every frame. */
    /** M668: the PES header is built into a small array (max 19 B); the ES payload is no longer copied
     *  into the PES — writePackets takes it directly from the input. It saves one copy of the whole frame
     *  per muxpkt (300-600 kB for an HEVC keyframe) and the 64 kB+ working buffer. */
    private val pesHdr = ByteArray(19)

    /** Builds the PES header for an ES of length [esLen] into [pesHdr]; returns its length (9, 14 or 19). */
    private fun buildPesHeader(t: Track, esLen: Int, ptsIn: Long?, dts: Long?): Int {
        // M732 (audit R4): a DTS without a PTS is not allowed in a PES (the flags 01 are forbidden) —
        // such a frame went out with no timestamp at all; PTS = DTS instead
        val pts = ptsIn ?: dts
        val hasPts = pts != null
        // DVB subtitles must have only a PTS (a DTS is invalid for them and some stream sources
        // send it inconsistently -> sometimes the subtitle shows up, sometimes it does not). We force PTS-only.
        val hasDts = dts != null && dts != pts && !t.isSubtitle
        val ptsDtsFlags = if (hasPts && hasDts) 0xC0 else if (hasPts) 0x80 else 0x00
        val headerDataLen = if (hasPts && hasDts) 10 else if (hasPts) 5 else 0
        val pesPayloadLen = 3 + headerDataLen + esLen
        val lenField = if (t.isVideo) 0 else if (pesPayloadLen <= 0xFFFF) pesPayloadLen else 0
        val out = pesHdr
        out[0] = 0x00; out[1] = 0x00; out[2] = 0x01
        out[3] = (t.streamId and 0xFF).toByte()
        out[4] = ((lenField ushr 8) and 0xFF).toByte()
        out[5] = (lenField and 0xFF).toByte()
        // the '10' marker; for subtitles also data_alignment_indicator (0x04), so that libVLC correctly
        // delimits every subtitle display-set
        out[6] = (if (t.isSubtitle) 0x84 else 0x80).toByte()
        out[7] = (ptsDtsFlags and 0xC0).toByte()
        out[8] = (headerDataLen and 0xFF).toByte()
        var i = 9
        if (hasPts && hasDts) {
            i = putTimestamp(out, i, 0x3, pts!!)
            i = putTimestamp(out, i, 0x1, dts!!)
        } else if (hasPts) {
            i = putTimestamp(out, i, 0x2, pts!!)
        }
        return i
    }

    /** Writes a 5-byte timestamp at the given index, returns the new index. */
    private fun putTimestamp(out: ByteArray, at: Int, prefix: Int, ts: Long): Int {
        val v = ts and 0x1FFFFFFFFL                     // 33 bits
        out[at] = ((prefix shl 4) or ((((v ushr 30) and 0x07).toInt()) shl 1) or 0x01).toByte()
        out[at + 1] = ((v ushr 22) and 0xFF).toByte()
        out[at + 2] = (((((v ushr 15) and 0x7F).toInt()) shl 1) or 0x01).toByte()
        out[at + 3] = ((v ushr 7) and 0xFF).toByte()
        out[at + 4] = (((((v and 0x7F).toInt())) shl 1) or 0x01).toByte()
        return at + 5
    }

    // ---- TS packetization ----

    /** M453: writes the TS packets directly into `out` starting at index `startOff` (M762: no view object per packet). */
    /** M674: a TS packet with only an adaptation field and a PCR on the PCR PID (no payload, the CC is not incremented). */
    private fun writePcrOnly(pcrVal: Long, out: ByteArray, startOff: Int) {
        // M743 (audit R14): Track.cc is the counter of the NEXT payload packet; a packet without a payload
        // must repeat the counter of the last one sent on the PID (ISO 13818-1), i.e. cc - 1 — the value
        // used until now was one higher, which a strict demuxer reports as a continuity error.
        val cc = ((trackByPid(pcrPid)?.cc ?: 0) - 1) and 0x0F
        out[startOff + 0] = 0x47
        out[startOff + 1] = ((pcrPid ushr 8) and 0x1F).toByte()
        out[startOff + 2] = (pcrPid and 0xFF).toByte()
        out[startOff + 3] = (0x20 or cc).toByte()          // AFC=10: adaptation field only
        out[startOff + 4] = 183.toByte()                    // afLen = the rest of the packet
        out[startOff + 5] = 0x10                            // PCR_flag
        val base = pcrVal and 0x1FFFFFFFFL
        out[startOff + 6] = ((base ushr 25) and 0xFF).toByte()
        out[startOff + 7] = ((base ushr 17) and 0xFF).toByte()
        out[startOff + 8] = ((base ushr 9) and 0xFF).toByte()
        out[startOff + 9] = ((base ushr 1) and 0xFF).toByte()
        out[startOff + 10] = ((((base and 1L).toInt()) shl 7) or 0x7E).toByte()
        out[startOff + 11] = 0x00
        for (i in 12 until 188) out[startOff + i] = 0xFF.toByte()
        lastPcrOut = pcrVal
    }

    private fun trackByPid(pid: Int): Track? = tracks.firstOrNull { it.pid == pid }

    /** M668: PES = header (hdrLen bytes) + ES — copied in parts directly into the TS packets. */
    private fun writePackets(t: Track, hdr: ByteArray, hdrLen: Int, es: ByteArray, esOff: Int, esLen: Int, pcrBase: Long?, frameSpan: Long, rap: Boolean, out: ByteArray, startOff: Int) {
        var pos = 0
        var first = true
        val pesLen = hdrLen + esLen
        val n = pesLen
        var base = startOff
        var sincePcr = 0
        var pcrIdx = 0
        // M463: how many packets the frame takes — for spreading the PCR evenly
        val totalPkts = if (pcrBase != null && t.pid == pcrPid) tsPacketCount(pesLen, true, rap) else 0
        while (pos < n) {
            val remaining = n - pos
            val pcrHere = pcrBase != null && t.pid == pcrPid && (first || sincePcr >= PCR_MAX_GAP_PKT)
            val rapHere = first && rap
            val indicators = pcrHere || rapHere

            out[base + 0] = 0x47
            var b1 = (t.pid ushr 8) and 0x1F
            if (first) b1 = b1 or 0x40                  // PUSI
            out[base + 1] = b1.toByte()
            out[base + 2] = (t.pid and 0xFF).toByte()
            val cc = t.cc; t.cc = (t.cc + 1) and 0x0F

            val payloadStart: Int
            val take: Int
            if (!indicators && remaining >= 184) {
                out[base + 3] = (0x10 or cc).toByte()          // AFC=01
                payloadStart = 4
                take = 184
            } else if (!indicators && remaining == 183) {
                out[base + 3] = (0x30 or cc).toByte()          // AFC=11, afLen=0
                out[base + 4] = 0x00
                payloadStart = 5
                take = 183
            } else {
                out[base + 3] = (0x30 or cc).toByte()          // AFC=11
                val mandatory = if (pcrHere) 7 else 1   // flags(+pcr)
                val payloadAvail = 184 - 1 - mandatory
                take = if (remaining >= payloadAvail) payloadAvail else remaining
                val stuffing = payloadAvail - take
                val afContentLen = mandatory + stuffing
                out[base + 4] = afContentLen.toByte()
                var idx = 5
                var flags = 0
                if (rapHere) flags = flags or 0x40
                if (pcrHere) flags = flags or 0x10
                out[base + idx++] = flags.toByte()
                if (pcrHere) {
                    // M463: the value is interpolated across the frame, so that the PCR
                    // rises smoothly even inside a large keyframe
                    val interp = if (totalPkts > 1)
                        pcrBase!! + frameSpan * pcrIdx.toLong() / totalPkts.toLong()
                    else pcrBase!!
                    pcrIdx += PCR_MAX_GAP_PKT
                    lastPcrOut = interp   // M674
                    val pcrBits = interp and 0x1FFFFFFFFL
                    out[base + idx++] = ((pcrBits ushr 25) and 0xFF).toByte()
                    out[base + idx++] = ((pcrBits ushr 17) and 0xFF).toByte()
                    out[base + idx++] = ((pcrBits ushr 9) and 0xFF).toByte()
                    out[base + idx++] = ((pcrBits ushr 1) and 0xFF).toByte()
                    out[base + idx++] = ((((pcrBits and 1L).toInt()) shl 7) or 0x7E).toByte()
                    out[base + idx++] = 0x00
                }
                var s = stuffing
                while (s > 0) { out[base + idx++] = 0xFF.toByte(); s-- }
                payloadStart = 5 + afContentLen
            }
            // M668: a chunk of the PES from pos of length take is made up of the header and/or the ES — without an intermediate copy
            var dst = base + payloadStart
            var p = pos
            val end = pos + take
            if (p < hdrLen) {
                val h = minOf(end, hdrLen)
                hdr.copyInto(out, dst, p, h)
                dst += h - p; p = h
            }
            if (p < end) es.copyInto(out, dst, esOff + (p - hdrLen), esOff + (end - hdrLen))
            pos += take
            base += 188
            sincePcr = if (pcrHere) 0 else sincePcr + 1
            first = false
        }
    }

    /** Joining several packets (PAT/PMT at startup) — outside the hot path. */
    private fun flatten(packets: List<ByteArray>): ByteArray {
        var total = 0
        for (p in packets) total += p.size
        val res = ByteArray(total)
        var o = 0
        for (p in packets) { p.copyInto(res, o); o += p.size }
        return res
    }

    private fun crc32(data: ByteArray): Long {
        var crc = 0xFFFFFFFFL
        for (byte in data) {
            crc = crc xor ((byte.toLong() and 0xFF) shl 24)
            for (i in 0 until 8) {
                crc = if ((crc and 0x80000000L) != 0L) ((crc shl 1) xor 0x04C11DB7L) and 0xFFFFFFFFL
                else (crc shl 1) and 0xFFFFFFFFL
            }
        }
        return crc and 0xFFFFFFFFL
    }
}
