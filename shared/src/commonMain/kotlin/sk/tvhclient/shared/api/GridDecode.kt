package sk.tvhclient.shared.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject

/** M832: a grid answer of the JSON API as the server sends it ({"entries":[...],"total":N} or "totalCount"). */
@Serializable
internal class GridPage<T>(
    val entries: List<T>? = null,
    val total: Int? = null,
    val totalCount: Int? = null
)

/**
 * M832: one decoded grid page.
 * [items] = the entries that could be decoded, [rawCount] = the length of the "entries" array as
 * sent, [objCount] = how many of them were JSON objects (decodable or not), [hasEntries] = the
 * answer had an "entries" array at all; [total] / [totalCount] = the server's counters, null when
 * absent or not a whole number.
 */
internal class GridResult<T>(
    val items: List<T>,
    val rawCount: Int,
    val objCount: Int,
    val hasEntries: Boolean,
    val total: Int?,
    val totalCount: Int?
)

/**
 * M832: decodes a grid page straight from the text — the two heaviest grids (EPG events, DVR
 * entries) used to go text -> JSON tree -> objects, so a page of 500 programmes lived twice.
 *
 * The direct way only counts when the WHOLE page decodes. On any error (one entry with a field of
 * an unexpected type is enough) the page is decoded the old way, entry by entry from the tree
 * ([decodeGridTree]), so one bad entry still does not drop the page (M399) and it is still
 * reported through [onEntryError].
 */
internal fun <T> decodeGrid(
    json: Json,
    ser: KSerializer<T>,
    text: String,
    onEntryError: (Throwable) -> Unit = {}
): GridResult<T> {
    val direct = try {
        json.decodeFromString(GridPage.serializer(ser), text)
    } catch (_: Exception) {
        null
    }
    if (direct != null) {
        val e = direct.entries
        return GridResult(e ?: emptyList(), e?.size ?: 0, e?.size ?: 0, e != null, direct.total, direct.totalCount)
    }
    return decodeGridTree(json, ser, json.parseToJsonElement(text).jsonObject, onEntryError)
}

/** M832: the tree way — what every grid reader did before, kept as the fallback of [decodeGrid]. */
internal fun <T> decodeGridTree(
    json: Json,
    ser: KSerializer<T>,
    data: JsonObject,
    onEntryError: (Throwable) -> Unit = {}
): GridResult<T> {
    val entries = data["entries"] as? JsonArray
    val items = ArrayList<T>(entries?.size ?: 0)
    var objects = 0
    entries?.forEach { el ->
        val obj = el as? JsonObject ?: return@forEach
        objects++
        try { items.add(json.decodeFromJsonElement(ser, obj)) }
        catch (t: Throwable) { onEntryError(t) }
    }
    return GridResult(
        items = items,
        rawCount = entries?.size ?: 0,
        objCount = objects,
        hasEntries = entries != null,
        total = (data["total"] as? JsonPrimitive)?.let { runCatching { it.int }.getOrNull() },
        totalCount = (data["totalCount"] as? JsonPrimitive)?.content?.toIntOrNull()
    )
}
