package sk.tvhclient.shared.storage

import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #83: when the storage with all servers is thrown away, and above all when it is not. */
class OpenOrResetTest {
    private val down = KeyStoreException("Keystore operation failed")
    private val badTag = AEADBadTagException()

    private var stored = 0
    private var guard = newGuard()
    private var wiped = 0
    private var opens = 0
    private var keystoreOk = true
    private val acceptedNoKey = ArrayList<Boolean>()

    private fun newGuard() = OpenFailureGuard({ stored }, { stored = it })

    /** Opens with [errors] in turn (null = it opens); after a wipe it always opens. */
    private fun run(vararg errors: Throwable?): String = openOrReset(
        guard = guard,
        open = { accept ->
            acceptedNoKey += accept
            val e = if (wiped > 0) null else errors.getOrElse(opens) { errors.last() }
            opens++
            if (e != null) throw e
            if (wiped > 0) "new" else "servers"
        },
        keystoreWorks = { keystoreOk },
        wipe = { wiped++ },
        pause = {}
    )

    private fun appStart() { guard = newGuard(); opens = 0 }

    @Test
    fun aShortOutageIsRetried() {
        assertEquals("servers", run(down, down, null))
        assertEquals(0, wiped)
    }

    @Test
    fun aMissingKeyIsBelievedOnlyAtTheLastAttempt() {
        assertFailsWith<KeyStoreException> { run(down) }
        assertEquals(listOf(false, false, true), acceptedNoKey)
    }

    @Test
    fun aLongOutageInOneStartKeepsTheServers() {
        repeat(5) { opens = 0; assertFailsWith<KeyStoreException> { run(down) } }
        assertEquals(0, wiped)
        assertEquals("servers", run(null))
    }

    @Test
    fun anOutageOverManyStartsKeepsTheServers() {
        keystoreOk = false
        repeat(6) { appStart(); assertFailsWith<KeyStoreException> { run(down) } }
        assertEquals(0, wiped)
        keystoreOk = true
        appStart()
        assertEquals("servers", run(null))
        assertEquals(0, stored)
    }

    @Test
    fun aKeystoreThatHasJustComeBackGetsOneMoreTry() {
        stored = 2
        assertEquals("servers", run(down, down, down, null))
        assertEquals(0, wiped)
        assertEquals(0, stored)
    }

    @Test
    fun aStorageThatNeverOpensIsResetAtTheThirdStart() {
        repeat(2) { appStart(); assertFailsWith<KeyStoreException> { run(down) } }
        assertEquals(0, wiped)
        appStart()
        assertEquals("new", run(down))
        assertEquals(1, wiped)
        assertEquals(0, stored)
    }

    @Test
    fun dataThatCannotBeDecryptedIsResetAtOnce() {
        assertEquals("new", run(badTag))
        assertEquals(1, wiped)
    }

    @Test
    fun oneBadSelfTestOfTheKeystoreIsNotBelieved() {
        assertEquals("servers", run(badTag, null))
        assertEquals(0, wiped)
    }

    @Test
    fun undecryptableIsNotBelievedWhileTheKeystoreMisbehaves() {
        keystoreOk = false
        repeat(4) { appStart(); assertFailsWith<AEADBadTagException> { run(badTag) } }
        assertEquals(0, wiped)
        assertFalse(stored > 0)
    }

    @Test
    fun aKeyThatIsReallyGoneIsResetAtTheFirstStart() {
        // no key twice, then a new key that does not fit the old file
        assertEquals("new", run(down, down, badTag))
        assertTrue(wiped == 1)
    }
}
