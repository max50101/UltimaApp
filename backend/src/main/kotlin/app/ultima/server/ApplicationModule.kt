package app.ultima.server

import app.ultima.protocol.ApiError
import app.ultima.protocol.Health
import app.ultima.protocol.TERMINAL_FRAME_MAX_BYTES
import app.ultima.protocol.TERMINAL_PING_SECONDS
import app.ultima.protocol.TERMINAL_TIMEOUT_SECONDS
import app.ultima.server.files.DiskBlobStore
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import java.nio.file.Path
import java.util.concurrent.CancellationException
import kotlin.time.Duration.Companion.seconds
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

fun Application.foundation(store: PgStore? = null, blobDirectory: Path? = null) {
    install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
    install(WebSockets) {
        pingPeriod = TERMINAL_PING_SECONDS.seconds
        timeout = TERMINAL_TIMEOUT_SECONDS.seconds
        maxFrameSize = TERMINAL_FRAME_MAX_BYTES.toLong()
    }
    install(StatusPages) {
        exception<Exception> { call, failure ->
            when (failure) {
                is CancellationException -> throw failure
                is ApiFailure ->
                    call.respond(
                        HttpStatusCode.fromValue(failure.status),
                        ApiError(failure.code, failure.message.orEmpty()),
                    )
                is SerializationException,
                is IllegalArgumentException ->
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ApiError("invalid_request", "Request content is invalid."),
                    )
                else -> {
                    this@foundation.environment.log.error(
                        "Request failed: ${failure.javaClass.simpleName}"
                    )
                    call.respond(
                        HttpStatusCode.InternalServerError,
                        ApiError("internal_error", "Request could not be completed"),
                    )
                }
            }
        }
    }
    routing {
        get("/health") { call.respond(Health()) }
    }
    if (store != null) accountRoutes(store, blobDirectory?.let(::DiskBlobStore))
}
