package sk.tvhclient.shared.api

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import sk.tvhclient.shared.model.DupDetect
import sk.tvhclient.shared.model.DvrAutorec
import sk.tvhclient.shared.model.DvrTimerec
import sk.tvhclient.shared.model.TvhServer
import sk.tvhclient.shared.model.autorecAround
import sk.tvhclient.shared.model.autorecWindowToSend
import sk.tvhclient.shared.model.resetToDefaultProfile
import sk.tvhclient.shared.model.formatHm
import sk.tvhclient.shared.model.maskToWeekdays
import sk.tvhclient.shared.model.parseHm
import sk.tvhclient.shared.model.weekdaysToMask

/**
 * M472: recording over the HTTP JSON API — used when the app does not go through HTSP.
 *
 * The endpoints require the ACCESS_RECORDER right, so the server enforces the rights itself;
 * `access()` only serves to keep the user from being shown something
 * the server will refuse.
 */
class HttpDvrService(private val server: TvhServer) : DvrService {

    private val api = TvhApi(server)

    /** M738 (audit B19): the HTTP client of this service (DvrController keeps one service per server). */
    fun close() = api.close()

    override suspend fun access(): DvrAccess = api.dvrAccess()

    /**
     * M486: the HTTP API wants the profile's uuid, but the app stores the name (HTSP takes
     * the name). We therefore translate the name to a uuid; if the profile is not found on
     * the server, we would rather send nothing and let the server decide than record
     * into someone else's profile.
     */
    private suspend fun configUuidByName(name: String): String? = runCatching {
        api.dvrConfigs().firstOrNull { it.name.equals(name, ignoreCase = true) }?.uuid
    }.onFailure { rethrowIfCancelled(it) }.getOrNull()   // M832

    override suspend fun recordEvent(eventId: Long, configId: String?): DvrResult = try {
        // M487: without a chosen profile we send nothing and let the server decide
        // — the same as the HTSP path. Until M486 the FIRST profile from the list was taken here,
        // which is the order from api/dvr/config/grid, not the server's default.
        val cfg = if (configId.isNullOrBlank()) null else configUuidByName(configId)
        val params = HashMap<String, String>()
        params["event_id"] = eventId.toString()
        // M689: config_uuid is MANDATORY in this form of the call — Tvheadend
        // (api_dvr_entry_create_from_single) returns EINVAL = HTTP 400 without it, so since M487
        // recording over HTTP failed whenever no profile was chosen. An empty value is what "let the
        // server decide" means: dvr_config_find_by_list("") finds no profile by uuid or name and
        // falls back to the first profile the user is allowed, or to the server default.
        params["config_uuid"] = cfg ?: ""
        val resp = api.apiPost("api/dvr/entry/create_by_event", params)
        // M710: Tvheadend answers 200 even when it created nothing (unknown event, no profile);
        // only a response with the new entry's uuid means success (api_dvr_entry_create_by_event)
        val created = when (val u = resp["uuid"]) {
            is JsonArray -> u.firstOrNull()?.let { (it as? JsonPrimitive)?.content }
            is JsonPrimitive -> u.content
            else -> null
        }?.takeIf { it.isNotBlank() }
        if (created != null) DvrResult(true, id = created)
        else DvrResult.fail("The server did not create the recording (programme not found)")
    } catch (e: TvhHttpException) {
        DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    override suspend fun cancel(id: String): DvrResult = try {
        api.apiPost("api/dvr/entry/cancel", mapOf("uuid" to id))
        DvrResult.OK
    } catch (e: TvhHttpException) {
        DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    override suspend fun stop(id: String): DvrResult = try {   // M710
        api.apiPost("api/dvr/entry/stop", mapOf("uuid" to id))
        DvrResult.OK
    } catch (e: TvhHttpException) {
        // a server without dvr/entry/stop (404): the old way, so stopping still works
        if (e.httpCode == 404) cancel(id) else DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    override suspend fun delete(id: String): DvrResult = try {
        api.apiPost("api/dvr/entry/remove", mapOf("uuid" to id))
        DvrResult.OK
    } catch (e: TvhHttpException) {
        DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    override suspend fun setPlayPosition(id: String, positionSec: Long, watched: Boolean, knownPlayCount: Long): DvrResult = try {   // M796
        val node = HashMap<String, JsonElement>()
        node["uuid"] = JsonPrimitive(id)
        node["playposition"] = JsonPrimitive(if (watched) 0L else positionSec.coerceIn(0L, Int.MAX_VALUE.toLong()))
        if (watched) node["playcount"] = JsonPrimitive(knownPlayCount.coerceAtLeast(0L) + 1)
        api.apiPostJson("api/idnode/save", "node", JsonObject(node))
        DvrResult.OK
    } catch (e: TvhHttpException) {
        DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    // ---- M696: recording rules over the JSON API ----
    //
    // Field ids are the idnode class properties (dvr_autorec.c / dvr_timerec.c): the grid returns
    // them, api/dvr/<kind>/create takes them in `conf`, api/idnode/save in `node` (with `uuid`),
    // api/idnode/delete takes `uuid`. Times are "HH:MM" strings ("Any" = -1), weekdays a list 1..7,
    // config_name the profile uuid.

    private fun str(o: JsonObject, k: String): String =
        (o[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: ""
    private fun int(o: JsonObject, k: String, def: Int): Int =
        (o[k] as? JsonPrimitive)?.content?.toIntOrNull() ?: def
    private fun bool(o: JsonObject, k: String, def: Boolean): Boolean =
        (o[k] as? JsonPrimitive)?.content?.let { it == "true" || it == "1" } ?: def
    private fun days(o: JsonObject): Int {
        val arr = o["weekdays"] as? JsonArray ?: return DvrAutorec.ALL_DAYS
        val list = arr.mapNotNull { (it as? JsonPrimitive)?.content?.toIntOrNull() }
        // M715: an empty list is "no day" on the server (dvr_autorec.c: weekdays 0 never matches),
        // not "every day" — shown as it is, so the rule does not look active when it is not
        return if (list.isEmpty()) 0 else weekdaysToMask(list)
    }

    private suspend fun configs(): List<DvrConfig> = runCatching { api.dvrConfigs() }.onFailure { rethrowIfCancelled(it) }.getOrDefault(emptyList())   // M832
    private fun List<DvrConfig>.nameOf(uuid: String) = firstOrNull { it.uuid == uuid }?.name ?: ""
    private fun List<DvrConfig>.uuidOf(name: String) =
        firstOrNull { it.name.equals(name, ignoreCase = true) }?.uuid

    override suspend fun autorecs(): List<DvrAutorec> {
        val cfg = configs()
        return api.ruleGrid("autorec").map { o ->
            DvrAutorec(
                id = str(o, "uuid"),
                enabled = bool(o, "enabled", true),
                name = str(o, "name"),
                title = str(o, "title"),
                channelUuid = str(o, "channel"),
                daysOfWeek = days(o),
                startMin = autorecAround(parseHm(str(o, "start")), parseHm(str(o, "start_window"))),   // M700
                startAfterRead = parseHm(str(o, "start")),           // issue #82
                startBeforeRead = parseHm(str(o, "start_window")),
                dupDetect = int(o, "record", DupDetect.ALL),
                configName = cfg.nameOf(str(o, "config_name")),
                configNameRead = if (cfg.isEmpty()) null else cfg.nameOf(str(o, "config_name")),   // M710
                comment = str(o, "comment"),
                serieslink = str(o, "serieslink"),   // M704
                directory = str(o, "directory")       // M705
            )
        }
    }

    override suspend fun timerecs(): List<DvrTimerec> {
        val cfg = configs()
        return api.ruleGrid("timerec").map { o ->
            DvrTimerec(
                id = str(o, "uuid"),
                enabled = bool(o, "enabled", true),
                name = str(o, "name"),
                title = str(o, "title"),
                channelUuid = str(o, "channel"),
                daysOfWeek = days(o),
                startMin = parseHm(str(o, "start")).coerceAtLeast(0),
                stopMin = parseHm(str(o, "stop")).coerceAtLeast(0),
                configName = cfg.nameOf(str(o, "config_name")),
                configNameRead = if (cfg.isEmpty()) null else cfg.nameOf(str(o, "config_name")),   // M710
                comment = str(o, "comment"),
                directory = str(o, "directory")   // M705
            )
        }
    }

    private fun weekdaysJson(mask: Int) = JsonArray(maskToWeekdays(mask).map { JsonPrimitive(it) })

    private suspend fun autorecNode(a: DvrAutorec, withUuid: Boolean): JsonObject {
        val m = LinkedHashMap<String, JsonElement>()
        if (withUuid) m["uuid"] = JsonPrimitive(a.id)
        m["enabled"] = JsonPrimitive(a.enabled)
        m["name"] = JsonPrimitive(a.name)
        m["title"] = JsonPrimitive(a.title)
        m["channel"] = JsonPrimitive(a.channelUuid)
        m["weekdays"] = weekdaysJson(a.daysOfWeek)
        // M700: "start after" / "start before" = ±15 min around the chosen time, "" = any
        // (the setter treats a non-digit value as -1); not sent when the time was not changed (issue #82)
        autorecWindowToSend(a)?.let { (after, before) ->
            m["start"] = JsonPrimitive(formatHm(after))
            m["start_window"] = JsonPrimitive(formatHm(before))
        }
        m["record"] = JsonPrimitive(a.dupDetect)
        m["comment"] = JsonPrimitive(a.comment)
        if (a.serieslink.isNotBlank()) m["serieslink"] = JsonPrimitive(a.serieslink)   // M704
        m["directory"] = JsonPrimitive(a.directory.trim())   // M705
        if (a.configName.isNotBlank()) configs().uuidOf(a.configName)?.let { m["config_name"] = JsonPrimitive(it) }
        // M710: "" = the default profile (config_name setter -> dvr_config_find_by_name_default)
        else if (withUuid && resetToDefaultProfile(a.configName, a.configNameRead)) m["config_name"] = JsonPrimitive("")
        return JsonObject(m)
    }

    private suspend fun timerecNode(a: DvrTimerec, withUuid: Boolean): JsonObject {
        val m = LinkedHashMap<String, JsonElement>()
        if (withUuid) m["uuid"] = JsonPrimitive(a.id)
        m["enabled"] = JsonPrimitive(a.enabled)
        m["name"] = JsonPrimitive(a.name)
        m["title"] = JsonPrimitive(a.title)
        m["channel"] = JsonPrimitive(a.channelUuid)
        m["weekdays"] = weekdaysJson(a.daysOfWeek)
        m["start"] = JsonPrimitive(formatHm(a.startMin))
        m["stop"] = JsonPrimitive(formatHm(a.stopMin))
        m["comment"] = JsonPrimitive(a.comment)
        m["directory"] = JsonPrimitive(a.directory.trim())   // M705
        if (a.configName.isNotBlank()) configs().uuidOf(a.configName)?.let { m["config_name"] = JsonPrimitive(it) }
        // M710: "" = the default profile (config_name setter -> dvr_config_find_by_name_default)
        else if (withUuid && resetToDefaultProfile(a.configName, a.configNameRead)) m["config_name"] = JsonPrimitive("")
        return JsonObject(m)
    }

    private suspend fun run(block: suspend () -> JsonObject): DvrResult = try {
        val r = block()
        DvrResult(true, id = str(r, "uuid").ifBlank { null })
    } catch (e: TvhHttpException) {
        DvrResult.fail(httpMessage(e.httpCode))
    } catch (e: Throwable) { rethrowIfCancelled(e); DvrResult.fail(e.message) }   // M832

    override suspend fun addAutorec(rule: DvrAutorec) =
        run { api.apiPostJson("api/dvr/autorec/create", "conf", autorecNode(rule, withUuid = false)) }

    override suspend fun updateAutorec(rule: DvrAutorec) =
        run { api.apiPostJson("api/idnode/save", "node", autorecNode(rule, withUuid = true)) }

    // idnode/save changes only the fields it is given (prop_write_values)
    override suspend fun setAutorecEnabled(rule: DvrAutorec, enabled: Boolean) = run {
        api.apiPostJson("api/idnode/save", "node", JsonObject(mapOf(
            "uuid" to JsonPrimitive(rule.id), "enabled" to JsonPrimitive(enabled))))
    }

    override suspend fun deleteAutorec(id: String) =
        run { api.apiPost("api/idnode/delete", mapOf("uuid" to id)) }

    override suspend fun addTimerec(rule: DvrTimerec) =
        run { api.apiPostJson("api/dvr/timerec/create", "conf", timerecNode(rule, withUuid = false)) }

    override suspend fun updateTimerec(rule: DvrTimerec) =
        run { api.apiPostJson("api/idnode/save", "node", timerecNode(rule, withUuid = true)) }

    override suspend fun deleteTimerec(id: String) =
        run { api.apiPost("api/idnode/delete", mapOf("uuid" to id)) }

    private fun httpMessage(code: Int): String = when (code) {
        403 -> "User is not allowed to record"
        401 -> "Invalid credentials"
        404 -> "The server does not support this function"
        else -> "The server replied with error $code"
    }
}
