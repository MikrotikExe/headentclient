package sk.tvhclient.shared.storage

import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Issue #83: a Keystore that is only unavailable for a moment must not cost the saved servers. */
class SecureSettingsFailureTest {
    private var stored = 0
    /** A new instance = a new process; the count itself is on the disk. */
    private fun appStart() = OpenFailureGuard({ stored }, { stored = it })

    @Test
    fun aGeneralKeystoreErrorIsNotPermanent() {
        val cause = KeyStoreException("System error")
        assertFalse(isUndecryptable(InvalidKeyException("Keystore operation failed", cause)))
        assertFalse(isUndecryptable(
            UnrecoverableKeyException("Failed to obtain information about key").apply { initCause(cause) }))
        assertFalse(isUndecryptable(ProviderException("Keystore not ready")))
        assertFalse(isUndecryptable(cause))
    }

    @Test
    fun tinksSelfTestOfTheKeystoreIsNotPermanent() {
        // AndroidKeystoreKmsClient.validateAead, run at every open
        assertFalse(isUndecryptable(KeyStoreException(
            "cannot use Android Keystore: encryption/decryption of non-empty message and empty aad returns an incorrect result")))
    }

    @Test
    fun dataThatCannotBeDecryptedIsPermanent() {
        assertTrue(isUndecryptable(AEADBadTagException()))
        assertTrue(isUndecryptable(BadPaddingException()))
        assertTrue(isUndecryptable(RuntimeException(AEADBadTagException())))
    }

    @Test
    fun manyFailedOpensInOneStartCountOnce() {
        val start = appStart()
        repeat(5) { assertFalse(start.failed()) }
        assertEquals(1, stored)
    }

    @Test
    fun theThirdFailedStartInARowGivesUp() {
        assertFalse(appStart().failed())
        assertFalse(appStart().failed())
        assertTrue(appStart().failed())
    }

    @Test
    fun aSuccessfulOpenStartsTheCountAgain() {
        appStart().failed()
        appStart().failed()
        appStart().clear()
        assertEquals(0, stored)
        assertFalse(appStart().failed())
    }
}
