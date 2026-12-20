package app.ultima.server.http

import app.ultima.protocol.*
import app.ultima.server.ApiFailure
import app.ultima.server.Principal
import app.ultima.server.TerminalRelay
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.server.routing.route
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.net.InetSocketAddress
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerializationException

private val terminalPrincipal = AttributeKey<Principal>("terminal-principal")

// Netty's remoteAddress uses getHostString(), which can become a hostname after an
// earlier reverse lookup on a reused connection. Only report the actual peer IP.
private fun ApplicationCall.peerAddress(): String {
    val engine = when (this) {
        is RoutingCall -> pipelineCall.engineCall
        is RoutingPipelineCall -> engineCall
        else -> this
    }
    val peer = (engine as? NettyApplicationCall)?.context?.channel()?.remoteAddress()
    return (peer as? InetSocketAddress)?.address?.hostAddress ?: request.local.remoteAddress
}

/**
 * Terminal stream (ADR-026). The device credential is checked before the upgrade, so an
 * unauthenticated client never gets a socket. Frame content is never logged.
 */
internal fun Route.terminalRoutes(context: RequestContext, relay: TerminalRelay) {
    route("/terminals/stream") {
        install(
            createRouteScopedPlugin("terminal-authentication") {
                onCall { call ->
                    try {
                        call.attributes.put(terminalPrincipal, context.principal(call))
                    } catch (failure: ApiFailure) {
                        call.respond(
                            HttpStatusCode.fromValue(failure.status),
                            ApiError(failure.code, failure.message.orEmpty()),
                        )
                    }
                }
            }
        )
        webSocket {
            suspend fun refuse(code: String) {
                send(Frame.Text(TerminalFrame.Failure(code).encode()))
                close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, code))
            }
            val hello = withTimeoutOrNull(10.seconds) { incoming.receiveCatching().getOrNull() }
            val protocol =
                try {
                    ((hello as? Frame.Text)?.let { decodeTerminalFrame(it.readText()) }
                            as? TerminalFrame.ClientHello)
                        ?.protocol
                } catch (_: SerializationException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            if (protocol == null) return@webSocket refuse("invalid_frame")
            if (protocol != TERMINAL_PROTOCOL_SECURE)
                return@webSocket refuse("unsupported_protocol")
            val connection =
                try {
                    relay.connect(call.attributes[terminalPrincipal], protocol, call.peerAddress())
                } catch (_: ApiFailure) {
                    return@webSocket refuse("forbidden")
                }
            try {
                launch {
                    // Terminal and control frames first; video only when none of them waits.
                    while (true) {
                        val text = connection.outbound.tryReceive()
                        if (text.isClosed) break
                        val frame =
                            text.getOrNull()?.let { Frame.Text(it.encode()) }
                                ?: select<Frame?> {
                                    connection.outbound.onReceiveCatching { it.getOrNull()?.let { frame -> Frame.Text(frame.encode()) } }
                                    connection.video.onReceiveCatching { it.getOrNull()?.let { bytes -> Frame.Binary(true, bytes) } }
                                }
                                ?: break
                        send(frame)
                    }
                    // The relay closed this stream: replaced, revoked or server stopping.
                    close(CloseReason(CloseReason.Codes.NORMAL, "closed"))
                }
                for (frame in incoming) {
                    if (frame is Frame.Binary) {
                        relay.handleVideo(connection, frame.data)
                        continue
                    }
                    if (frame !is Frame.Text) continue
                    val parsed =
                        try {
                            decodeTerminalFrame(frame.readText())
                        } catch (_: SerializationException) {
                            null
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                    relay.handle(connection, parsed ?: TerminalFrame.Failure("invalid_frame"))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ApiFailure) {
                // The credential stopped being valid mid-stream; the stream simply ends.
            } finally {
                relay.disconnect(connection)
            }
        }
    }
}
