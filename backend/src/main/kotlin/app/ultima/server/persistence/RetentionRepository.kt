package app.ultima.server.persistence

import java.util.UUID

/** Finds bounded maintenance work without requiring an active device credential. */
interface RetentionRepository {
    fun dueAccounts(now: Long, after: UUID?, limit: Int, includeFiles: Boolean): List<UUID>
}
