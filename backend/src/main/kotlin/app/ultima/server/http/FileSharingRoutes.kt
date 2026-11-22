package app.ultima.server.http

import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.fileSharingRoutes(
    context: RequestContext,
    sharing: FileSharingService,
    files: FileService,
) {
    post("/inbox/shares/code") {
        val p = context.principal(call)
        call.respond(blocking { sharing.invite(p) })
    }
    post("/inbox/shares/uploads") {
        val p = context.principal(call)
        val r = call.body<StartFileUpload>()
        call.respond(blocking { files.beginShared(p, r) })
    }
    post("/inbox/shares") {
        val p = context.principal(call)
        val r = call.body<GrantSharedFile>()
        call.respond(blocking { sharing.grant(p, r) })
    }
    get("/inbox/shares/outgoing") {
        val p = context.principal(call)
        call.respond(blocking { sharing.outgoing(p) })
    }
    get("/inbox/shares") {
        val p = context.principal(call)
        call.respond(blocking { sharing.incoming(p) })
    }
    route("/inbox/shares/{id}") {
        post("/revoke") {
            val p = context.principal(call)
            val id = requireNotNull(call.parameters["id"])
            call.respond(blocking { sharing.revoke(p, id) })
        }
        post("/saved") {
            val p = context.principal(call)
            val id = requireNotNull(call.parameters["id"])
            val r = call.body<FileSavedReceipt>()
            call.respond(blocking { sharing.saved(p, id, r) })
        }
        get("/chunks") {
            val p = context.principal(call)
            val id = requireNotNull(call.parameters["id"])
            val offset =
                call.request.queryParameters["offset"]?.toLongOrNull()
                    ?: throw ApiFailure(400, "invalid_file_chunk", "Offset required.")
            val count = call.request.queryParameters["count"]?.toIntOrNull() ?: FILE_CHUNK_BYTES
            call.respond(blocking { sharing.download(p, id, offset, count) })
        }
    }
}
