package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.FocusAuditEvent
import app.ultima.protocol.FocusProfile
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Publishes saved settings and explicitly imports inert templates, never remote activation. */
class SqlFocusSharing(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    FocusSharing {
    private val database = UltimaDatabase(driver)
    private val queries = database.focusSharingQueries
    private val policies = SqlFocusRepository(driver, dispatcher)
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    private fun account(): LinkedAccount? =
        database.syncQueries.binding().executeAsOneOrNull()?.let {
            LinkedAccount(
                ServerConnection(it.endpoint, it.pin, it.endpoint.startsWith("http:")),
                it.account_id,
                it.account_name,
                it.device_id,
                it.device_name,
            )
        }

    override suspend fun status(): FocusSharingState = db {
        val account = account() ?: return@db FocusSharingState()
        FocusSharingState(
            true,
            queries.pending(account.accountId).executeAsList().isNotEmpty(),
            queries.profiles(account.accountId).executeAsList().map {
                val profile = json.decodeFromString<FocusProfile>(it.payload)
                SharedFocusRule(profile.id, it.revision, profile.deviceName, profile.localPolicy())
            },
            queries.notice().executeAsOneOrNull(),
            database.focusAuditQueries.recent(account.accountId).executeAsList().map {
                val event = json.decodeFromString<FocusAuditEvent>(it)
                FocusAuditEntry(event.id, event.deviceName, event.happenedAt, event.action)
            },
            database.focusAuditQueries.notice().executeAsOneOrNull(),
        )
    }

    override suspend fun retryHistory(): Unit = db {
        if (account() == null) throw FocusFailure("Pair this workspace first.")
        database.focusAuditQueries.clearRejected()
        database.focusAuditQueries.clearNotice()
    }

    override suspend fun publish(expectedLocalRevision: Long, now: Long) = db {
        val account =
            account() ?: throw FocusFailure("Pair this workspace before publishing a focus rule.")
        val policy = policies.loadStored() ?: throw FocusFailure("Save focus settings first.")
        if (policy.revision != expectedLocalRevision)
            throw FocusFailure("Focus settings changed. Review the saved rule before publishing.")
        policy.validated()
        if (policy.taskIds.size > 500) throw FocusFailure("Share at most 500 selected tasks.")
        val payload = json.encodeToString(policy.profile(account))
        queries.rememberPublication(payload)
        database.outboxQueries.queueOperation(
            Uuid.random().toString(),
            account.accountId,
            account.deviceId,
            "focus",
            0,
            payload,
        )
        database.focusQueries.recordEvent(Uuid.random().toString(), now, "PUBLISH_REQUESTED")
        queries.clearNotice()
        Unit
    }

    override suspend fun importRule(
        id: String,
        expectedSharedRevision: Long,
        expectedLocalRevision: Long,
        now: Long,
    ) = db {
        val account = account() ?: throw FocusFailure("Pair this workspace first.")
        val stored =
            queries.profile(account.accountId, id).executeAsOneOrNull()
                ?: throw FocusFailure("This shared rule is no longer available. Sync and reload.")
        if (stored.revision != expectedSharedRevision)
            throw FocusFailure(
                "The shared rule changed. Review its current version before importing."
            )
        val previous = policies.loadStored()
        if (previous?.enabled == true)
            throw FocusFailure("Disable local focus before importing another rule.")
        val profile = json.decodeFromString<FocusProfile>(stored.payload)
        policies.saveStored(
            profile.localPolicy(),
            expectedLocalRevision,
            "IMPORTED:${profile.id}:${stored.revision}",
            now,
        )
        Unit
    }
}
