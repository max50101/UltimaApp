package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * What this device did in number comparisons (ADR-042), kept so that the limits hold across
 * starts of the application: every answer and every start is a draw a broken server gets at the
 * number, and an exchange that ends in a way that does not happen by itself is how such a server
 * throws a draw away unseen.
 */
internal interface NumberExchangeLog {
    enum class Event(val text: String) {
        /** The approving device sent its value for a request. */
        ANSWER("answer"),
        /** The joining device started an attempt. */
        START("start"),
        /** An exchange ended other than by Allow, Decline or its own time running out. */
        ABNORMAL("abnormal"),
    }

    /** Whether this device ever answered [requestId]; it never answers one twice. */
    suspend fun wasAnswered(requestId: String): Boolean

    /** How many [event]s the last hour holds. */
    suspend fun withinTheHour(event: Event): Int

    suspend fun record(event: Event, requestId: String)
}

/**
 * In the workspace database, with the time of day: a monotonic clock starts anew with the
 * application. An entry dated after "now" (the clock was set back) still counts, so moving the
 * clock cannot free a draw.
 */
internal class SqlNumberExchangeLog(
    database: UltimaDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val wallNow: () -> Long,
) : NumberExchangeLog {
    private val queries = database.deviceTrustQueries

    override suspend fun wasAnswered(requestId: String): Boolean =
        withContext(dispatcher) { queries.exchangeAnswered(requestId).executeAsOne() > 0 }

    override suspend fun withinTheHour(event: NumberExchangeLog.Event): Int =
        withContext(dispatcher) { queries.exchangeRecent(event.text, wallNow() - HOUR_MILLIS).executeAsOne().toInt() }

    override suspend fun record(event: NumberExchangeLog.Event, requestId: String) {
        withContext(dispatcher) { queries.exchangeEvent(event.text, requestId, wallNow()) }
    }

    private companion object {
        const val HOUR_MILLIS = 3_600_000L
    }
}

/**
 * Milliseconds that only move forward, for lifetimes held in memory: the time of day can be set
 * back, by the user or by a time server, and must not keep anything alive.
 */
fun monotonicMillis(): () -> Long {
    val start = TimeSource.Monotonic.markNow()
    return { start.elapsedNow().inWholeMilliseconds }
}
