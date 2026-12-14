package app.ultima.data

import app.ultima.domain.*
import app.ultima.protocol.AccountJoinPending
import app.ultima.server.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway

/**
 * Devices confirming each other's keys (ADR-042) with real clients against the real server: by
 * the secret part of a connection link, and by a compared number. Links, secrets, codes and keys
 * are compared and never printed.
 */
class KeyConfirmationFlowTest {
    private class Vault : CredentialStore {
        val values = mutableMapOf<String, String>()

        override suspend fun read(key: String) = values[key]

        override suspend fun write(key: String, credential: String): Boolean {
            values[key] = credential
            return true
        }

        override suspend fun remove(key: String) = values.remove(key) != null
    }

    private class Client(transport: SyncTransport) : AutoCloseable {
        val driver = openDesktopDatabase(Files.createTempDirectory("ultima-confirm-").resolve("ultima.db"))
        val vault = Vault()
        val sync =
            SqlServerSync(
                driver,
                Dispatchers.IO.limitedParallelism(1),
                transport,
                vault,
                System::currentTimeMillis,
                joinRandom = { size -> ByteArray(size).also(SecureRandom()::nextBytes) },
                deviceCrypto = JdkDeviceCrypto(),
            )

        suspend fun id() = sync.status().account!!.deviceId

        /** What this device thinks of [other]'s keys, after looking at the directory. */
        suspend fun sees(other: Client): KeyTrust {
            val id = other.id()
            return sync.devices().first.single { it.id == id }.trust
        }

        override fun close() = driver.close()
    }

    private fun database(): PgStore {
        org.junit.Assume.assumeTrue("Dedicated PostgreSQL required", System.getenv("ULTIMA_TEST_DATABASE_URL") != null)
        val url = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_URL"))
        val user = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_USER"))
        val password = requireNotNull(System.getenv("ULTIMA_TEST_DATABASE_PASSWORD"))
        val schema = "confirm_" + UUID.randomUUID().toString().replace("-", "")
        Flyway.configure().dataSource(url, user, password).schemas(schema).defaultSchema(schema).load().migrate()
        return PgStore(url + (if ('?' in url) "&" else "?") + "currentSchema=$schema", user, password)
    }

    /** Passes every call on to [upstream] and keeps what the clients sent: path, headers, body. */
    private class Recorder(private val upstream: String) {
        private val http = HttpClient.newHttpClient()
        val sent = CopyOnWriteArrayList<String>()

        suspend fun handle(call: ApplicationCall) {
            val path = call.request.uri
            val body = call.receiveText()
            val headers = call.request.headers.entries().joinToString("\n") { (name, values) -> "$name: ${values.joinToString(",")}" }
            sent += "${call.request.httpMethod.value} $path\n$headers\n$body"
            val request =
                HttpRequest.newBuilder(URI(upstream + path))
                    .method(
                        call.request.httpMethod.value,
                        if (call.request.httpMethod == HttpMethod.Get) HttpRequest.BodyPublishers.noBody()
                        else HttpRequest.BodyPublishers.ofString(body),
                    )
                    .header("Content-Type", "application/json")
                    .apply { call.request.headers[HttpHeaders.Authorization]?.let { header(HttpHeaders.Authorization, it) } }
                    .build()
            val response = withContext(Dispatchers.IO) { http.send(request, HttpResponse.BodyHandlers.ofString()) }
            if (response.statusCode() == 204) call.respond(HttpStatusCode.NoContent)
            else call.respondText(response.body(), ContentType.Application.Json, HttpStatusCode.fromValue(response.statusCode()))
        }
    }

    /** [maker] shows a link and approves; [joining] pastes it. Returns the link's text. */
    private suspend fun connect(maker: Client, joining: Client, name: String, withSecret: Boolean = true): String {
        val secret = if (withSecret) assertNotNull(maker.sync.newLinkSecret()) else null
        val text = PairingLink(maker.sync.status().account!!.connection, maker.sync.createPairing(), secret).encode()
        // From here on only what the pasted text holds is used.
        val link = PairingLink.parse(text)
        val target = link.connection.copy(allowLoopbackHttp = true)
        joining.sync.useLinkSecret(link.secret)
        assertFalse(joining.sync.pair(target, link.code, name, true, false))
        maker.sync.confirmPairing(maker.sync.devices().second.single().id)
        assertTrue(joining.sync.pair(target, link.code, name, true, false))
        // Each looks at the directory as the application does while a link is open.
        maker.sync.devices()
        joining.sync.synchronize()
        maker.sync.synchronize()
        return text
    }

    @Test
    fun aLinkConfirmsBothDevicesAndItsSecretPartNeverReachesTheServer() = runBlocking<Unit> {
        val store = database()
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { foundation(store) }.start()
        val recorder = Recorder("http://127.0.0.1:${server.engine.resolvedConnectors().first().port}")
        val proxy =
            embeddedServer(Netty, port = 0, host = "127.0.0.1") {
                routing { route("{...}") { handle { recorder.handle(call) } } }
            }.start()
        try {
            val connection = ServerConnection("http://127.0.0.1:${proxy.engine.resolvedConnectors().first().port}", allowLoopbackHttp = true)
            DesktopSyncTransport().use { transport ->
                Client(transport).use { desktop -> Client(transport).use { laptop -> Client(transport).use { old -> Client(transport).use { phone ->
                    // The first device joins with what the server's own command prints: no secret part.
                    assertTrue(desktop.sync.pair(connection, IdentityService(store).bootstrap("Personal").code, "Desktop", true, false))
                    assertNotNull(desktop.sync.newLinkSecret())
                    assertEquals(KeyTrust.THIS_DEVICE, desktop.sees(desktop))

                    val text = connect(desktop, laptop, "Laptop")
                    assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
                    assertEquals(KeyTrust.CONFIRMED, laptop.sees(desktop))

                    // A link without the secret part still connects a device, and confirms nothing.
                    connect(desktop, old, "Old", withSecret = false)
                    assertTrue(old.sync.status().connected)
                    for (other in listOf(desktop, laptop)) {
                        assertEquals(KeyTrust.UNCONFIRMED, other.sees(old))
                        assertEquals(KeyTrust.UNCONFIRMED, old.sees(other))
                    }

                    // These devices pin no certificate (here plain loopback, elsewhere a publicly
                    // trusted one). They compare a number all the same, without a certificate in it.
                    assertEquals(JoinRequestState.WAITING_FOR_APPROVER, old.sync.startKeyComparison().state)
                    val asked = desktop.sync.joinRequests().single()
                    assertEquals(JoinKind.CONFIRM, asked.kind)
                    desktop.sync.answerJoin(asked.id)
                    val number = assertNotNull(old.sync.advanceJoin().code)
                    assertEquals(number, desktop.sync.joinRequests().single().code)
                    desktop.sync.allowJoin(asked.id)
                    assertEquals(JoinRequestState.ALLOWED, old.sync.advanceJoin().state)
                    old.sync.answerKeyCheck(true)
                    assertEquals(KeyTrust.CONFIRMED, desktop.sees(old))
                    assertEquals(KeyTrust.CONFIRMED, old.sees(desktop))
                    // And everyone signs what they accept, so the laptop follows the desktop.
                    assertEquals(KeyTrust.VOUCHED, laptop.sees(old))

                    // A device the laptop connects is accepted by the desktop through the laptop.
                    val second = connect(laptop, phone, "Phone")
                    assertEquals(KeyTrust.CONFIRMED, laptop.sees(phone))
                    assertEquals(KeyTrust.VOUCHED, desktop.sees(phone))
                    assertEquals(KeyTrust.VOUCHED, phone.sees(desktop))
                    assertEquals(KeyTrust.VOUCHED, phone.sees(old))

                    // Signing in again gives new keys, which nobody has confirmed.
                    connect(desktop, phone, "Phone", withSecret = false)
                    assertEquals(KeyTrust.CHANGED, laptop.sees(phone))
                    assertEquals(KeyTrust.CHANGED, desktop.sees(phone))

                    // Removing a device is final on the device that did it, and the others take the
                    // server's word for it: that word can take trust away, and only that.
                    desktop.sync.revokeDevice(old.id())
                    assertEquals(KeyTrust.REMOVED, desktop.sees(old))
                    assertEquals(KeyTrust.REMOVED, laptop.sees(old))

                    assertFailsWith<SyncFailure> { old.sync.answerKeyCheck(true) }

                    // Of each link only the pairing code went to the server.
                    for (link in listOf(text, second)) {
                        val parsed = PairingLink.parse(link)
                        val secret = assertNotNull(parsed.secret)
                        assertTrue(recorder.sent.any { parsed.code in it }, "The recorder sees what is sent")
                        assertTrue(recorder.sent.none { secret in it || secret.uppercase() in it })
                        assertTrue(recorder.sent.none { link in it || link.substringAfterLast(':') in it })
                    }
                    assertTrue(recorder.sent.any { "/v1/devices/keys" in it } && recorder.sent.any { "/signature" in it })
                } } } }
            }
        } finally {
            proxy.stop(0, 1000)
            server.stop(0, 1000)
        }
    }

    /** Lets a test change what one device is told about join requests, as a broken server could. */
    private class Lying(private val real: SyncTransport) : SyncTransport by real {
        var requests: (List<AccountJoinPending>) -> List<AccountJoinPending> = { it }

        override suspend fun accountJoinPending(connection: ServerConnection, token: String) =
            requests(real.accountJoinPending(connection, token))
    }

    /** Both devices check a few times, as they do every few seconds; returns what each shows. */
    private suspend fun shown(asking: Client, allowing: Client): Pair<JoinProgress, JoinApproval?> {
        var progress = asking.sync.advanceJoin()
        // The user asks the other device for the number, once.
        allowing.sync.answerJoin(allowing.sync.joinRequests().single().id)
        repeat(3) {
            allowing.sync.joinRequests()
            progress = asking.sync.advanceJoin()
        }
        return progress to allowing.sync.joinRequests().singleOrNull()
    }

    @Test
    fun aComparedNumberConfirmsKeysWhenJoiningAndBetweenDevicesConnectedEarlier() = runBlocking<Unit> {
        val store = database()
        val (keys, storePassword, pin) = certificate()
        val server =
            embeddedServer(Netty, environment = applicationEnvironment(), configure = {
                sslConnector(keys, "ultima", { storePassword }, { storePassword }) {
                    host = "127.0.0.1"
                    port = 0
                }
            }) { foundation(store) }.start()
        try {
            val endpoint = "https://localhost:${server.engine.resolvedConnectors().first().port}"
            val connection = ServerConnection(endpoint, pin)
            DesktopSyncTransport().use { transport ->
                val lying = Lying(transport)
                Client(lying).use { desktop -> Client(transport).use { laptop -> Client(transport).use { old -> Client(transport).use { careless -> Client(transport).use { victim ->
                    assertTrue(desktop.sync.pair(connection, IdentityService(store).bootstrap("Personal").code, "Desktop", true, false))
                    val accountId = assertNotNull(desktop.sync.status().accountNumber)

                    // Joining by account ID: the one number both devices show speaks for the keys too.
                    laptop.sync.startJoin(endpoint, accountId, "Laptop", true, false)
                    val (progress, approval) = shown(laptop, desktop)
                    val code = assertNotNull(progress.code)
                    assertEquals(JoinKind.NEW to code, assertNotNull(approval).kind to approval.code)
                    assertNull(laptop.sync.keyCheck())
                    desktop.sync.allowJoin(approval.id)
                    assertEquals(JoinRequestState.ALLOWED, laptop.sync.advanceJoin().state)
                    assertTrue(laptop.sync.status().connected)
                    // The desktop's user compared and allowed: the desktop accepts the laptop.
                    assertEquals(KeyTrust.CONFIRMED, desktop.sees(laptop))
                    // The laptop was only told so by the server, and asks its own user first.
                    assertEquals(KeyCheck(code), laptop.sync.keyCheck())
                    assertEquals(KeyTrust.UNCONFIRMED, laptop.sees(desktop))
                    laptop.sync.answerKeyCheck(true)
                    assertNull(laptop.sync.keyCheck())
                    assertEquals(KeyTrust.CONFIRMED, laptop.sees(desktop))

                    // A device connected earlier, by a link without a secret part, compares once.
                    suspend fun joinOld(client: Client, name: String) {
                        val ticket = desktop.sync.createPairing()
                        assertFalse(client.sync.pair(connection, ticket, name, true, false))
                        desktop.sync.confirmPairing(desktop.sync.devices().second.single().id)
                        assertTrue(client.sync.pair(connection, ticket, name, true, false))
                    }
                    joinOld(old, "Old")
                    assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(old))
                    assertEquals(KeyTrust.UNCONFIRMED, old.sees(desktop))
                    val credential = old.vault.values.toMap()
                    assertEquals(JoinRequestState.WAITING_FOR_APPROVER, old.sync.startKeyComparison().state)
                    val (comparing, asked) = shown(old, desktop)
                    assertEquals(JoinKind.CONFIRM to comparing.code, assertNotNull(asked).kind to asked.code)
                    assertEquals("Old", asked.deviceName)
                    desktop.sync.allowJoin(asked.id)
                    assertEquals(JoinRequestState.ALLOWED, old.sync.advanceJoin().state)
                    // Nothing about its sign-in changed: same credential, same keys, still connected.
                    assertEquals(credential, old.vault.values.toMap())
                    assertTrue(old.sync.status().connected)
                    assertEquals(2 + 1, desktop.sync.devices().first.size)
                    assertEquals(KeyTrust.CONFIRMED, desktop.sees(old))
                    assertEquals(KeyTrust.UNCONFIRMED, old.sees(desktop))
                    old.sync.answerKeyCheck(true)
                    assertEquals(KeyTrust.CONFIRMED, old.sees(desktop))
                    // The rest of the account follows the desktop's signatures.
                    assertEquals(KeyTrust.VOUCHED, old.sees(laptop))
                    assertEquals(KeyTrust.VOUCHED, laptop.sees(old))

                    // The user saw a different number on this device and said so: it accepts nothing.
                    joinOld(careless, "Careless")
                    careless.sync.startKeyComparison()
                    val (_, hasty) = shown(careless, desktop)
                    desktop.sync.allowJoin(assertNotNull(hasty).id)
                    assertEquals(JoinRequestState.ALLOWED, careless.sync.advanceJoin().state)
                    careless.sync.answerKeyCheck(false)
                    assertNull(careless.sync.keyCheck())
                    assertEquals(KeyTrust.UNCONFIRMED, careless.sees(desktop))
                    assertEquals(KeyTrust.UNCONFIRMED, careless.sees(laptop))

                    // Declined on the other device: no question is asked and nothing is accepted.
                    joinOld(victim, "Victim")
                    victim.sync.startKeyComparison()
                    val (_, declined) = shown(victim, desktop)
                    desktop.sync.declineJoin(assertNotNull(declined).id)
                    assertEquals(JoinRequestState.DECLINED, victim.sync.advanceJoin().state)
                    assertNull(victim.sync.keyCheck())
                    assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(victim))

                    // A server that shows the desktop another commitment once it has the desktop's
                    // value could fit a value to the number. The desktop keeps to the commitment it
                    // answered, shows no number and ends the request.
                    victim.sync.startKeyComparison()
                    val waiting = desktop.sync.joinRequests().single()
                    assertEquals(JoinRequestState.WAITING_FOR_APPROVER, waiting.state)
                    desktop.sync.answerJoin(waiting.id)
                    val chosen = ByteArray(32).also(SecureRandom()::nextBytes)
                    val fitted = MessageDigest.getInstance("SHA-256").digest(chosen)
                    lying.requests = { list ->
                        list.map {
                            if (it.newDeviceValue == null) it
                            else it.copy(commitment = Hex.encode(fitted), newDeviceValue = Hex.encode(chosen))
                        }
                    }
                    victim.sync.advanceJoin()
                    assertTrue(desktop.sync.joinRequests().none { it.code != null })
                    lying.requests = { it }
                    assertEquals(JoinRequestState.DECLINED, victim.sync.advanceJoin().state)
                    assertEquals(KeyTrust.UNCONFIRMED, desktop.sees(victim))
                } } } } }
            }
        } finally {
            server.stop(0, 1000)
        }
    }

    /** A self-signed certificate for `localhost`, as the server's own setup makes one. */
    private fun certificate(): Triple<KeyStore, CharArray, String> {
        val file = Files.createTempDirectory("ultima-confirm-tls-").resolve("keys.p12")
        val password = UUID.randomUUID().toString()
        val process =
            ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "ultima", "-keyalg", "RSA", "-keystore", file.toString(),
                    "-storetype", "PKCS12", "-storepass:env", "ULTIMA_TEST_STOREPASS",
                    "-dname", "CN=localhost", "-ext", "SAN=dns:localhost", "-validity", "1",
                )
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .apply { environment()["ULTIMA_TEST_STOREPASS"] = password }
                .start()
        assertTrue(process.waitFor(15, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue())
        val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(file).use { load(it, password.toCharArray()) } }
        val pin = MessageDigest.getInstance("SHA-256").digest(keys.getCertificate("ultima").encoded).joinToString("") { "%02x".format(it) }
        return Triple(keys, password.toCharArray(), pin)
    }
}
