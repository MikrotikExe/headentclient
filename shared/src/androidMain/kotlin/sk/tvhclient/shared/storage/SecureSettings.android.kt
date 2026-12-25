package sk.tvhclient.shared.storage

import android.annotation.SuppressLint
import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.russhwolf.settings.Settings
import com.russhwolf.settings.SharedPreferencesSettings

/**
 * Holds the application context for the shared module.
 * It is initialised in Application.onCreate() by calling initSecureStorage(this).
 */
@SuppressLint("StaticFieldLeak")
object AppContextHolder {
    lateinit var context: Context
}

fun initSecureStorage(context: Context) {
    AppContextHolder.context = context.applicationContext
}

private const val SECURE_PREFS = "tvh_secure_prefs"
private const val MASTER_KEY_ALIAS = MasterKey.DEFAULT_MASTER_KEY_ALIAS
/** M737: plain prefs counting app starts at which the secure storage could not be opened. */
private const val INIT_GUARD = "tvh_secure_guard"
private const val KEY_FAILS = "fails"

/**
 * Counts the app starts in a row at which the storage could not be opened (M737).
 *
 * Issue #83: one start opens the storage several times (the warm-up thread, MainActivity, the first
 * screen) and each failure used to count, so a Keystore outage of a few seconds in ONE start was
 * enough to wipe every server. An instance lives as long as the process and counts once.
 */
internal class OpenFailureGuard(private val load: () -> Int, private val save: (Int) -> Unit) {
    private var counted = false

    /** Records a failed open; true = it has failed at [MAX_STARTS] starts in a row, so give up. */
    fun failed(): Boolean {
        if (counted) return false
        counted = true
        val starts = load() + 1
        save(starts)
        return starts >= MAX_STARTS
    }

    fun clear() { if (load() != 0) save(0) }

    companion object { const val MAX_STARTS = 3 }
}

private val openGuard by lazy {
    val prefs = AppContextHolder.context.getSharedPreferences(INIT_GUARD, Context.MODE_PRIVATE)
    OpenFailureGuard({ prefs.getInt(KEY_FAILS, 0) }, { prefs.edit().putInt(KEY_FAILS, it).commit() })
}

/**
 * Issue #83: MasterKey.Builder makes a NEW key when containsAlias is false, and Android 12+ answers
 * false for any Keystore error as well. The new key would replace the one the file was written with
 * and the file really could not be decrypted any more. With a file in place the key is therefore
 * loaded first: getKey reports such an error, and it is then handled as a transient failure.
 * Up to Android 11 getKey returns null for an error too, so "no key" is believed only at the last
 * attempt ([acceptNoKey]).
 */
private fun checkKeyReadable(ctx: Context, acceptNoKey: Boolean) {
    // .bak = a write was interrupted; Android restores the file from it
    val file = java.io.File(ctx.dataDir, "shared_prefs/$SECURE_PREFS.xml")
    if (!file.exists() && !java.io.File(file.path + ".bak").exists()) return
    val key = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(MASTER_KEY_ALIAS, null)
    if (key == null && !acceptNoKey) throw java.security.KeyStoreException("no master key for the existing storage")
}

/**
 * Issue #83: does the Keystore work at all right now? Tried with a key of its own. While it does not,
 * wiping would cost the servers and the new storage could not be created either.
 */
private fun keystoreWorks(): Boolean = runCatching {
    val alias = "tvh_keystore_probe"
    val spec = android.security.keystore.KeyGenParameterSpec.Builder(
        alias, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
        .build()
    val key = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore").apply { init(spec) }.generateKey()
    val plain = ByteArray(16) { it.toByte() }
    val enc = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(javax.crypto.Cipher.ENCRYPT_MODE, key) }
    val data = enc.doFinal(plain)
    val dec = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(javax.crypto.Cipher.DECRYPT_MODE, key, javax.crypto.spec.GCMParameterSpec(128, enc.iv))
    }
    check(dec.doFinal(data).contentEquals(plain))
    runCatching { java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias) }
}.isSuccess

private fun buildEncrypted(ctx: Context, acceptNoKey: Boolean = true): Settings {
    checkKeyReadable(ctx, acceptNoKey)
    val masterKey = MasterKey.Builder(ctx)
        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
        .build()
    val prefs = EncryptedSharedPreferences.create(
        ctx,
        SECURE_PREFS,
        masterKey,
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )
    return SharedPreferencesSettings(prefs)
}

/**
 * M512: encrypted storage resilient against the loss of the key.
 *
 * The key lives in the Android Keystore and is bound to the installation. When the app
 * is reinstalled (or the encrypted file comes back from Android's automatic
 * backup while the key is already a new one), decryption throws AEADBadTagException —
 * and since the storage is created in Application.onCreate, the app crashed before
 * the first screen and could only be revived by clearing its data.
 *
 * On such a mismatch we therefore throw away both the corrupted file and the key and create a clean
 * storage. The price is the loss of the stored server passwords — but that is the only
 * possible outcome once there is nothing left to decrypt them with, and it is infinitely better
 * than an app that cannot be started.
 */
actual fun createSecureSettings(): Settings {
    val ctx = AppContextHolder.context
    return openOrReset(
        guard = openGuard,
        open = { acceptNoKey -> buildEncrypted(ctx, acceptNoKey) },
        keystoreWorks = ::keystoreWorks,
        wipe = {
            runCatching {
                ctx.getSharedPreferences(SECURE_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
            }
            runCatching { ctx.deleteSharedPreferences(SECURE_PREFS) }
            runCatching {
                java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    .deleteEntry(MASTER_KEY_ALIAS)
            }
        },
        pause = { ms -> runCatching { Thread.sleep(ms) } }
    )
}

/**
 * Opens the storage, or decides that it has to be thrown away ([wipe]) and started anew.
 *
 * M737 (audit K12): only a failure that really means "cannot be decrypted any more" wipes the
 * storage. Until then ANY exception did — also a Keystore that is not ready yet right after boot
 * (KeyStoreException / ProviderException / a binder timeout, seen on TV boxes with autostart),
 * and since the file holds the whole server list, every server vanished silently and for good.
 * A transient failure is retried; if it persists, it is thrown (the next start works) instead
 * of destroying the data.
 *
 * Issue #83: nothing is wiped while [keystoreWorks] says no. The data may be fine then, and a new
 * storage could not be created either.
 */
internal fun <T> openOrReset(
    guard: OpenFailureGuard,
    open: (acceptNoKey: Boolean) -> T,
    keystoreWorks: () -> Boolean,
    wipe: () -> Unit,
    pause: (Long) -> Unit
): T {
    var err: Throwable? = null
    for (attempt in 0 until 3) {
        if (attempt > 0) pause(400L * attempt)
        try {
            return open(attempt == 2).also { guard.clear() }
        } catch (t: Throwable) {
            // believed at the second time: Tink tests the Keystore at every open, and a test that
            // fails looks the same as data that cannot be decrypted
            val again = err?.let { isUndecryptable(it) } == true && isUndecryptable(t)
            err = t
            if (again) break
        }
    }
    val failure = err ?: IllegalStateException("secure storage")
    val undecryptable = isUndecryptable(failure)
    // an unknown failure at three app starts in a row is not transient: wipe as before (M512),
    // so that the app does not stay unable to start
    if (!undecryptable && !guard.failed()) throw failure
    if (!keystoreWorks()) throw failure
    // a Keystore that has just come back gets one more try before anything is deleted
    if (!undecryptable) runCatching { open(true) }.onSuccess { guard.clear(); return it }
    guard.clear()
    wipe()
    // now with a clean state; if even that fails, let it crash loudly
    return open(true)
}

/**
 * The stored file can no longer be decrypted with the key we have (reinstall, a file restored
 * from a backup, a corrupted keyset): wiping it is the only way forward. A Keystore that is merely
 * unavailable right now (KeyStoreException, ProviderException) is not such a case.
 *
 * Issue #83: neither are UnrecoverableKeyException and InvalidKeyException by themselves — Android
 * uses both for general Keystore errors too ("Keystore operation failed", "Failed to obtain
 * information about key"). They go through the retries and the count of failed starts. The text of
 * a message decides nothing either: Tink's self-test of a misbehaving Keystore speaks of
 * "encryption/decryption" too.
 */
internal fun isUndecryptable(t: Throwable): Boolean {
    var c: Throwable? = t
    var depth = 0
    while (c != null && depth < 8) {
        if (c is javax.crypto.AEADBadTagException ||
            c is javax.crypto.BadPaddingException ||
            c is android.security.keystore.KeyPermanentlyInvalidatedException ||
            c.javaClass.name.endsWith("InvalidProtocolBufferException")   // name kept in proguard-rules.pro
        ) return true
        c = c.cause; depth++
    }
    return false
}
