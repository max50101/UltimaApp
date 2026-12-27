package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.domain.CredentialStore
import app.ultima.domain.Hex
import app.ultima.domain.SyncFailure
import app.ultima.domain.TerminalPreferences
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal fun remoteStartEntry(workspace: String) =
    "ultima-start-v1-" + Hex.encode(MessageDigest.getInstance("SHA-256").digest(workspace.encodeToByteArray()))

/** Local authorization for creating a shell. Only the OS credential store holds the verifier. */
class RemoteStartAccess(
    driver: SqlDriver,
    dispatcher: CoroutineDispatcher,
    private val store: CredentialStore,
    workspace: String,
) {
    private val settings = SqlTerminalSettings(driver, dispatcher)
    private val gate = Mutex()
    private val entry = remoteStartEntry(workspace)

    // Keep an opted-in host discoverable while the store is locked. No operation
    // or existing grant is authorized until a fresh request can be verified.
    @Volatile internal var acceptingRequests = false
        private set
    @Volatile internal var waitingForStore = false
        private set
    val enabled: Boolean get() = acceptingRequests && !waitingForStore
    @Volatile var passwordRequired = false
        private set
    @Volatile var locked = false
        private set

    /** [reenable] is set only by an explicit local switch-on, never when restoring the workspace. */
    suspend fun configure(preferences: TerminalPreferences, password: String?, reenable: Boolean = false) =
        gate.withLock {
            acceptingRequests = false
            waitingForStore = false
            locked = settings.failedStarts() >= SqlTerminalSettings.LIMIT
            val requested = preferences.shareNew && preferences.typeNew && preferences.startNew
            if (preferences.startPassword && password != null) {
                // A failed write or a crash between changing the verifier and saving preferences
                // must never restore the previously unguarded switch.
                settings.disarm()
                if (password.isBlank() || password.length > MAX_CHARS)
                    throw SyncFailure("Enter a non-blank password of up to $MAX_CHARS characters.")
                val salt = ByteArray(SALT_BYTES).also(SecureRandom()::nextBytes)
                val encoded = Hex.encode(salt + derive(password, salt))
                if (!store.write(entry, encoded) || store.read(entry) != encoded) unavailable()
            } else if (preferences.startPassword && requested && (!locked || reenable)) {
                if (verifier() == null) {
                    // Only a previously saved password-protected policy may wait for recovery.
                    val saved = settings.load()
                    if (reenable || !saved.startNew || !saved.startPassword) unavailable()
                    waitingForStore = true
                }
            } else if (passwordRequired && !preferences.startPassword) {
                store.remove(entry)
            }
            passwordRequired = preferences.startPassword
            if (!requested) return@withLock
            if (locked && !reenable) return@withLock
            if (reenable) {
                settings.recordFailures(0)
                locked = false
            }
            acceptingRequests = true
        }

    suspend fun verify(password: String): Boolean = gate.withLock {
        if (!acceptingRequests || locked) return@withLock false
        if (!passwordRequired) return@withLock password.isEmpty()
        val record = verifier()
        if (record == null) {
            waitingForStore = true
            return@withLock false
        }
        // Once checking has begun, a disconnect must not roll back a failed attempt.
        withContext(NonCancellable) {
            val matches = password.length in 1..MAX_CHARS && MessageDigest.isEqual(
                record.copyOfRange(SALT_BYTES, record.size),
                derive(password, record.copyOf(SALT_BYTES)),
            )
            try {
                val count = if (matches) 0 else settings.failedStarts() + 1
                if (count >= SqlTerminalSettings.LIMIT) {
                    acceptingRequests = false
                    locked = true
                }
                settings.recordFailures(count)
                waitingForStore = false
            } catch (failure: Exception) {
                // Refuse further requests if attempts cannot be counted durably.
                acceptingRequests = false
                waitingForStore = false
                throw failure
            }
            matches
        }
    }

    private fun unavailable(): Nothing =
        throw SyncFailure("Unlock the system key store or set the remote start password again on this computer.")

    // The existing Linux and macOS stores accept 64 hex digits. Use 16 bytes each for salt and hash.
    private suspend fun verifier(): ByteArray? {
        // A temporary keyring failure and a missing entry can both return null.
        // Retry only the local read, never the password check or the remote command.
        val started = System.nanoTime()
        store.read(entry)?.let { return Hex.decode(it, 32) }
        delay(250)
        store.read(entry)?.let { return Hex.decode(it, 32) }
        // Only add a third lookup after fast failures. A slow keyring may
        // already have consumed most of the signed request window.
        if (System.nanoTime() - started >= 4_000_000_000L) return null
        delay(750)
        return store.read(entry)?.let { Hex.decode(it, 32) }
    }

    private suspend fun derive(password: String, salt: ByteArray): ByteArray =
        withContext(Dispatchers.Default) {
            val chars = password.toCharArray()
            val spec = PBEKeySpec(chars, salt, 600_000, 128)
            try {
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            } finally {
                spec.clearPassword()
                chars.fill('\u0000')
            }
        }

    private companion object {
        const val SALT_BYTES = 16
        const val MAX_CHARS = 256
    }
}
