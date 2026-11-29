package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * What the adapter sends to the `security` tool and how it reads the answers. A script stands in
 * for the tool, so this does not prove what the Keychain itself does (ADR-036).
 */
class MacCredentialsTest {
    private val directory: Path = Files.createTempDirectory("ultima-mac-credentials")
    private val tool: Path = directory.resolve("security")
    private val arguments: Path = directory.resolve("arguments")
    private val input: Path = directory.resolve("input")
    private val mode: Path = directory.resolve("mode")
    private val store = MacCredentials(tool, 20.seconds)

    private val key = "https://192.168.0.100:8443|account \"one\"\n-w injected|device'1"
    private val secret = "ab".repeat(32)

    @BeforeTest fun installTool() {
        // Keeps items as files named by account; the mode file switches its failures on.
        tool.writeText(
            """
            #!/bin/sh
            dir=${'$'}(dirname "${'$'}0")
            mode=${'$'}(cat "${'$'}dir/mode" 2>/dev/null)
            printf '%s\n' "${'$'}*" >> "${'$'}dir/arguments"
            if [ "${'$'}mode" = hang ]; then exec sleep 30; fi
            if [ "${'$'}1" = -i ]; then
              line=${'$'}(cat)
              printf '%s\n' "${'$'}line" >> "${'$'}dir/input"
              [ "${'$'}mode" = refuse ] && exit 1
              set -- ${'$'}line
            fi
            command=${'$'}1; shift
            while [ ${'$'}# -gt 0 ]; do
              case "${'$'}1" in
                -a) account=${'$'}2; shift ;;
                -w) value=${'$'}2; [ ${'$'}# -gt 1 ] && shift ;;
              esac
              shift
            done
            item="${'$'}dir/item-${'$'}account"
            case "${'$'}command" in
              add-generic-password)
                [ "${'$'}mode" = corrupt ] && value=${'$'}(printf '%064d' 0)
                printf '%s\n' "${'$'}value" > "${'$'}item" ;;
              find-generic-password)
                [ -f "${'$'}item" ] || exit 44
                cat "${'$'}item" ;;
              delete-generic-password)
                [ "${'$'}mode" = denied ] && exit 51
                [ -f "${'$'}item" ] || exit 44
                rm "${'$'}item" ;;
              *) exit 2 ;;
            esac
            """
                .trimIndent()
        )
        Files.setPosixFilePermissions(tool, PosixFilePermissions.fromString("rwx------"))
    }

    @AfterTest fun removeTool() {
        directory.toFile().deleteRecursively()
    }

    @Test fun theSecretGoesThroughStandardInputAndIsReadBack() = runBlocking<Unit> {
        assertTrue(store.write(key, secret))
        assertEquals(secret, store.read(key))

        assertFalse(secret in arguments.readText(), "the secret must not be a process argument")
        assertEquals("-i", arguments.readText().lines().first())
        val command = input.readText().trim()
        assertTrue(
            Regex("add-generic-password -U -s app\\.ultima\\.device -a [0-9a-f]{64} -l Ultima -w $secret")
                .matches(command),
            command,
        )
    }

    @Test fun theKeyReachesTheToolOnlyAsItsHash() = runBlocking<Unit> {
        assertTrue(store.write(key, secret))
        assertTrue(store.remove(key))

        val sent = arguments.readText() + input.readText()
        listOf("192.168.0.100", "account", "injected", "device'1", "\"", "'", "|").forEach {
            assertFalse(it in sent, "$it reached the tool")
        }
        // One command line was written, whatever the key holds.
        assertEquals(1, input.readText().trim().lines().size)
        // Another key is another item.
        assertNull(store.read("$key."))
    }

    @Test fun aSecretOfAnotherShapeIsRefusedWithoutStartingTheTool() = runBlocking<Unit> {
        listOf("", "short", secret.uppercase(), "$secret\n-s other", secret + "0").forEach {
            assertFalse(store.write(key, it))
        }
        assertFalse(arguments.exists())
    }

    @Test fun aWriteCountsOnlyWhenTheKeychainGivesTheSameSecretBack() = runBlocking<Unit> {
        mode.writeText("corrupt")
        assertFalse(store.write(key, secret))
        // The caller is told nothing was stored, so nothing stays behind.
        mode.writeText("")
        assertNull(store.read(key))
        assertTrue("delete-generic-password" in arguments.readText())

        mode.writeText("refuse")
        assertFalse(store.write("other", secret))
    }

    @Test fun aReadAcceptsOnlyACredential() = runBlocking<Unit> {
        assertNull(store.read(key))

        assertTrue(store.write(key, secret))
        Files.list(directory).use { files ->
            files.filter { it.fileName.toString().startsWith("item-") }
                .forEach { it.writeText("not a credential\n") }
        }
        assertNull(store.read(key))
    }

    @Test fun removingAnAbsentItemSucceedsAndARefusalDoesNot() = runBlocking<Unit> {
        assertTrue(store.remove(key))

        assertTrue(store.write(key, secret))
        mode.writeText("denied")
        assertFalse(store.remove(key))
        mode.writeText("")
        assertTrue(store.remove(key))
        assertNull(store.read(key))
    }

    @Test fun cancellingTheCallerEndsTheWait() = runBlocking<Unit> {
        mode.writeText("hang")
        val patient = MacCredentials(tool, 60.seconds)
        val started = System.nanoTime()
        assertNull(withTimeoutOrNull(500) { patient.read(key) ?: "unavailable" })
        assertTrue((System.nanoTime() - started) / 1_000_000 < 10_000)
    }

    @Test fun aMissingOrHangingToolMeansUnavailable() = runBlocking<Unit> {
        val absent = MacCredentials(directory.resolve("absent"), 2.seconds)
        assertNull(absent.read(key))
        assertFalse(absent.write(key, secret))
        assertFalse(absent.remove(key))

        mode.writeText("hang")
        val impatient = MacCredentials(tool, 1.seconds)
        assertNull(impatient.read(key))
        assertFalse(impatient.write(key, secret))
        assertFalse(impatient.remove(key))
    }
}
