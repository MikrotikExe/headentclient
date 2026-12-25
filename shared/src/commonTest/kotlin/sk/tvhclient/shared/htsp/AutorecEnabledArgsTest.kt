package sk.tvhclient.shared.htsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Issue #82: the switch of a rule over HTSP sends the enabled state and the server's current channel. */
class AutorecEnabledArgsTest {
    private val rules = listOf(
        mapOf<String, Any?>("id" to "a", "title" to "News", "channel" to 42L, "start" to 1080L, "startWindow" to 1380L),
        mapOf<String, Any?>("id" to "b", "title" to "Film")
    )

    @Test
    fun onlyTheStateAndTheChannelAreSent() {
        assertEquals(mapOf<String, Any?>("id" to "a", "enabled" to 0L, "channelId" to 42L), autorecEnabledArgs(rules, "a", false))
        assertEquals(mapOf<String, Any?>("id" to "b", "enabled" to 1L, "channelId" to -1L), autorecEnabledArgs(rules, "b", true))
    }

    @Test
    fun aRuleDeletedMeanwhileIsNotSent() {
        assertNull(autorecEnabledArgs(rules, "gone", true))
    }
}
