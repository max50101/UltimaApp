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
    /** The file chosen for the message being written; nothing is queued until Send. */
    val attachment: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
)

sealed interface InboxIntent {
    data class Draft(val text: String) : InboxIntent

    data class Recipient(val id: String) : InboxIntent

    /** Adds the file at [source] to the draft, replacing one chosen before. */
    data class Attach(val source: String) : InboxIntent

    data object Detach : InboxIntent

    data object Send : InboxIntent

    data object Refresh : InboxIntent

    data object Retry : InboxIntent

    data class Cancel(val id: String) : InboxIntent
}

class InboxPresenter(
    private val repository: InboxRepository,
    private val files: FileTransfers? = null,
) {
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
            is InboxIntent.Attach -> {
                mutable.update { it.copy(attachment = intent.source, error = null) }
                return
            }
            InboxIntent.Detach -> {
                mutable.update { it.copy(attachment = null, error = null) }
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
                    is InboxIntent.Attach -> Unit
                    InboxIntent.Detach -> Unit
                    InboxIntent.Send -> {
                        val value = mutable.value
                        val recipient = value.recipient ?: throw SyncFailure("Choose a recipient.")
                        // The file is queued first so that the message can name it; if the
                        // message is then refused, the file does not go out alone.
                        val file =
                            value.attachment?.let { source ->
                                (files ?: throw SyncFailure("Files are unavailable."))
                                    .queueUpload(recipient, source)
                            }
                        try {
                            repository.queueText(recipient, value.draft, file)
                        } catch (failure: Exception) {
                            if (file != null)
                                withContext(NonCancellable) {
                                    try {
                                        files?.cancel(file)
                                    } catch (_: Exception) {
                                        // The entry stays on Files, where it can be cancelled.
                                    }
                                }
                            throw failure
                        }
                        mutable.update {
                            it.copy(
                                draft =
                                    if (it.draft == value.draft && it.recipient == value.recipient) ""
                                    else it.draft,
                                attachment =
                                    if (it.attachment == value.attachment) null else it.attachment,
                            )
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
