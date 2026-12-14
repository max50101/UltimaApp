package app.ultima.platform.desktop

import app.ultima.domain.CredentialStore
import app.ultima.domain.StoredCredential
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Secret Service integration; unavailable/locked keyrings never fall back to a plaintext file. */
class LinuxCredentials : CredentialStore {
    private suspend fun command(
        arguments: List<String>,
        input: String? = null,
    ): Pair<Int, String>? =
        withContext(Dispatchers.IO) {
            if (!Files.isExecutable(Path.of("/usr/bin/secret-tool"))) return@withContext null
            val process =
                try {
                    ProcessBuilder(listOf("/usr/bin/secret-tool") + arguments)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start()
                } catch (_: java.io.IOException) {
                    return@withContext null
                }
            try {
                process.outputStream.use {
                    if (input != null) it.write(input.toByteArray(Charsets.UTF_8))
                }
                // Lookup output is one bounded random credential, not arbitrary stored account
                // content.
                if (!process.waitFor(5, TimeUnit.SECONDS)) return@withContext null
                val output =
                    process.inputStream.use { it.readNBytes(1024).toString(Charsets.UTF_8).trim() }
                process.exitValue() to output
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

    override suspend fun read(key: String): String? {
        val result =
            command(listOf("lookup", "application", "ultima", "workspace", key)) ?: return null
        return result.second.takeIf { result.first == 0 && Regex("[0-9a-f]{64}").matches(it) }
    }

    /**
     * The tool says "not found" and "could not ask the keyring" with the same exit code, so only a
     * missing tool, a wait that ran out and a damaged entry are known to be unreadable here. The
     * caller checks an absent entry against one it knows to exist.
     */
    override suspend fun lookup(key: String): StoredCredential {
        val result =
            command(listOf("lookup", "application", "ultima", "workspace", key)) ?: return StoredCredential.Unreadable
        return when {
            result.first != 0 || result.second.isEmpty() -> StoredCredential.Absent
            Regex("[0-9a-f]{64}").matches(result.second) -> StoredCredential.Found(result.second)
            else -> StoredCredential.Unreadable
        }
    }

    override suspend fun write(key: String, credential: String): Boolean =
        command(
                listOf(
                    "store",
                    "--label=Ultima device credential",
                    "application",
                    "ultima",
                    "workspace",
                    key,
                ),
                credential,
            )
            ?.first == 0

    override suspend fun remove(key: String): Boolean =
        command(listOf("clear", "application", "ultima", "workspace", key))?.first == 0
}
