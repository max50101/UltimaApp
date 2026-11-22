package app.ultima.server.http

import app.ultima.protocol.JoinRequest
import app.ultima.server.IdentityService
import app.ultima.server.PairingRateLimiter
import app.ultima.server.sha256
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.identityRoutes(
    context: RequestContext,
    identities: IdentityService,
    limiter: PairingRateLimiter,
    revoked: suspend (deviceId: String) -> Unit = {},
) {
    post("/pair/join") {
        blocking { limiter.rateLimit(sha256(call.request.local.remoteHost), System.currentTimeMillis()) }
        val request = call.body<JoinRequest>()
        call.respond(blocking { identities.join(request) })
    }
    get("/me") {
        val principal = context.principal(call)
        call.respond(blocking { identities.identity(principal) })
    }
    get("/devices") {
        val principal = context.principal(call)
        call.respond(blocking { identities.devices(principal) })
    }
    post("/devices/{id}/revoke") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        blocking { identities.revoke(principal, id) }
        // Ends the revoked device's live terminal stream at once.
        revoked(id)
        call.respond(HttpStatusCode.NoContent)
    }
    post("/pair/create") {
        val principal = context.principal(call)
        call.respond(blocking { identities.createPairing(principal) })
    }
    get("/pair/pending") {
        val principal = context.principal(call)
        call.respond(blocking { identities.pending(principal) })
    }
    post("/pair/{id}/confirm") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        blocking { identities.confirm(principal, id) }
        call.respond(HttpStatusCode.NoContent)
    }
}
