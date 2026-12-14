package app.ultima.platform.desktop

import app.ultima.domain.CredentialStore
import app.ultima.domain.StoredCredential
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/**
 * The login Keychain through the `security` tool macOS ships (ADR-036). A locked or refused
 * Keychain never falls back to a plaintext file.
 *
 * The wait is long because macOS may ask the user to unlock the Keychain or to allow access.
 * Cancelling the caller ends the wait and the tool.
 */
class MacCredentials(
    private val tool: Path = Path.of("/usr/bin/security"),
    private val wait: Duration = 30.seconds,
) : CredentialStore {
    private suspend fun run(
        arguments: List<String>,
        input: String? = null,
    ): Pair<Int, String>? =
        runInterruptible(Dispatchers.IO) {
            if (!Files.isExecutable(tool)) return@runInterruptible null
            val process =
                try {
                    ProcessBuilder(listOf(tool.toString()) + arguments)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .apply { if (input != null) redirectOutput(ProcessBuilder.Redirect.DISCARD) }
                        .start()
                } catch (_: java.io.IOException) {
                    return@runInterruptible null
                }
            try {
                process.outputStream.use {
                    if (input != null) it.write(input.toByteArray(Charsets.UTF_8))
                }
                if (!process.waitFor(wait.inWholeMilliseconds, TimeUnit.MILLISECONDS))
                    return@runInterruptible null
                // A lookup prints one bounded credential; a command run answers nothing.
                val output =
                    process.inputStream.use { it.readNBytes(1024).toString(Charsets.UTF_8).trim() }
                process.exitValue() to output
            } catch (_: java.io.IOException) {
                null
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    override suspend fun read(key: String): String? {
        val result =
            run(listOf("find-generic-password", "-s", SERVICE, "-a", account(key), "-w"))
                ?: return null
        return result.second.takeIf { result.first == 0 && CREDENTIAL.matches(it) }
    }

    /** The tool has an exit code of its own for an item that does not exist; anything else is a failure. */
    override suspend fun lookup(key: String): StoredCredential {
        val result =
            run(listOf("find-generic-password", "-s", SERVICE, "-a", account(key), "-w"))
                ?: return StoredCredential.Unreadable
        return when {
            result.first == ITEM_NOT_FOUND -> StoredCredential.Absent
            result.first == 0 && CREDENTIAL.matches(result.second) -> StoredCredential.Found(result.second)
            else -> StoredCredential.Unreadable
        }
    }

    /**
     * The secret goes to the tool's command mode on standard input, so it is never an argument
     * other processes can see. Everything in that line is fixed text or hexadecimal, so nothing in
     * it can start a second command. The result is what the Keychain gives back afterwards; an
     * item that cannot be confirmed is removed again.
     */
    override suspend fun write(key: String, credential: String): Boolean {
        if (!CREDENTIAL.matches(credential)) return false
        val account = account(key)
        val command =
            "add-generic-password -U -s $SERVICE -a $account -l $LABEL -w $credential\n"
        if (!Files.isExecutable(tool)) return false
        run(listOf("-i"), command)
        if (read(key) == credential) return true
        // The item may exist although it could not be confirmed, also after a wait that ran out.
        // The caller is told the key is not stored, so it must not stay behind.
        withContext(NonCancellable) { remove(key) }
        return false
    }

    override suspend fun remove(key: String): Boolean {
        val exit =
            run(listOf("delete-generic-password", "-s", SERVICE, "-a", account(key)))?.first
        return exit == 0 || exit == ITEM_NOT_FOUND
    }

    private companion object {
        const val SERVICE = "app.ultima.device"
        const val LABEL = "Ultima"
        /** The tool's exit code for an item that does not exist. */
        const val ITEM_NOT_FOUND = 44
        val CREDENTIAL = Regex("[0-9a-f]{64}")

        /** The store key holds an address; its hash is a name that needs no quoting. */
        fun account(key: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
    }
}

fun desktopCredentials(): CredentialStore =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) MacCredentials()
    else LinuxCredentials()
