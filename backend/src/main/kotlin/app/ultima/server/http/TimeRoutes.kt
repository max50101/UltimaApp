package app.ultima.server.http

import app.ultima.protocol.ResolveTime
import app.ultima.protocol.TimeUpload
import app.ultima.protocol.TimerCommand
import app.ultima.server.TimeService
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.timeRoutes(context: RequestContext, time: TimeService) {
    get("/time/paused") {
        val principal = context.principal(call)
        val cursor = call.request.queryParameters["cursor"]
        call.respond(blocking { time.paused(principal, cursor) })
    }
    get("/time/state") {
        val principal = context.principal(call)
        call.respond(blocking { time.state(principal) })
    }
    post("/time/upload") {
        val principal = context.principal(call)
        val request = call.body<TimeUpload>()
        call.respond(blocking { time.upload(principal, request) })
    }
    post("/time/command") {
        val principal = context.principal(call)
        val request = call.body<TimerCommand>()
        call.respond(blocking { time.command(principal, request) })
    }
    post("/time/resolve") {
        val principal = context.principal(call)
        val request = call.body<ResolveTime>()
        blocking { time.resolve(principal, request) }
        call.respond(HttpStatusCode.NoContent)
    }
}
