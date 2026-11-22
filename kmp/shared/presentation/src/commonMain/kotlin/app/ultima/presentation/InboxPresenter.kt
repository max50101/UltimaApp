package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class InboxState(
    val status: InboxStatus = InboxStatus(),
    val draft: String = "",
    val recipient: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

sealed interface InboxIntent {
    data class Draft(val text: String) : InboxIntent

    data class Recipient(val id: String) : InboxIntent

    data object Send : InboxIntent

    data object Refresh : InboxIntent

    data object Retry : InboxIntent

    data class Cancel(val id: String) : InboxIntent
}

class InboxPresenter(private val repository: InboxRepository) {
    private val mutable = MutableStateFlow(InboxState())
    val state = mutable.asStateFlow()
    private val gate = Mutex()

    suspend fun run() {
        while (currentCoroutineContext().isActive) {
            handle(null)
            delay(1000)
        }
    }

    suspend fun handle(intent: InboxIntent?) {
        when (intent) {
            is InboxIntent.Draft -> {
                mutable.update { it.copy(draft = intent.text, error = null) }
                return
            }
            is InboxIntent.Recipient -> {
                mutable.update { it.copy(recipient = intent.id, error = null) }
                return
            }
            else -> Unit
        }
        gate.withLock {
            mutable.update {
                it.copy(busy = intent != null, error = if (intent == null) it.error else null)
            }
            try {
                when (intent) {
                    is InboxIntent.Draft -> Unit
                    is InboxIntent.Recipient -> Unit
                    InboxIntent.Send -> {
                        val value = mutable.value
                        repository.queueText(
                            value.recipient ?: throw SyncFailure("Choose a recipient."),
                            value.draft,
                        )
                        mutable.update {
                            if (it.draft == value.draft && it.recipient == value.recipient)
                                it.copy(draft = "")
                            else it
                        }
                    }
                    InboxIntent.Refresh -> repository.refreshInbox()
                    InboxIntent.Retry -> repository.retryInbox()
                    is InboxIntent.Cancel -> repository.cancelInbox(intent.id)
                    null -> Unit
                }
                val status = repository.inboxStatus()
                mutable.update { it.copy(status = status) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                mutable.update {
                    it.copy(
                        error =
                            if (failure is SyncFailure) failure.message
                            else "Inbox unavailable; your draft is retained."
                    )
                }
            } finally {
                mutable.update { it.copy(busy = false) }
            }
        }
    }
}
