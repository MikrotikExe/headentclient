package sk.tvhclient.shared.api

import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.client.statement.HttpResponse
import kotlin.concurrent.Volatile   // M678: kotlin.jvm.Volatile is deprecated in common code
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import sk.tvhclient.shared.model.Channel
import sk.tvhclient.shared.model.ChannelTag
import sk.tvhclient.shared.model.EpgEvent
import sk.tvhclient.shared.model.TvhServer

/** M691: Tvheadend's ST_RADIO (service.h: ST_UNSET=-1, ST_NONE, ST_OTHER, ST_SDTV, ST_HDTV, ST_FHDTV, ST_UHDTV, ST_RADIO). */
private const val ST_RADIO = 6
/** M691: DVB service types as mapped by Tvheadend's dvb_servicetype_lookup (dvb_psi_lib.c). */
private const val DVB_RADIO = 0x02
private val DVB_TV = setOf(
    0x01, 0x11, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x1B, 0x1C, 0x1D, 0x1E, 0x1F,
    0x80, 0x91, 0x96, 0xA0, 0xA4, 0xA6, 0xA8, 0xD3
)

/**
 * HTTP client for the Tvheadend 4.3 JSON API.
 *
 * Patterns taken over from the debugged Enigma2 plugin (plugin_video_tvheadend,
 * tvheadend.py / _data_api.py):
 *  - retry-with-backoff (3 attempts, 0.5/1/2s) for transient errors (FIX 0.48)
 *  - paging via start/limit up to total (api_get_all)
 *  - short timeout for the connection test (fail-fast 5s)
 *  - endpoint constants identical to the plugin
 *
 * Auth: Ktor Basic + Digest with auto-detection via the 401 challenge. The plugin had
 * its own digest because of SHA-256/SHA-512-256 (stock requests only handled MD5);
 * if your server used SHA digest and Ktor failed, we would sort it out as in
 * the plugin's HTTPDigestAuthMulti. M1 connected with stock Ktor, so your
 * server is OK for now.
 */
class TvhApi(
    private val server: TvhServer,
    /** M715: 1 = a quick optional query (no retries), e.g. the HTSP profile filter. */
    private val retryAttempts: Int = 3
) {

    // M399: coerceInputValues + isLenient — dev builds of Tvheadend sometimes change
    // the types of fields (number <-> string, null); without this tolerance the whole entry
    // silently dropped out (runCatching -> null) and DVR/Archive were empty without an error.
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    private val client = sk.tvhclient.shared.net.tvhHttpClient(server, json)

    // ---- retry pattern from the plugin (FIX 0.48) ----
    private val retryBackoffBaseMs = 500L
    private val retryStatusCodes = setOf(500, 502, 503, 504, 408, 429)

    private fun url(path: String): String =
        server.baseUrl.trimEnd('/') + "/" + path.trimStart('/')

    /**
     * GET on the TVH API with retry/backoff. Returns the raw JsonObject.
     * 401/403/404 → TvhHttpException without retry (a retry makes no sense).
     */
    private suspend fun apiGet(
        path: String,
        params: Map<String, String> = emptyMap()
    ): JsonObject = json.parseToJsonElement(apiGetText(path, params)).jsonObject

    /** M832: [apiGet] before parsing — the body as text, for the grids decoded straight from it. */
    private suspend fun apiGetText(
        path: String,
        params: Map<String, String> = emptyMap()
    ): String {
        var lastErr: Throwable? = null
        for (attempt in 0 until retryAttempts) {
            var resp: HttpResponse? = null
            try {
                resp = client.get(url(path)) {
                    params.forEach { (k, v) -> parameter(k, v) }
                }
            } catch (e: Throwable) {
                lastErr = e
            }
            if (resp != null) {
                val status = resp.status.value
                if (status == 200) {
                    return resp.body<String>()
                }
                if (status !in retryStatusCodes) {
                    throw TvhHttpException(status)
                }
                lastErr = TvhHttpException(status)
            }
            if (attempt < retryAttempts - 1) {
                // exponential backoff 0.5/1/2s
                delay(retryBackoffBaseMs shl attempt)
            }
        }
        throw lastErr ?: TvhHttpException(0)
    }

    /**
     * Paging via start/limit up to total (api_get_all from the plugin).
     */
    private suspend fun apiGetAll(
        path: String,
        pageLimit: Int = 500,
        extraParams: Map<String, String> = emptyMap()
    ): List<JsonObject> = apiGetAllMapped(path, pageLimit, extraParams) { it }

    /**
     * M769: the same paging, each page turned into its final objects right away.
     * [apiGetAll] kept the JSON trees of ALL pages until the last one arrived — with an archive of
     * several thousand recordings that was tens of megabytes of trees alive at once (measured on a
     * 2 GB box, 11 Nov 2026: the heap grew past 140 MB while the archive loaded, with collections of
     * up to a second). Now only one page's tree lives at a time; the result is the same list.
     */
    private suspend fun <T> apiGetAllMapped(
        path: String,
        pageLimit: Int = 500,
        extraParams: Map<String, String> = emptyMap(),
        transform: (JsonObject) -> T?
    ): List<T> {
        val out = ArrayList<T>()
        var seen = 0
        var start = 0
        var total: Int? = null
        repeat(200) {
            val data = apiGet(path, extraParams + mapOf(
                "start" to start.toString(),
                "limit" to pageLimit.toString()
            ))
            val page = (data["entries"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                ?: emptyList()
            for (obj in page) transform(obj)?.let { out.add(it) }
            seen += page.size
            if (total == null) {
                total = (data["total"] as? kotlinx.serialization.json.JsonPrimitive)
                    ?.let { runCatching { it.int }.getOrNull() }
            }
            val t = total
            if (t != null && seen >= t) return out
            if (page.isEmpty() || page.size < pageLimit) return out
            start += pageLimit
        }
        return out
    }

    /**
     * M832: one page of an EPG / DVR grid decoded straight from the text ([decodeGrid]); a page with
     * an entry that does not decode goes entry by entry from the tree as before (M399).
     */
    private suspend fun <T> gridPage(
        ser: kotlinx.serialization.KSerializer<T>,
        path: String,
        params: Map<String, String> = emptyMap()
    ): GridResult<T> = decodeGrid(json, ser, apiGetText(path, params), ::noteDecodeError)

    /**
     * M832: [apiGetAllMapped] for the DVR grids — the same paging and the same end conditions, each
     * page decoded by [gridPage] (M769: still only one page alive at a time, now without its tree).
     */
    private suspend fun <T> gridAll(
        ser: kotlinx.serialization.KSerializer<T>,
        path: String,
        pageLimit: Int = 500,
        extraParams: Map<String, String> = emptyMap()
    ): List<T> {
        val out = ArrayList<T>()
        var seen = 0
        var start = 0
        var total: Int? = null
        repeat(200) {
            val page = gridPage(ser, path, extraParams + mapOf(
                "start" to start.toString(),
                "limit" to pageLimit.toString()
            ))
            out.addAll(page.items)
            seen += page.objCount
            if (total == null) total = page.total
            val t = total
            if (t != null && seen >= t) return out
            if (page.objCount == 0 || page.objCount < pageLimit) return out
            start += pageLimit
        }
        return out
    }

    /** Removes duplicate DVR entries by uuid (the grid_* pages
     *  can overlap -> the same recording arrives several times). Empty uuids
     *  are left as they are (we have nothing to deduplicate by). */
    private fun List<sk.tvhclient.shared.model.DvrEntry>.dedupByUuid(): List<sk.tvhclient.shared.model.DvrEntry> {
        val seen = HashSet<String>()
        return filter { it.uuid.isBlank() || seen.add(it.uuid) }
    }

    private inline fun <reified T> decode(obj: JsonObject): T =
        try { json.decodeFromJsonElement<T>(obj) }
        catch (t: Throwable) {
            noteDecodeError(t)
            throw t
        }

    /** M832: an entry that does not decode is left out (and counted by [decode]), M399. */
    private inline fun <reified T> decodeOrNull(obj: JsonObject): T? =
        runCatching { decode<T>(obj) }.getOrNull()

    private fun noteDecodeError(t: Throwable) {
        decodeFailCount++
        lastDecodeError = (t.message ?: t::class.simpleName ?: "?").take(300)
    }

    /** M399: counter + last decoding error (can be shown in diagnostics). */
    companion object {
        @Volatile var decodeFailCount: Int = 0
        @Volatile var lastDecodeError: String? = null

        // M832: kept per server for half an hour (see ServerSessionCache) — the service types and
        // the channel list of the last load
        private const val SESSION_TTL_SEC = 30 * 60L
        private val serviceTypeCache = ServiceTypeCache(SESSION_TTL_SEC)
        private val channelCache = ServerSessionCache<List<Channel>>(SESSION_TTL_SEC)
        private fun sessionKey(server: TvhServer): String = server.baseUrl + "\n" + server.username

        /**
         * M832: the channels the last [channels] call of this connection returned, if it was within
         * the last half hour — for a screen that only needs their order and picons (the archive)
         * and would otherwise download the channel and service grids again. null = ask the server.
         */
        fun recentChannels(server: TvhServer): List<Channel>? = channelCache.get(server.id, sessionKey(server))

        /** M832: a manual reload — the next load reads the service types and the channels from the server. */
        fun forgetSession(serverId: String) {
            serviceTypeCache.forget(serverId)
            channelCache.forget(serverId)
        }
    }

    // ---- public API ----

    suspend fun testConnection(): ConnectionResult = try {
        val resp = client.get(url("api/serverinfo"))
        when (resp.status.value) {
            200 -> ConnectionResult.Success(
                json.decodeFromString(resp.body<String>()),
                // M904 (issue #71): lists work through the redirect, but actions (POST) are not redirected
                httpsRedirect = !server.useHttps && resp.call.request.url.protocol.name == "https"
            )
            401, 403 -> ConnectionResult.AuthFailed(resp.status.value)
            else -> ConnectionResult.HttpError(resp.status.value)
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e   // M740
    } catch (e: Exception) {
        ConnectionResult.NetworkError(e.message ?: e::class.simpleName ?: "unknown")
    }

    /**
     * M504: channels + the types of their services.
     *
     * api/channel/grid returns only the UUIDs of the services in `services`, not their type,
     * so we fetch the types from api/mpegts/service/grid and pair them by UUID. HTSP
     * has it easier — it sends the type directly in channelAdd.
     *
     * If the service grid cannot be loaded (older server, limited rights),
     * the types stay empty and radio is recognized by the fallback based on tag names.
     */
    suspend fun channels(): List<Channel> {
        val list = apiGetAll("api/channel/grid", pageLimit = 1000).mapNotNull {
            decodeOrNull<Channel>(splitChannelNumber(it))
        }
        if (list.none { it.services.isNotEmpty() }) return remembered(list)
        // M715: HTSP does not send a channel without any service ("unplayable", htsp_server.c
        // htsp_user_access_channel); the HTTP grid does. The two modes now show the same channels.
        // (Only when the grid reports services at all — otherwise nothing is filtered.)
        return remembered(playableWithTypes(list.filter { it.services.isNotEmpty() }))
    }

    /** M832: see [recentChannels]. An empty answer is not kept. */
    private fun remembered(list: List<Channel>): List<Channel> {
        if (list.isNotEmpty()) channelCache.put(server.id, sessionKey(server), list)
        return list
    }

    private suspend fun playableWithTypes(list: List<Channel>): List<Channel> {
        // M832: the service grid is read once per server and half hour, not with every channel load
        val needed = list.flatMapTo(HashSet()) { it.services }
        val typeOf = runCatching {
            serviceTypeCache.get(server.id, sessionKey(server), needed) { serviceTypes() }
        }.onFailure { rethrowIfCancelled(it) }.getOrDefault(emptyMap())
        if (typeOf.isEmpty()) return list
        return list.map { ch ->
            val types = ch.services.mapNotNull { typeOf[it] }.filter { it.isNotBlank() }
            if (types.isEmpty()) ch else ch.copy(serviceTypes = types)
        }
    }

    /**
     * M504: service uuid -> its type ("Radio" / "TV").
     *
     * M691: the grid has no "dvb_servicetype_str" field — Tvheadend exposes the raw DVB service
     * type as the number `dvb_servicetype` and the user's override as `s_type_user`. The code
     * therefore always fell through to the service NAME, so over HTTP a radio station counted as
     * radio only if "radio" was in its name (stations without it landed among the TV channels,
     * HTSP was right). The decision now mirrors Tvheadend's own service_is_radio(): the override
     * wins, otherwise the DVB type through the same table as dvb_servicetype_lookup(). A service
     * whose type Tvheadend itself derives from the stream (IPTV, unknown DVB types) keeps the
     * previous name-based value, so nothing changes for those.
     */
    /**
     * M711: Tvheadend sends a channel number with a minor part as the STRING "5.1" (prop.c,
     * CHANNEL_SPLIT) and a plain number otherwise. Decoding "5.1" into Int failed and the whole
     * channel silently dropped out of the list. Split it into number + number_minor; 0 = no number.
     */
    private fun splitChannelNumber(o: JsonObject): JsonObject {
        val raw = (o["number"] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: return o
        val major = raw.substringBefore('.').trim().toLongOrNull()
        val minor = if (raw.contains('.')) raw.substringAfter('.').trim().toLongOrNull() ?: 0L else 0L
        val m = LinkedHashMap(o)
        if (major == null || major <= 0L) m.remove("number") else m["number"] = JsonPrimitive(major)
        if (minor > 0L) m["number_minor"] = JsonPrimitive(minor)
        return JsonObject(m)
    }

    private suspend fun serviceTypes(): Map<String, String> =
        apiGetAll("api/mpegts/service/grid", pageLimit = 1000).mapNotNull { o ->
            val uuid = (o["uuid"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val user = (o["s_type_user"] as? JsonPrimitive)?.content?.toIntOrNull()
            val dvb = (o["dvb_servicetype"] as? JsonPrimitive)?.content?.toIntOrNull()
            val type = when {
                user != null && user > 0 -> if (user == ST_RADIO) "Radio" else "TV"
                dvb == DVB_RADIO -> "Radio"
                dvb != null && dvb in DVB_TV -> "TV"
                // M711: an unknown type (IPTV, 0x0A advanced-codec radio, ...) — Tvheadend decides
                // from the elementary streams, which HTTP does not show. "radio" in the name still
                // counts; otherwise the type stays unknown and the tag names decide (before M711 the
                // service name itself was used as the type, which blocked the tag fallback).
                else -> if ((o["svcname"] as? JsonPrimitive)?.content?.contains("radio", ignoreCase = true) == true) "Radio" else null
            } ?: return@mapNotNull null
            uuid to type
        }.toMap()

    /**
     * M380: the server's stream profiles (api/profile/list). Returns the profile names
     * in the order from the server — including custom transcode profiles, so the app
     * no longer guesses the list from hardcoded values. The response has the shape
     * {"entries":[{"key":"<uuid>","val":"<name>"}, ...]}; I take "val".
     */
    suspend fun streamProfiles(htsp: Boolean = false): List<String> =
        // M715: htsp=1 = only the profiles usable for an HTSP subscription (api_profile.c)
        (apiGet("api/profile/list", if (htsp) mapOf("htsp" to "1") else emptyMap())["entries"] as? JsonArray)
            ?.mapNotNull { e ->
                (e as? JsonObject)?.get("val")
                    ?.let { it as? kotlinx.serialization.json.JsonPrimitive }
                    ?.content
            }
            ?.filter { it.isNotBlank() }
            ?.distinct()
            ?: emptyList()

    suspend fun tags(): List<ChannelTag> =
        apiGetAll("api/channeltag/grid", pageLimit = 200).mapNotNull { decodeOrNull<ChannelTag>(it) }

    /**
     * EPG of currently running programmes: dict channelUuid -> event.
     * The get_epg_now pattern from the plugin (mode=now).
     */
    /**
     * M511: EPG query parameters + language preference.
     *
     * `lang` determines which language variant of the title/description the server returns.
     * Without it, it uses the language set for the account, otherwise the system default — and
     * the client may then get a different version than, e.g., Kodi has.
     */
    private fun epgArgs(vararg pairs: Pair<String, String>): Map<String, String> {
        val m = LinkedHashMap<String, String>()
        pairs.forEach { m[it.first] = it.second }
        sk.tvhclient.shared.ClientIdent.lang3.takeIf { it.isNotBlank() }?.let { m["lang"] = it }
        return m
    }

    suspend fun epgNow(limit: Int = 5000): Map<String, EpgEvent> {
        val page = runCatching {
            gridPage(EpgEvent.serializer(), "api/epg/events/grid", epgArgs("mode" to "now", "limit" to limit.toString()))   // M832
        }.onFailure { rethrowIfCancelled(it) }.getOrNull() ?: return emptyMap()   // M832
        val out = mutableMapOf<String, EpgEvent>()
        for (ev in page.items) ev.channelUuid?.let { out[it] = ev }
        return out
    }

    /**
     * M720: every channel's programmes from now until [untilSec] (the live window, LiveEpg) — one
     * paged grid query with a server-side filter on the start time; ended events are never in the
     * grid (epg.c). At most [maxPages] pages as a safety net on a huge line-up.
     */
    suspend fun epgWindow(untilSec: Long, pageLimit: Int = 500, maxPages: Int = 60): List<EpgEvent> {
        val filter = "[{\"field\":\"start\",\"type\":\"numeric\",\"value\":$untilSec,\"comparison\":\"lt\"}]"
        val out = ArrayList<EpgEvent>()
        var start = 0
        for (page in 0 until maxPages) {
            val p = gridPage(EpgEvent.serializer(), "api/epg/events/grid", epgArgs(   // M832
                "filter" to filter,
                "start" to start.toString(),
                "limit" to pageLimit.toString(),
                "sort" to "start",
                "dir" to "ASC"
            ))
            if (!p.hasEntries) break
            out.addAll(p.items)
            val total = p.totalCount ?: 0
            start += p.rawCount
            if (p.rawCount < pageLimit || start >= total) break
        }
        return out
    }

    /**
     * M887: programmes whose title matches [pattern] (a regular expression, see EpgSearch) — with
     * [fulltext] also the subtitle, the summary and the description. The grid holds what runs now
     * and what is ahead; sorted by start, at most [limit].
     */
    suspend fun epgSearch(pattern: String, fulltext: Boolean, limit: Int): List<EpgEvent> =
        gridPage(EpgEvent.serializer(), "api/epg/events/grid", epgArgs(
            "title" to pattern,
            "fulltext" to (if (fulltext) "1" else "0"),
            "start" to "0",
            "limit" to limit.toString(),
            "sort" to "start",
            "dir" to "ASC"
        )).items

    /** M720: the given events by id (api/epg/events/load) — the comet feed loads what changed. */
    suspend fun epgLoad(ids: Collection<Long>): List<EpgEvent> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<EpgEvent>()
        ids.chunked(100).forEach { chunk ->
            // M832
            out.addAll(gridPage(EpgEvent.serializer(), "api/epg/events/load", epgArgs("eventId" to chunk.joinToString(",", "[", "]"))).items)
        }
        return out
    }

    /**
     * M720: one comet poll (the push channel of the web interface, comet.c). Without [boxid] the
     * server opens a mailbox and returns its id; with it the call waits up to 10 s for messages.
     * Needs the "Web interface" right — 401/403 come back as TvhHttpException (no retry).
     */
    suspend fun cometPoll(boxid: String?, immediate: Boolean): CometReply {
        val params = LinkedHashMap<String, String>()
        if (boxid != null) params["boxid"] = boxid
        if (immediate) params["immediate"] = "1"
        val data = apiGet("comet/poll", params)
        val id = (data["boxid"] as? JsonPrimitive)?.content
        val msgs = (data["messages"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()
        return CometReply(id, msgs)
    }

    class CometReply(val boxid: String?, val messages: List<JsonObject>)

    /**
     * EPG programme for a specific channel (daily grid). TVH api/epg/events/grid
     * can filter by channel uuid directly on the server (more efficient than
     * filtering the whole grid on the client as the plugin did). Sorted by start.
     */
    suspend fun epgForChannel(channelUuid: String, limit: Int = 500): List<EpgEvent> =
        epgForChannelLoad(channelUuid, limit).events

    /** Issue #119: the programmes of a channel, and whether no page failed ([complete]; the page limit may still cut them short). */
    class EpgLoad(val events: List<EpgEvent>, val complete: Boolean)

    /** [epgForChannel] that also tells a load with a failed page from a channel without a guide. */
    suspend fun epgForChannelLoad(channelUuid: String, limit: Int = 500): EpgLoad {
        // M711: paged — a long EPG (two weeks of short programmes) has more than one page; the
        // grid reports the total as totalCount (api_epg.c). At most 8 pages as a safety net.
        val all = ArrayList<EpgEvent>()
        var start = 0
        var complete = true
        for (page in 0 until 8) {
            val p = runCatching {
                gridPage(EpgEvent.serializer(), "api/epg/events/grid", epgArgs(   // M832
                    "channel" to channelUuid,
                    "start" to start.toString(),
                    "limit" to limit.toString(),
                    "sort" to "start",
                    "dir" to "ASC"
                ))
            }.onFailure { rethrowIfCancelled(it) }.getOrNull()   // M832
            // a failed page, or an answer that is not a grid: what has arrived so far is kept
            if (p == null || !p.hasEntries) { complete = false; break }
            all.addAll(p.items)
            val total = p.totalCount ?: 0
            start += p.rawCount
            if (p.rawCount < limit || start >= total) break
        }
        val events = all
            // M398-fix: some Tvheadend builds (e.g. 4.3~dev) ignore
            // the channel parameter and return the global grid — every channel would then
            // have an identical merged list with overlaps. We therefore always
            // filter the response by the event's channel (on correct servers a no-op;
            // events without a channelUuid are kept, we cannot judge them).
            .filter { it.channelUuid.isNullOrBlank() || it.channelUuid == channelUuid }
            .distinctBy { it.eventId ?: "${it.start}-${it.title}" }   // M738 (audit B16): was a literal key
            .sortedBy { it.start }
        return EpgLoad(events, complete)
    }

    /**
     * What runs on a channel at [nowSec]: the query of [epgForChannel] with a server-side filter on
     * the start time (as in [epgWindow]), so only the programmes that have started and not ended
     * come back — usually one, a few when they overlap — instead of the channel's whole guide.
     * One page; for the background radio's regular question (M895).
     */
    suspend fun epgNowForChannel(channelUuid: String, nowSec: Long, limit: Int = 20): List<EpgEvent> {
        val filter = "[{\"field\":\"start\",\"type\":\"numeric\",\"value\":${nowSec + 1},\"comparison\":\"lt\"}]"
        val p = runCatching {
            gridPage(EpgEvent.serializer(), "api/epg/events/grid", epgArgs(
                "channel" to channelUuid,
                "filter" to filter,
                "limit" to limit.toString(),
                // newest first: the running programme is at the top even on a server whose grid
                // also lists ended programmes
                "sort" to "start",
                "dir" to "DESC"
            ))
        }.onFailure { rethrowIfCancelled(it) }.getOrNull() ?: return emptyList()
        // M398-fix: as in epgForChannel, a server that ignores the channel parameter
        return p.items.filter { it.channelUuid.isNullOrBlank() || it.channelUuid == channelUuid }
            .sortedBy { it.start }
    }

    /**
     * Finished DVR recordings (grid_finished).
     * M710: plus the failed ones that still have a file (grid_failed, filesize > 0) — e.g. a
     * recording interrupted by a signal loss. HTSP has always listed them (state "completed"
     * with an error), HTTP hid them, so the same server showed a different archive.
     * Without the right to see failed recordings the second grid is simply empty.
     */
    suspend fun dvrFinished(): List<sk.tvhclient.shared.model.DvrEntry> =
        finishedWithFailed(emptyMap()).dedupByUuid()

    /**
     * M832: grid_finished plus the failed recordings that still have a file (see [dvrFinished]),
     * both with the same [extraParams] — shared by [dvrFinished] and [dvrFinishedSince].
     */
    private suspend fun finishedWithFailed(extraParams: Map<String, String>): List<sk.tvhclient.shared.model.DvrEntry> {
        val ok = gridAll(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/dvr/entry/grid_finished", pageLimit = 500, extraParams = extraParams)   // M832
        val failed = runCatching {
            gridAll(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/dvr/entry/grid_failed", pageLimit = 500, extraParams = extraParams)
                .filter { it.fileSize > 0 }
        }.onFailure { rethrowIfCancelled(it) }.getOrDefault(emptyList())   // M832
        return ok + failed
    }

    /** M832: a page of recordings and the total the server reports (the page size when it reports none). */
    private fun GridResult<sk.tvhclient.shared.model.DvrEntry>.withTotal(): Pair<List<sk.tvhclient.shared.model.DvrEntry>, Int> =
        items.dedupByUuid() to (total ?: items.size)

    /**
     * M792: one page of the finished recordings, newest first — "All recordings" with the archive
     * paged (ArchivePagePref). Returns the page and the total number of finished recordings.
     * Only grid_finished: the failed recordings that still have a file (see [dvrFinished]) come
     * from another grid and cannot be merged into the server's paging.
     */
    suspend fun dvrFinishedPage(start: Int, limit: Int): Pair<List<sk.tvhclient.shared.model.DvrEntry>, Int> =
        gridPage(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/dvr/entry/grid_finished", mapOf(   // M832
            "start" to start.toString(), "limit" to limit.toString(),
            "sort" to "start", "dir" to "DESC"
        )).withTotal()

    /**
     * M801: the finished recordings whose text [field] ("disp_title", "channelname") matches
     * [regex] (see [DvrSearchRegex]) — the search and "By channel" with the archive paged, run by
     * the server. Newest first, at most [limit]; also returns how many match in all.
     */
    suspend fun dvrFinishedMatching(field: String, regex: String, limit: Int): Pair<List<sk.tvhclient.shared.model.DvrEntry>, Int> {
        val filter = JsonArray(listOf(JsonObject(mapOf(
            "type" to JsonPrimitive("string"), "field" to JsonPrimitive(field), "value" to JsonPrimitive(regex)
        ))))
        return gridPage(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/dvr/entry/grid_finished", mapOf(   // M832
            "start" to "0", "limit" to limit.toString(), "sort" to "start", "dir" to "DESC",
            "filter" to json.encodeToString(JsonArray.serializer(), filter)
        )).withTotal()
    }

    /**
     * M792: the finished recordings that started after [sinceSec] (the server filters them) —
     * what the programme guide needs when the archive is paged. Like [dvrFinished], with the
     * failed ones that still have a file.
     */
    suspend fun dvrFinishedSince(sinceSec: Long): List<sk.tvhclient.shared.model.DvrEntry> {
        val filter = mapOf("filter" to """[{"type":"numeric","comparison":"gt","field":"start","value":$sinceSec}]""")
        // a server that ignores the filter returns everything: keep only what was asked for
        return finishedWithFailed(filter).filter { it.start > sinceSec }.dedupByUuid()
    }

    /**
     * M792: recordings by uuid (api/idnode/load in the grid form) — the ones being watched, which
     * may be older than what [dvrFinishedSince] returns. Unknown or deleted uuids are left out.
     */
    suspend fun dvrByUuids(uuids: List<String>): List<sk.tvhclient.shared.model.DvrEntry> {
        val clean = uuids.filter { u -> u.isNotBlank() && u.all { it.isLetterOrDigit() } }.distinct()
        val out = ArrayList<sk.tvhclient.shared.model.DvrEntry>()
        for (chunk in clean.chunked(40)) {
            out.addAll(gridPage(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/idnode/load", mapOf(   // M832
                "uuid" to chunk.joinToString(",", "[", "]") { "\"" + it + "\"" },
                "grid" to "1"
            )).items)
        }
        return out.filter { it.uuid.isNotBlank() && it.fileSize > 0 }.dedupByUuid()
    }

    /** Scheduled/in-progress recordings (grid_upcoming). */
    suspend fun dvrUpcoming(): List<sk.tvhclient.shared.model.DvrEntry> =
        gridAll(sk.tvhclient.shared.model.DvrEntry.serializer(), "api/dvr/entry/grid_upcoming", pageLimit = 500).dedupByUuid()   // M832

    /**
     * M472: POST to the JSON API. Tvheadend takes the parameters as form fields
     * (application/x-www-form-urlencoded) and returns a JSON object.
     */
    internal suspend fun apiPost(path: String, params: Map<String, String>): JsonObject {
        val resp = client.post(url(path)) {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(params.entries.joinToString("&") { (k, v) ->
                k.encodeURLParameter() + "=" + v.encodeURLParameter()
            })
        }
        val code = resp.status.value
        if (code != 200) throw TvhHttpException(code)
        val body = resp.body<String>()
        return if (body.isBlank()) JsonObject(emptyMap())
        else runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse { JsonObject(emptyMap()) }
    }

    /**
     * M471: the logged-in user's rights over HTTP.
     *
     * `api/access/whoami` was added in Tvheadend API v20 (2026-07) and returns
     * the rights of the current session including the `dvr` list. On older servers the
     * endpoint does not exist (404) — then we return UNKNOWN and offer
     * recording; if the user does not have the rights, the server refuses the call (403)
     * and we display the error.
     */
    suspend fun dvrAccess(): DvrAccess = try {
        val o = apiGet("api/access/whoami")
        fun strList(key: String): List<String> =
            (o[key] as? kotlinx.serialization.json.JsonArray)
                ?.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
                ?: emptyList()
        /**
         * M517: `api/access/whoami` returns the rights as NUMBERS (`"dvr":1,"admin":0`),
         * not as a list of strings nor as "true"/"false". Until now they were read only
         * as a list, so with an HTTP connection `canRecord` always came out false
         * and the record button did not show up at all. I take both shapes — older
         * TVH versions send a list, newer ones a number.
         */
        fun flag(key: String): Boolean {
            val p = o[key] as? kotlinx.serialization.json.JsonPrimitive ?: return false
            val c = p.content
            return c == "true" || (c.toIntOrNull() ?: 0) != 0
        }
        val dvrRights = strList("dvr")
        DvrAccess(
            // list (older TVH) or a flag as a number (newer)
            canRecord = if (dvrRights.isNotEmpty())
                dvrRights.any { it in setOf("basic", "htsp", "all", "all_rw") }
            else flag("dvr"),
            canSeeFailed = dvrRights.contains("failed") || flag("dvr"),
            isAdmin = flag("admin"),
            recordingLimit = 0,
            known = true
        )
    } catch (e: TvhHttpException) {
        // 404 = old server without whoami, 403 = no rights for this endpoint
        if (e.httpCode == 403) DvrAccess.DENIED else DvrAccess.UNKNOWN
    } catch (e: Throwable) {
        rethrowIfCancelled(e)   // M832
        DvrAccess.UNKNOWN
    }

    /** M472: DVR profiles (api/dvr/config/grid). */
    suspend fun dvrConfigs(): List<DvrConfig> = runCatching {
        apiGetAll("api/dvr/config/grid", pageLimit = 100).mapNotNull { o ->
            val uuid = (o["uuid"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: return@mapNotNull null
            val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: ""
            DvrConfig(uuid, name)
        }
    }.onFailure { rethrowIfCancelled(it) }.getOrElse { emptyList() }   // M832

    // ---- M696: recording rules (autorec / timerec) ----

    /** Rows of api/dvr/autorec/grid or api/dvr/timerec/grid as raw objects (the mapping is in HttpDvrService). */
    internal suspend fun ruleGrid(kind: String): List<JsonObject> =
        apiGetAll("api/dvr/$kind/grid", pageLimit = 500)

    /**
     * The value of a form field that Tvheadend reads with htsmsg_get_map() — the server
     * json-decodes a string field on demand (htsmsg_field_get_msg), which is how the web UI
     * sends `conf` (create) and `node` (idnode/save).
     */
    internal suspend fun apiPostJson(path: String, field: String, obj: JsonObject): JsonObject =
        apiPost(path, mapOf(field to json.encodeToString(JsonObject.serializer(), obj)))

    fun close() = client.close()
}

class TvhHttpException(val httpCode: Int) : Exception("HTTP $httpCode")
