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
    suspend fun principal(call: ApplicationCall): Principal = blocking {
        val header = call.request.headers[HttpHeaders.Authorization].orEmpty()
        if (!header.startsWith("Bearer ")) {
            throw ApiFailure(401, "unauthorized", "Device credentials are required.")
        }
        authenticator.authenticate(header.removePrefix("Bearer "))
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
