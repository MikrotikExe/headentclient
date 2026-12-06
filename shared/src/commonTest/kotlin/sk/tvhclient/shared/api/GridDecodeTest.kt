package sk.tvhclient.shared.api

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import sk.tvhclient.shared.model.DvrEntry
import sk.tvhclient.shared.model.EpgEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * M832: a grid page decoded straight from the text must give exactly what the tree way gives —
 * for every page shape, including the ones the direct way cannot take (then it falls back).
 */
class GridDecodeTest {
    // the configuration of TvhApi (M399)
    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true; isLenient = true }

    private fun <T> both(ser: KSerializer<T>, text: String): Pair<GridResult<T>, Int> {
        var treeErrors = 0
        val tree = decodeGridTree(json, ser, json.parseToJsonElement(text).jsonObject) { treeErrors++ }
        var errors = 0
        val got = decodeGrid(json, ser, text) { errors++ }
        assertEquals(tree.items, got.items, text)
        assertEquals(tree.rawCount, got.rawCount, text)
        assertEquals(tree.objCount, got.objCount, text)
        assertEquals(tree.hasEntries, got.hasEntries, text)
        assertEquals(tree.total, got.total, text)
        assertEquals(tree.totalCount, got.totalCount, text)
        assertEquals(treeErrors, errors, text)
        return got to errors
    }

    @Test
    fun aCleanEpgPageIsDecodedDirectly() {
        val text = """{"totalCount":731,"entries":[
            {"eventId":101,"channelUuid":"aa","channelName":"One","start":1000,"stop":2000,"title":"News",
             "subtitle":"Evening","summary":"s","description":"d","genre":[32,33],"ageRating":12,
             "episodeOnscreen":"S01E02","nextEventId":102,"serieslinkUri":"crid://x","image":"imagecache/7",
             "channelIcon":"imagecache/1","widescreen":1,"hd":1},
            {"eventId":102,"channelUuid":"aa","start":2000,"stop":3000,"title":"Film"}]}"""
        // no fallback needed: unknown keys and nested values are skipped by the direct way too
        assertEquals(2, json.decodeFromString(GridPage.serializer(EpgEvent.serializer()), text).entries?.size)
        val (p, errors) = both(EpgEvent.serializer(), text)
        assertEquals(0, errors)
        assertEquals(2, p.items.size)
        assertEquals(731, p.totalCount)
        assertEquals(null, p.total)
        assertEquals(listOf(32, 33), p.items[0].genre)
        assertEquals(102L, p.items[0].nextEventId)
    }

    @Test
    fun aCleanDvrPageIsDecodedDirectly() {
        val text = """{"entries":[
            {"uuid":"u1","disp_title":"Film","disp_subtitle":"","disp_description":"x","channelname":"One",
             "channel":"cc","start":1000,"stop":2000,"start_real":990,"stop_real":2010,"start_extra":0,
             "stop_extra":0,"duration":1020,"filesize":123456789012,"status":"Completed OK",
             "sched_status":"completed","content_type":1,"errors":0,"config_name":"cfg",
             "playposition":30,"playcount":1,"files":[{"filename":"/a.ts","info":[{"type":1}]}],
             "title":{"slk":"Film"},"owner":"u"},
            {"uuid":"u2","disp_title":"Other","start":5,"stop":6,"filesize":0}],"total":2}"""
        assertEquals(2, json.decodeFromString(GridPage.serializer(DvrEntry.serializer()), text).entries?.size)
        val (p, errors) = both(DvrEntry.serializer(), text)
        assertEquals(0, errors)
        assertEquals(2, p.total)
        assertEquals(listOf("u1", "u2"), p.items.map { it.uuid })
        assertEquals(123456789012L, p.items[0].fileSize)
    }

    @Test
    fun typesTheServerSometimesChangesGiveTheSameResult() {
        // M399: number <-> string, null for a field with a default, quoted counters
        both(EpgEvent.serializer(), """{"totalCount":"3","entries":[
            {"eventId":"101","channelUuid":"aa","start":"1000","stop":2000,"title":null,"ageRating":"12","genre":["16"]},
            {"eventId":null,"channelUuid":null,"start":1,"stop":2,"title":123,"subtitle":true},
            {}]}""").let { (p, errors) ->
            assertEquals(0, errors)
            assertEquals(3, p.items.size)
            assertEquals(101L, p.items[0].eventId)
            assertEquals("", p.items[0].title)
        }
        both(DvrEntry.serializer(), """{"total":"2","entries":[
            {"uuid":"u1","start":"10","filesize":"77","errors":null,"channelname":5},
            {"uuid":"u2","playcount":null}]}""")
    }

    @Test
    fun oneBadEntryDoesNotDropThePage() {
        // M399: the direct way fails on the page, the tree way keeps the good entries and reports the bad one
        val (p, errors) = both(EpgEvent.serializer(), """{"totalCount":3,"entries":[
            {"eventId":1,"start":1,"stop":2,"title":"ok"},
            {"eventId":2,"start":"soon","stop":2,"title":"bad start"},
            {"eventId":3,"start":3,"stop":4,"title":{"eng":"an object"}},
            {"eventId":4,"start":5,"stop":6,"title":"ok too"}]}""")
        assertEquals(2, errors)
        assertEquals(listOf(1L, 4L), p.items.map { it.eventId })
        assertEquals(4, p.rawCount)
        assertEquals(4, p.objCount)
        val (d, dErrors) = both(DvrEntry.serializer(), """{"total":2,"entries":[
            {"uuid":"u1","filesize":[1]},{"uuid":"u2","filesize":9}]}""")
        assertEquals(1, dErrors)
        assertEquals(listOf("u2"), d.items.map { it.uuid })
        assertEquals(2, d.objCount)
    }

    @Test
    fun entriesThatAreNotObjectsAreCountedButSkipped() {
        val (p, _) = both(EpgEvent.serializer(), """{"totalCount":4,"entries":[
            {"eventId":1,"start":1,"stop":2}, null, "x", 7, [1], {"eventId":2,"start":3,"stop":4}]}""")
        assertEquals(listOf(1L, 2L), p.items.map { it.eventId })
        assertEquals(6, p.rawCount)
        assertEquals(2, p.objCount)
    }

    @Test
    fun missingOrOddEnvelopeFields() {
        both(EpgEvent.serializer(), """{}""").let { (p, _) ->
            assertFalse(p.hasEntries); assertEquals(0, p.rawCount); assertEquals(null, p.totalCount)
        }
        both(EpgEvent.serializer(), """{"entries":null,"totalCount":null,"total":null}""").let { (p, _) -> assertFalse(p.hasEntries) }
        both(EpgEvent.serializer(), """{"entries":[],"totalCount":0}""").let { (p, _) ->
            assertTrue(p.hasEntries); assertEquals(0, p.totalCount)
        }
        both(EpgEvent.serializer(), """{"entries":{"a":1},"totalCount":5}""").let { (p, _) -> assertFalse(p.hasEntries) }
        both(DvrEntry.serializer(), """{"entries":[{"uuid":"u"}],"total":1.5}""").let { (p, _) -> assertEquals(null, p.total) }
        both(DvrEntry.serializer(), """{"entries":[{"uuid":"u"}],"total":"many"}""").let { (p, _) -> assertEquals(null, p.total) }
        both(DvrEntry.serializer(), """{"entries":[{"uuid":"u"}],"total":99999999999}""")
        both(EpgEvent.serializer(), """{"entries":[{"eventId":1}],"totalCount":2.0}""")
        both(EpgEvent.serializer(), """{"entries":[{"eventId":1}],"totalCount":true,"other":{"deep":[1,{"x":null}]}}""")
    }

    @Test
    fun aBrokenAnswerStillThrows() {
        assertFailsWith<Exception> { decodeGrid(json, EpgEvent.serializer(), """{"entries":[{"eventId":1}""") }
        assertFailsWith<Exception> { decodeGrid(json, EpgEvent.serializer(), """<html>401</html>""") }
        assertFailsWith<Exception> { decodeGrid(json, EpgEvent.serializer(), """[1,2]""") }
        assertFailsWith<Exception> { decodeGrid(json, EpgEvent.serializer(), "") }
    }
}
