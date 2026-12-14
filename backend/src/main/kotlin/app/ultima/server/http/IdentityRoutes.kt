package app.ultima.server.http

import app.ultima.protocol.DeviceRemoval
import app.ultima.protocol.DevicePublicKeys
import app.ultima.protocol.JoinRequest
import app.ultima.protocol.SignDeviceKeys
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
        val devices = blocking { identities.devices(principal) }
        call.respond(devices.map { if (it.revoked) it else it.copy(seenSecondsAgo = context.ageSeconds(it.id)) })
    }
    post("/devices/revoke-signed") {
        val principal = context.principal(call)
        val removal = call.body<DeviceRemoval>()
        blocking { identities.revokeSigned(principal, removal) }
        revoked(removal.deviceId)
        call.respond(HttpStatusCode.NoContent)
    }
    post("/devices/{id}/revoke") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        blocking { identities.revoke(principal, id) }
        // Ends the revoked device's live terminal stream at once.
        revoked(id)
        call.respond(HttpStatusCode.NoContent)
    }
    // ADR-042. A device ID is never "keys", so this does not meet the routes that take an ID.
    get("/devices/keys") {
        val principal = context.principal(call)
        call.respond(blocking { identities.deviceKeys(principal) })
    }
    post("/devices/{id}/keys") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        val keys = call.body<DevicePublicKeys>()
        blocking { identities.publishKeys(principal, id, keys) }
        call.respond(HttpStatusCode.NoContent)
    }
    post("/devices/{id}/signature") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        val request = call.body<SignDeviceKeys>()
        blocking { identities.signKeys(principal, id, request) }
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
