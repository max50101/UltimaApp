package app.ultima.server.time

import app.ultima.server.Principal
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.syncJson
import kotlinx.serialization.json.encodeToJsonElement

/** Publishes bounded metadata in the same transaction; raw evidence is queried separately. */
internal fun RepositorySession.emitTimer(principal: Principal, sessionId: String, operationId: String) {
    val session = requireNotNull(timers.session(principal.accountId, sessionId))
    sync.save(principal, "timer", sessionId, syncJson.encodeToJsonElement(session), false, operationId)
}
