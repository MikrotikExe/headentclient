package sk.tvhclient.shared.net

import kotlin.test.Test
import kotlin.test.assertEquals

/** M868 (issue #51): the order of the addresses tried for one server name. */
class ConnectTargetsTest {
    private val v6 = "2001:db8::10"
    private val v4 = "192.0.2.10"

    @Test fun ipLiteralIsTriedAsItIs() {
        assertEquals(listOf("192.0.2.7"), ConnectTargets.order("192.0.2.7", listOf(v6, v4), null))
        assertEquals(listOf("2001:db8::7"), ConnectTargets.order("2001:db8::7", emptyList(), v4))
    }

    @Test fun everyResolvedAddressInSystemOrder() {
        assertEquals(listOf(v6, v4), ConnectTargets.order("tv.example.org", listOf(v6, v4, v6), null))
    }

    @Test fun lastWorkingAddressGoesFirst() {
        assertEquals(listOf(v4, v6), ConnectTargets.order("tv.example.org", listOf(v6, v4), v4))
    }

    @Test fun rememberedAddressNoLongerResolvedIsIgnored() {
        assertEquals(listOf(v6, v4), ConnectTargets.order("tv.example.org", listOf(v6, v4), "198.51.100.1"))
    }

    @Test fun unresolvedNameIsLeftToTheSocket() {
        assertEquals(listOf("tv.example.org"), ConnectTargets.order("tv.example.org", emptyList(), v4))
    }
}
