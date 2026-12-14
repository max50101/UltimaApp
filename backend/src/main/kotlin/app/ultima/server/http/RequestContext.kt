package app.ultima.server.http

import app.ultima.server.ApiFailure
import app.ultima.server.DeviceAuthenticator
import app.ultima.server.Principal
import app.ultima.server.syncJson
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.*
import io.ktor.utils.io.readAvailable
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The HTTP adapter owns blocking dispatch, bearer parsing and bounded JSON ingestion. */
internal class RequestContext(private val authenticator: DeviceAuthenticator) {
    // Only successful authentication counts. Retain neither tokens nor persistent activity history.
    private val seen = linkedMapOf<String, Long>()

    private fun record(id: String) = synchronized(seen) {
        seen.remove(id)
        seen[id] = System.nanoTime()
        if (seen.size > 8192) seen.remove(seen.keys.first())
    }

    fun ageSeconds(id: String): Long? = synchronized(seen) {
        seen[id]?.let { (System.nanoTime() - it) / 1_000_000_000L }
    }

    suspend fun principal(call: ApplicationCall): Principal = blocking {
        val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (!header.startsWith("Bearer ")) {
            throw ApiFailure(401, "unauthorized", "Device credentials are required.")
        }
        authenticator.authenticate(header.removePrefix("Bearer ")).also { record(it.deviceId.toString()) }
    }
}

internal suspend fun <T> blocking(block: () -> T): T = withContext(Dispatchers.IO) { block() }

internal suspend inline fun <reified T> ApplicationCall.body(): T {
    val input = receiveChannel()
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = input.readAvailable(buffer, 0, buffer.size)
        if (count == -1) break
        if (bytes.size() + count > 1_048_576) {
            throw ApiFailure(413, "request_too_large", "Request exceeds one MiB.")
        }
        bytes.write(buffer, 0, count)
    }
    return syncJson.decodeFromString(bytes.toString(Charsets.UTF_8))
}
