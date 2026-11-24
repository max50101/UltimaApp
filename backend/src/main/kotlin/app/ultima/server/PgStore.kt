package app.ultima.server

import app.ultima.server.persistence.PgRepositorySession
import app.ultima.server.persistence.RepositorySession
import app.ultima.server.persistence.ServerDatabase
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Semaphore

/** Bounded JDBC connections. Account locking and credential revalidation precede service work. */
class PgStore(
    private val url: String,
    private val user: String,
    private val password: String,
) : ServerDatabase, DeviceAuthenticator, PairingRateLimiter {
    private val connections = Semaphore(16)

    override fun <T> readWrite(principal: Principal?, block: (RepositorySession) -> T): T =
        transaction(principal) { block(PgRepositorySession(it)) }

    override fun <T> readFileAccess(
        principal: Principal,
        owner: UUID,
        block: (RepositorySession) -> T,
    ): T = transaction(principal, owner) { block(PgRepositorySession(it)) }

    /**
     * Low-level access for migrations/test fixtures; application services use repository sessions.
     */
    fun <T> transaction(
        principal: Principal? = null,
        sharedAccount: UUID? = null,
        block: (Connection) -> T,
    ): T {
        connections.acquire()
        try {
            return DriverManager.getConnection(url, user, password).use { connection ->
                connection.autoCommit = false
                connection.execute("SET LOCAL lock_timeout = '5s'")
                connection.execute("SET LOCAL statement_timeout = '10s'")
                try {
                    if (principal != null) {
                        listOfNotNull(principal.accountId, sharedAccount)
                            .distinct()
                            .sortedBy(UUID::toString)
                            .forEach { account ->
                                connection.rows(
                                    "SELECT id FROM account WHERE id=? FOR UPDATE",
                                    account,
                                ) {
                                    it.getString(1)
                                }
                            }
                        revalidate(connection, principal)
                    }
                    val result = block(connection)
                    connection.commit()
                    result
                } catch (failure: Throwable) {
                    try {
                        connection.rollback()
                    } catch (rollback: Exception) {
                        failure.addSuppressed(rollback)
                    }
                    throw failure
                }
            }
        } finally {
            connections.release()
        }
    }

    private fun revalidate(connection: Connection, principal: Principal) {
        val active =
            connection
                .rows(
                    "SELECT credential_hash FROM device WHERE id = ? AND account_id = ? AND revoked = FALSE",
                    principal.deviceId,
                    principal.accountId,
                ) {
                    it.getString(1)
                }
                .singleOrNull()
        if (active != principal.credentialHash) {
            throw ApiFailure(401, "device_revoked", "Device credentials are no longer valid.")
        }
    }

    override fun authenticate(credential: String): Principal {
        if (!Regex("[0-9a-f]{64}").matches(credential)) throw unauthorized()
        val hash = sha256(credential)
        return transaction { connection ->
            connection
                .rows(
                    "SELECT account_id, id FROM device WHERE credential_hash = ? AND revoked = FALSE",
                    hash,
                ) {
                    Principal(
                        it.getObject(1, UUID::class.java),
                        it.getObject(2, UUID::class.java),
                        hash,
                    )
                }
                .singleOrNull() ?: throw unauthorized()
        }
    }

    override fun rateLimit(scope: String, now: Long, perMinute: Int) = transaction { connection ->
        connection.execute("DELETE FROM request_limit WHERE started_at < ?", now - 3600_000)
        val count = connection.rows("SELECT count(*) FROM request_limit") { it.getInt(1) }.single()
        if (count > 10000) throw ApiFailure(429, "rate_limited", "Try pairing again later.")
        val attempts =
            connection
                .rows(
                    """
                    INSERT INTO request_limit(scope, started_at, attempts) VALUES (?, ?, 1)
                    ON CONFLICT(scope) DO UPDATE SET
                        attempts = CASE WHEN request_limit.started_at < ? THEN 1 ELSE request_limit.attempts + 1 END,
                        started_at = CASE WHEN request_limit.started_at < ? THEN EXCLUDED.started_at ELSE request_limit.started_at END
                    RETURNING attempts
                    """
                        .trimIndent(),
                    scope,
                    now,
                    now - 60_000,
                    now - 60_000,
                ) {
                    it.getInt(1)
                }
                .single()
        if (attempts > perMinute) {
            throw ApiFailure(
                429,
                "rate_limited",
                "Too many pairing attempts. Wait a minute and retry.",
            )
        }
    }

    private fun unauthorized() =
        ApiFailure(401, "unauthorized", "Valid device credentials are required.")
}
