package app.ultima.server.http

import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.inboxRoutes(context: RequestContext, inbox: InboxService) {
    post("/inbox/text") {
        val principal = context.principal(call)
        val request = call.body<SendInboxText>()
        call.respond(blocking { inbox.send(principal, request) })
    }
    post("/inbox/text/received") {
        val p = context.principal(call)
        val r = call.body<TextReceiptQuery>()
        call.respond(blocking { inbox.received(p, r) })
    }
    post("/inbox/text/receipts/query") {
        val p = context.principal(call)
        val r = call.body<TextReceiptQuery>()
        call.respond(blocking { inbox.receipts(p, r) })
    }
    get("/inbox/text") {
        val principal = context.principal(call)
        val cursor =
            call.request.queryParameters["cursor"]?.toLongOrNull()
                ?: throw ApiFailure(400, "invalid_cursor", "A cursor is required.")
        call.respond(blocking { inbox.pull(principal, cursor) })
    }
}
