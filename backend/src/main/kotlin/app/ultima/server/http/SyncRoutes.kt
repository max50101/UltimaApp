package app.ultima.server.http

import app.ultima.protocol.PushRequest
import app.ultima.server.ApiFailure
import app.ultima.server.SyncService
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.syncRoutes(context: RequestContext, sync: SyncService) {
    post("/sync/push") {
        val principal = context.principal(call)
        val request = call.body<PushRequest>()
        call.respond(blocking { sync.push(principal, request) })
    }
    get("/sync/pull") {
        val principal = context.principal(call)
        val cursor = call.request.queryParameters["cursor"]?.toLongOrNull()
            ?: throw ApiFailure(400, "invalid_cursor", "A cursor is required.")
        call.respond(blocking { sync.pull(principal, cursor) })
    }
    get("/sync/snapshot") {
        val principal = context.principal(call)
        val query = call.request.queryParameters
        val watermark = query["cursor"]?.let {
            it.toLongOrNull() ?: throw ApiFailure(400, "invalid_cursor", "Invalid cursor.")
        }
        call.respond(blocking { sync.snapshot(principal, watermark, query["after"].orEmpty()) })
    }
}
