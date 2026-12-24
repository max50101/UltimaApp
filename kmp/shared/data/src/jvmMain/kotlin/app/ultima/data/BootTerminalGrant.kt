package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.CredentialStore
import app.ultima.domain.Hex
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher

/** Linux only. The caller holds ultima.lock during both enrollment and use. */
class BootTerminalGrant(driver: SqlDriver, dispatcher: CoroutineDispatcher, private val workspace: String) {
    private companion object {
        const val PAYLOAD_BYTES = 5 * 64 + 4 // Digest and four hex records, separated by newlines.
    }

    private val database = UltimaDatabase(driver)
    private val settings = SqlTerminalSettings(driver, dispatcher)
    private val local = database.deviceSettingsQueries
    private val hex = Regex("[0-9a-f]{64}")

    private class Scope(val digest: String, val entries: List<String>)

    private suspend fun scope(nonce: String): Scope? {
        val binding = database.syncQueries.binding().executeAsOneOrNull() ?: return null
        if (binding.auto_connect != 1L || !binding.endpoint.startsWith("https://") || !hex.matches(binding.pin.replace(":", "").lowercase()) ||
            database.recoveryQueries.locked().executeAsOne() != 0L) return null
        val policy = settings.load()
        if (!policy.startNew || !policy.startPassword) return null
        val key = accountStoreKey(binding.endpoint, binding.account_id, binding.device_id)
        val context = listOf("ultima-boot-v1", workspace, key, binding.pin, nonce).joinToString("\u0000")
        return Scope(
            Hex.encode(MessageDigest.getInstance("SHA-256").digest(context.encodeToByteArray())),
            listOf(key, DeviceKeys.signingEntry(key), DeviceKeys.agreementEntry(key), remoteStartEntry(workspace)),
        )
    }

    private fun credentialName(): String {
        val uid = Files.getAttribute(Path.of("/proc/self"), "unix:uid") as Int
        require(uid > 0)
        return "ultima-terminal-$uid"
    }

    /** sudo authentication is handled by the installer, never by the app. No plaintext on disk. */
    suspend fun enroll(source: CredentialStore) {
        val name = credentialName()
        enroll(source) { payload ->
            val process = ProcessBuilder(
                "/usr/bin/sudo", "-n", "/usr/bin/systemd-creds", "encrypt", "--with-key=host+tpm2",
                "--tpm2-pcrs=7", "--name=$name", "-", "/etc/credstore.encrypted/$name",
            ).redirectError(ProcessBuilder.Redirect.INHERIT).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
            try {
                process.outputStream.use { it.write(payload) }
                check(process.waitFor(45, TimeUnit.SECONDS) && process.exitValue() == 0)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }

    internal suspend fun enroll(source: CredentialStore, seal: (ByteArray) -> Unit) {
        val nonce = UUID.randomUUID().toString()
        val scope = checkNotNull(scope(nonce))
        val values = scope.entries.map { key -> checkNotNull(source.read(key)?.takeIf(hex::matches)) }
        val payload = (listOf(scope.digest) + values).joinToString("\n").encodeToByteArray()
        try {
            seal(payload)
            // Only commit the non-secret generation once the OS has sealed this exact grant.
            local.put(SqlTerminalSettings.BOOT_GRANT, nonce)
        } finally {
            payload.fill(0)
        }
    }

    suspend fun open(): CredentialStore? {
        val directory = System.getenv("CREDENTIALS_DIRECTORY") ?: return null
        val file = Path.of(directory).resolve(credentialName())
        return open(Files.newInputStream(file).use { it.readNBytes(PAYLOAD_BYTES + 1) })
    }

    internal suspend fun open(payload: ByteArray): CredentialStore? {
        val fields = try {
            if (payload.size != PAYLOAD_BYTES) return null
            payload.decodeToString().split('\n')
        } finally {
            payload.fill(0)
        }
        if (fields.size != 5 || !fields.all(hex::matches)) return null
        val nonce = local.all().executeAsList().singleOrNull { it.name == SqlTerminalSettings.BOOT_GRANT }
            ?.value_?.takeIf { it.isNotBlank() } ?: return null
        val scope = scope(nonce) ?: return null
        if (fields.first() != scope.digest) return null
        val entries = scope.entries.zip(fields.drop(1)).toMap()
        return object : CredentialStore {
            override suspend fun read(key: String) = entries[key]
            override suspend fun write(key: String, credential: String) = false
            override suspend fun remove(key: String) = false
        }
    }
}
