package app.ultima.server.persistence

import app.ultima.protocol.EntityRecord
import app.ultima.server.Principal
import kotlinx.serialization.json.JsonElement
import java.util.UUID

data class StoredOperation(val deviceId: UUID, val requestHash: String, val result: String)

/** All writes participate in the caller's account transaction, including the change log. */
interface SyncRepository {
    fun entity(accountId: UUID, kind: String, id: String): EntityRecord?
    fun save(principal: Principal, kind: String, id: String, payload: JsonElement, deleted: Boolean, operationId: String): EntityRecord
    fun operation(accountId: UUID, operationId: String): StoredOperation?
    fun recordOperation(principal: Principal, operationId: String, requestHash: String, result: String)
    fun tasks(accountId: UUID): List<EntityRecord>
    fun recipientExists(accountId: UUID, deviceId: String, includeRevoked: Boolean): Boolean
    fun occurrenceExists(accountId: UUID, occurrenceId: String, exceptId: String): Boolean
    fun cursor(accountId: UUID): Long
    fun changes(accountId: UUID, after: Long): List<EntityRecord>
    fun snapshot(accountId: UUID, watermark: Long, after: String): List<EntityRecord>
}
