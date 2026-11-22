package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Account grants and offline revocations; received bytes remain owned by DesktopFileTransfers. */
internal class DesktopFileSharing(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val sync: SqlServerSync,
    private val transport: SyncTransport,
    private val now: () -> Long,
) {
    private val database = UltimaDatabase(driver)
    private val q = database.sharingQueries
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    @Volatile private var code: Pair<String, FileReceiveCode>? = null
    @Volatile private var nextPoll = 0L

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    private suspend fun account() =
        sync.transferAccount() ?: throw SyncFailure("Pair and unlock this workspace first.")

    private suspend fun cache(owner: String, grants: List<SharedFileGrant>) = db {
        grants.forEach { q.cache(owner, it.id, json.encodeToString(it), now()) }
    }

    private fun validate(grants: List<SharedFileGrant>, account: LinkedAccount, incoming: Boolean) {
        require(grants.size <= 100 && grants.map { it.id }.distinct().size == grants.size)
        grants.forEach {
            UUID.fromString(it.id)
            UUID.fromString(it.file.id)
            require(
                if (incoming) it.recipientAccountId == account.accountId
                else it.ownerAccountId == account.accountId
            )
            require(it.ownerAccountId != it.recipientAccountId)
        }
    }

    suspend fun status(account: LinkedAccount): FileSharingStatus = db {
        val revoking = q.revoking(account.accountId).executeAsList().toSet()
        FileSharingStatus(
            code?.takeIf { it.first == account.accountId && it.second.expiresAt > now() }?.second,
            q.cached(account.accountId).executeAsList().map {
                val g = json.decodeFromString<SharedFileGrant>(it)
                val incoming = g.recipientAccountId == account.accountId
                FileGrantItem(
                    g.id,
                    g.file.id,
                    g.file.fileName,
                    if (incoming) g.ownerName else g.recipientName,
                    incoming,
                    g.state.name,
                    g.savedAt,
                    g.id in revoking,
                )
            },
            q.notice(account.accountId).executeAsOneOrNull(),
        )
    }

    suspend fun invite() {
        val account = account()
        val invitation =
            sync.withFileConnection(account.accountId) { a, t ->
                transport.receiveFileCode(a.connection, t)
            }
        require(Regex("[0-9a-f]{64}").matches(invitation.code) && invitation.expiresAt > now())
        code = account.accountId to FileReceiveCode(invitation.code, invitation.expiresAt)
    }

    suspend fun grant(fileId: String, invitation: String) {
        val account = account()
        if (!Regex("[0-9a-f]{64}").matches(invitation))
            throw SyncFailure("Enter the other user's one-use receive code.")
        val grant =
            sync.withFileConnection(account.accountId) { a, t ->
                transport.grantSharedFile(a.connection, t, GrantSharedFile(fileId, invitation))
            }
        validate(listOf(grant), account, false)
        require(grant.file.id == fileId)
        cache(account.accountId, listOf(grant))
        nextPoll = 0
    }

    suspend fun revoke(id: String) {
        val account = account()
        val item =
            status(account).grants.firstOrNull { it.id == id && !it.incoming }
                ?: throw SyncFailure("Refresh and choose a grant owned by this account.")
        if (item.state == SharedGrantState.REVOKED.name) return
        db { q.revoke(account.accountId, id) }
    }

    fun refresh() {
        nextPoll = 0
    }

    suspend fun offers(account: LinkedAccount): List<SharedFileGrant> {
        val grants =
            sync
                .withFileConnection(account.accountId) { a, t ->
                    transport.incomingSharedFiles(a.connection, t)
                }
                .grants
        validate(grants, account, true)
        cache(account.accountId, grants)
        return grants
    }

    suspend fun step(account: LinkedAccount, revocationsOnly: Boolean = false): Boolean {
        val pending = db { q.pending(account.accountId, now()).executeAsOneOrNull() }
        if (pending != null) {
            try {
                val grant =
                    sync.withFileConnection(account.accountId) { a, t ->
                        transport.revokeSharedFile(a.connection, t, pending)
                    }
                validate(listOf(grant), account, false)
                require(grant.id == pending && grant.state == SharedGrantState.REVOKED)
                cache(account.accountId, listOf(grant))
                db {
                    q.revoked(account.accountId, pending)
                    q.clearNotice(account.accountId)
                }
                return true
            } catch (c: CancellationException) {
                throw c
            } catch (_: Exception) {
                db {
                    q.waitForRetry(now() + 10000, account.accountId, pending)
                    q.setNotice(
                        account.accountId,
                        "Revocation is queued; new downloads stop after server confirmation.",
                    )
                }
            }
        }
        if (revocationsOnly || nextPoll > now()) return false
        nextPoll = now() + 15000
        try {
            val grants =
                sync
                    .withFileConnection(account.accountId) { a, t ->
                        transport.outgoingSharedFiles(a.connection, t)
                    }
                    .grants
            validate(grants, account, false)
            cache(account.accountId, grants)
            db {
                if (q.revoking(account.accountId).executeAsList().isEmpty())
                    q.clearNotice(account.accountId)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (_: Exception) {
            db {
                q.setNotice(
                    account.accountId,
                    "Sharing is offline or the backend needs an update. Cached grants are retained.",
                )
            }
        }
        return false
    }
}
