package app.ultima.server.persistence

import app.ultima.protocol.*
import app.ultima.server.uuid
import app.ultima.server.execute
import app.ultima.server.rows
import java.sql.Connection
import java.sql.ResultSet
import java.util.UUID

internal class PgTimerRepository(private val connection: Connection) : TimerRepository {
    override fun authority(accountId: UUID): TimerAuthority {
        connection.execute("INSERT INTO timer_authority(account_id) VALUES (?) ON CONFLICT DO NOTHING", accountId)
        return connection.rows(
            """
            SELECT a.*, d.name, s.activity, s.task_id, e.started_at AS segment_started
            FROM timer_authority a
            LEFT JOIN device d ON d.id = a.device_id
            LEFT JOIN timer_segment e ON e.account_id = a.account_id AND e.id = a.segment_id
            LEFT JOIN timer_session s ON s.account_id = a.account_id AND s.id = a.session_id
            WHERE a.account_id = ?
            """.trimIndent(), accountId,
        ) {
            TimerAuthority(it.getLong("generation"), it.getString("session_id"), it.getString("device_id"),
                it.getString("name"), it.getString("segment_id"), it.getString("activity"),
                it.getString("task_id"), it.nullableLong("segment_started"))
        }.single()
    }

    override fun request(accountId: UUID, operationId: UUID): StoredOperation? = connection.rows(
        "SELECT device_id, request_hash, result FROM timer_request WHERE account_id = ? AND operation_id = ?",
        accountId, operationId,
    ) { StoredOperation(it.getObject(1, UUID::class.java), it.getString(2), it.getString(3)) }.singleOrNull()

    override fun recordRequest(accountId: UUID, operationId: UUID, deviceId: UUID, hash: String, result: String) {
        connection.execute("INSERT INTO timer_request VALUES (?, ?, ?, ?, ?)", accountId, operationId, deviceId, hash, result)
    }

    override fun session(accountId: UUID, sessionId: String): TimerOperation? = connection.rows(
        "SELECT * FROM timer_session WHERE account_id = ? AND id = ?", accountId, uuid(sessionId),
    ) {
        TimerOperation(sessionId, accountId.toString(), it.getString("task_id"), it.getString("activity"),
            it.getLong("started_at"), it.getString("status"), 0, emptyList())
    }.singleOrNull()

    override fun insertSession(accountId: UUID, input: TimerOperation) {
        connection.execute(
            """
            INSERT INTO timer_session(account_id, id, activity, task_id, started_at, status)
            VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
            """.trimIndent(), accountId, uuid(input.id), input.activity, input.taskId?.let(::uuid), input.startedAt, input.status,
        )
    }

    override fun segment(accountId: UUID, segmentId: String): StoredSegment? = connection.rows(
        "SELECT * FROM timer_segment WHERE account_id = ? AND id = ?", accountId, uuid(segmentId),
    ) {
        StoredSegment(it.getString("device_id"), it.getString("session_id"), it.getLong("started_at"),
            it.nullableLong("ended_at"), it.getLong("elapsed_ms"), it.getBoolean("estimated"),
            it.getBoolean("clock_changed"), it.getObject("boundary") != null)
    }.singleOrNull()

    override fun clearApproval(accountId: UUID, segmentId: String) {
        connection.execute("UPDATE timer_segment SET approved = FALSE WHERE account_id = ? AND id = ?", accountId, uuid(segmentId))
    }

    override fun saveSegment(accountId: UUID, sessionId: String, deviceId: UUID, segment: SegmentOperation, now: Long) {
        connection.execute(
            """
            INSERT INTO timer_segment(account_id, id, session_id, device_id, started_at, ended_at,
                elapsed_ms, estimated, clock_changed, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(account_id, id) DO UPDATE SET ended_at = EXCLUDED.ended_at,
                elapsed_ms = EXCLUDED.elapsed_ms, estimated = EXCLUDED.estimated,
                clock_changed = EXCLUDED.clock_changed, updated_at = EXCLUDED.updated_at
            """.trimIndent(), accountId, uuid(segment.id), uuid(sessionId), deviceId, segment.startedAt,
            segment.endedAt, segment.elapsedMillis, segment.estimated, segment.clockChanged, now,
        )
    }

    override fun updateUncontrolledStatus(accountId: UUID, sessionId: String, status: String) {
        connection.execute("UPDATE timer_session SET status = ? WHERE account_id = ? AND id = ? AND controlled = FALSE",
            status, accountId, uuid(sessionId))
    }

    override fun isFinished(accountId: UUID, sessionId: String): Boolean = connection.rows(
        "SELECT id FROM timer_session WHERE account_id = ? AND id = ? AND controlled = TRUE AND status = 'STOPPED'",
        accountId, uuid(sessionId),
    ) { it.getString(1) }.isNotEmpty()

    override fun isResumable(accountId: UUID, sessionId: String): Boolean = connection.rows(
        """
        SELECT id FROM timer_session s WHERE s.account_id = ? AND s.id = ? AND s.status = 'PAUSED'
          AND NOT EXISTS (
              SELECT 1 FROM timer_segment e WHERE e.account_id = s.account_id AND e.session_id = s.id
                AND e.ended_at IS NULL AND e.boundary IS NULL
          )
        """.trimIndent(), accountId, uuid(sessionId),
    ) { it.getString(1) }.isNotEmpty()

    override fun setSessionStatus(accountId: UUID, sessionId: String, status: String, controlled: Boolean?) {
        connection.execute("UPDATE timer_session SET status = ?, controlled = COALESCE(?, controlled) WHERE account_id = ? AND id = ?",
            status, controlled, accountId, uuid(sessionId))
    }

    override fun closeBoundary(accountId: UUID, segmentId: String, timestamp: Long) {
        connection.execute(
            """
            UPDATE timer_segment SET boundary = ?,
                boundary_elapsed = elapsed_ms + LEAST(31536000000, GREATEST(0, ? - updated_at))
            WHERE account_id = ? AND id = ? AND boundary IS NULL
            """.trimIndent(), timestamp, timestamp, accountId, uuid(segmentId),
        )
    }

    override fun insertOwnedSegment(accountId: UUID, sessionId: String, segmentId: String, deviceId: UUID, timestamp: Long) {
        connection.execute(
            """
            INSERT INTO timer_segment(account_id, id, session_id, device_id, started_at,
                elapsed_ms, estimated, clock_changed, updated_at)
            VALUES (?, ?, ?, ?, ?, 0, FALSE, FALSE, ?)
            """.trimIndent(), accountId, uuid(segmentId), uuid(sessionId), deviceId, timestamp, timestamp,
        )
    }

    override fun updateAuthority(accountId: UUID, sessionId: String?, deviceId: UUID?, segmentId: String?) {
        connection.execute(
            "UPDATE timer_authority SET generation = generation + 1, session_id = ?, device_id = ?, segment_id = ? WHERE account_id = ?",
            sessionId?.let(::uuid), deviceId, segmentId?.let(::uuid), accountId,
        )
    }

    override fun paused(accountId: UUID, before: Long, beforeId: UUID): List<PausedTimer> = connection.rows(
        """
        SELECT s.*, (SELECT coalesce(sum(e.elapsed_ms), 0) FROM timer_segment e
            WHERE e.account_id = s.account_id AND e.session_id = s.id) AS raw_elapsed
        FROM timer_session s WHERE s.account_id = ? AND s.status = 'PAUSED' AND (s.started_at, s.id) < (?, ?)
          AND NOT EXISTS (SELECT 1 FROM timer_segment e
              WHERE e.account_id = s.account_id AND e.session_id = s.id
                AND e.ended_at IS NULL AND e.boundary IS NULL)
        ORDER BY s.started_at DESC, s.id DESC LIMIT 51
        """.trimIndent(), accountId, before, beforeId,
    ) { PausedTimer(it.getString("id"), it.getString("activity"), it.getLong("started_at"), it.getLong("raw_elapsed")) }

    override fun evidence(accountId: UUID): List<EvidenceRecord> = connection.rows(
        """
        SELECT e.*, s.activity, d.name FROM timer_segment e
        JOIN timer_session s ON s.account_id = e.account_id AND s.id = e.session_id
        JOIN device d ON d.id = e.device_id WHERE e.account_id = ?
        """.trimIndent(), accountId,
    ) { row ->
        val rawEnd = row.nullableLong("ended_at")
        val boundary = row.nullableLong("boundary")
        val elapsed = if (rawEnd == null && boundary != null) row.getLong("boundary_elapsed") else row.getLong("elapsed_ms")
        EvidenceRecord(
            TimeEvidence(row.getString("id"), row.getString("session_id"), row.getString("name"),
                row.getString("activity"), row.getLong("started_at"), rawEnd ?: boundary, elapsed, ""),
            row.getBoolean("approved"), row.getBoolean("excluded"),
            row.getBoolean("estimated") || row.getBoolean("clock_changed") || rawEnd == null && boundary != null,
            rawEnd != null && boundary != null && rawEnd > boundary,
        )
    }

    override fun exclude(accountId: UUID, segmentId: String) {
        connection.execute("UPDATE timer_segment SET excluded = TRUE WHERE account_id = ? AND id = ?", accountId, uuid(segmentId))
    }

    override fun approve(accountId: UUID, segmentId: String) {
        connection.execute("UPDATE timer_segment SET approved = TRUE WHERE account_id = ? AND id = ?", accountId, uuid(segmentId))
    }

    private fun ResultSet.nullableLong(column: String): Long? = (getObject(column) as? Number)?.toLong()
}
