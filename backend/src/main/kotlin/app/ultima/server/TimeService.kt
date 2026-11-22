package app.ultima.server

import app.ultima.protocol.*
import app.ultima.server.persistence.ServerDatabase
import app.ultima.server.persistence.TimerRepository
import app.ultima.server.time.TimeEvidenceReview
import app.ultima.server.time.TimerCommands
import app.ultima.server.time.TimerEvidenceUpload
import java.util.UUID
import kotlinx.serialization.encodeToString

/** Account-row transactions fence ownership and keep retries atomic with emitted changes. */
class TimeService(
    private val database: ServerDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val commands = TimerCommands()
    private val uploads = TimerEvidenceUpload()
    private val reviews = TimeEvidenceReview()

    fun upload(principal: Principal, request: TimeUpload): TimeUploadReply = database.readWrite(principal) { session ->
        deduplicate(session.timers, principal, request.operationId, "upload:" + syncJson.encodeToString(request)) {
            uploads.apply(session, principal, request.session, now, request.operationId)
            TimeUploadReply(request.operationId)
        }
    }

    fun command(principal: Principal, request: TimerCommand): TimerAuthority = database.readWrite(principal) { session ->
        deduplicate(session.timers, principal, request.commandId, "command:" + syncJson.encodeToString(request)) {
            commands.apply(session, principal, request, now())
        }
    }

    /** Bounded keyset pages; resume rechecks status under the account transaction lock. */
    fun paused(principal: Principal, cursor: String?): PausedTimersReply = database.readWrite(principal) { session ->
        val (before, beforeId) = pausedCursor(cursor)
        val rows = session.timers.paused(principal.accountId, before, beforeId)
        val page = rows.take(50)
        PausedTimersReply(page, if (rows.size > 50) page.last().let { "${it.startedAt}:${it.id}" } else null)
    }

    fun state(principal: Principal): AccountTimeState = database.readWrite(principal) { session ->
        val evidence = session.timers.evidence(principal.accountId)
        reviews.state(evidence, session.timers.authority(principal.accountId))
    }

    fun resolve(principal: Principal, request: ResolveTime) = database.readWrite(principal) {
        reviews.resolve(it.timers, principal, request)
    }

    private fun pausedCursor(cursor: String?): Pair<Long, UUID> {
        if (cursor == null) return Long.MAX_VALUE to UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff")
        if (cursor.length > 80) throw ApiFailure(400, "invalid_cursor", "Invalid session cursor.")
        val parts = cursor.split(':')
        if (parts.size != 2) throw ApiFailure(400, "invalid_cursor", "Invalid session cursor.")
        val before = parts[0].toLongOrNull() ?: throw ApiFailure(400, "invalid_cursor", "Invalid session cursor.")
        return before to uuid(parts[1])
    }

    private inline fun <reified T> deduplicate(
        repository: TimerRepository,
        principal: Principal,
        id: String,
        request: String,
        block: () -> T,
    ): T {
        val operationId = uuid(id)
        val hash = sha256(request)
        val prior = repository.request(principal.accountId, operationId)
        if (prior != null) {
            if (prior.deviceId != principal.deviceId || prior.requestHash != hash) {
                throw ApiFailure(409, "operation_reused", "Timer operation identifier was reused.")
            }
            return syncJson.decodeFromString<T>(prior.result)
        }
        val result = block()
        repository.recordRequest(principal.accountId, operationId, principal.deviceId, hash, syncJson.encodeToString(result))
        return result
    }
}
