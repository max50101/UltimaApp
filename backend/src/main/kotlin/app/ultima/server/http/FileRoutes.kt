package app.ultima.server.http

import app.ultima.protocol.*
import app.ultima.server.*
import io.ktor.server.response.respond
import io.ktor.server.routing.*

internal fun Route.fileRoutes(context: RequestContext, files: FileService) {
    post("/inbox/files") {
        val principal = context.principal(call)
        val request = call.body<StartFileUpload>()
        call.respond(blocking { files.begin(principal, request) })
    }
    get("/inbox/files") {
        val principal = context.principal(call)
        call.respond(blocking { files.list(principal) })
    }
    post("/inbox/files/receipts/query") {
        val principal = context.principal(call)
        val request = call.body<FileReceiptQuery>()
        call.respond(blocking { files.receipts(principal, request) })
    }
    route("/inbox/files/{id}") {
        fun id(call: io.ktor.server.application.ApplicationCall) =
            call.parameters["id"]
                ?: throw ApiFailure(400, "invalid_file", "An upload identifier is required.")
        get {
            val principal = context.principal(call)
            val key = id(call)
            call.respond(blocking { files.status(principal, key) })
        }
        post("/chunks") {
            val principal = context.principal(call)
            val key = id(call)
            val chunk = call.body<FileChunk>()
            call.respond(blocking { files.upload(principal, key, chunk) })
        }
        post("/saved") {
            val principal = context.principal(call)
            val key = id(call)
            val receipt = call.body<FileSavedReceipt>()
            call.respond(blocking { files.saved(principal, key, receipt) })
        }
        post("/finish") {
            val principal = context.principal(call)
            val key = id(call)
            call.respond(blocking { files.finish(principal, key) })
        }
        post("/cancel") {
            val principal = context.principal(call)
            val key = id(call)
            blocking { files.cancel(principal, key) }
            call.respond(AcceptedFileCommand())
        }
        get("/chunks") {
            val principal = context.principal(call)
            val key = id(call)
            val offset =
                call.request.queryParameters["offset"]?.toLongOrNull()
                    ?: throw ApiFailure(400, "invalid_file_chunk", "Offset is required.")
            val count =
                call.request.queryParameters["count"]?.let {
                    it.toIntOrNull()
                        ?: throw ApiFailure(400, "invalid_file_chunk", "Invalid chunk size.")
                } ?: FILE_CHUNK_BYTES
            call.respond(blocking { files.download(principal, key, offset, count) })
        }
    }
}
