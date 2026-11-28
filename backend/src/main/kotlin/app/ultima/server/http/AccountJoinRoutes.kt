package app.ultima.server.http

import app.ultima.protocol.AccountJoinChallenge
import app.ultima.protocol.AccountJoinPoll
import app.ultima.protocol.AccountJoinRequest
import app.ultima.protocol.AccountJoinReveal
import app.ultima.server.AccountJoinService
import app.ultima.server.PairingRateLimiter
import app.ultima.server.sha256
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.*

/**
 * Joining an account by its number (ADR-032). The new device's calls carry no credential and are
 * limited per address: starting a request like a pairing attempt, and the frequent status checks
 * more generously. The request secret travels only in bodies, never in a path.
 */
internal fun Route.accountJoinRoutes(
    context: RequestContext,
    joins: AccountJoinService,
    limiter: PairingRateLimiter,
    /** Ends what the device still had open under its previous key, when it signs in again. */
    signedIn: suspend (deviceId: String) -> Unit = {},
) {
    suspend fun ApplicationCall.limit(scope: String, perMinute: Int) = blocking {
        limiter.rateLimit("$scope:" + sha256(request.local.remoteHost), System.currentTimeMillis(), perMinute)
    }
    post("/join/request") {
        call.limit("join", 20)
        val request = call.body<AccountJoinRequest>()
        call.respond(blocking { joins.request(request) })
    }
    post("/join/status") {
        call.limit("join-poll", 60)
        val poll = call.body<AccountJoinPoll>()
        val status = blocking { joins.status(poll) }
        // A key was handed out. For a device signing in again the old key is void from now on,
        // also for a terminal stream it opened earlier (ADR-034).
        if (status.credential != null) status.identity?.let { signedIn(it.deviceId) }
        call.respond(status)
    }
    post("/join/reveal") {
        call.limit("join-poll", 60)
        val reveal = call.body<AccountJoinReveal>()
        call.respond(blocking { joins.reveal(reveal) })
    }
    get("/join/pending") {
        val principal = context.principal(call)
        call.respond(blocking { joins.pending(principal) })
    }
    post("/join/{id}/challenge") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        val challenge = call.body<AccountJoinChallenge>()
        blocking { joins.challenge(principal, id, challenge) }
        call.respond(HttpStatusCode.NoContent)
    }
    post("/join/{id}/allow") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        blocking { joins.allow(principal, id) }
        call.respond(HttpStatusCode.NoContent)
    }
    post("/join/{id}/decline") {
        val principal = context.principal(call)
        val id = call.parameters["id"].orEmpty()
        blocking { joins.decline(principal, id) }
        call.respond(HttpStatusCode.NoContent)
    }
}
