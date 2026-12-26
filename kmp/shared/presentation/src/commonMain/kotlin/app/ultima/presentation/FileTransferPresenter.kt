package app.ultima.presentation

import app.ultima.domain.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class FileTransferView(
    val status: FileTransferStatus = FileTransferStatus(),
    val busy: Boolean = false,
    val error: String? = null,
)

sealed interface FileIntent {
    data class Queue(val recipient: String, val source: String) : FileIntent

    data class Save(val id: String, val destination: String) : FileIntent

    data class Retry(val id: String) : FileIntent

    data class Cancel(val id: String) : FileIntent

    data object ReceiveCode : FileIntent

    data class Grant(val fileId: String, val code: String) : FileIntent

    data class RevokeGrant(val id: String) : FileIntent

    data object Refresh : FileIntent
}

class FileTransferPresenter(private val repository: FileTransfers) {
    private val mutable = MutableStateFlow(FileTransferView())
    val state = mutable.asStateFlow()
    private val commands = MutableStateFlow(0)

    suspend fun preview(id: String) = repository.preview(id)

    suspend fun run(): Unit = coroutineScope {
        launch {
            while (isActive) {
                try {
                    val status = repository.status()
                    mutable.update { it.copy(status = status) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutable.update {
                        it.copy(error = "File status is unavailable; queued work is retained.")
                    }
                }
                delay(500)
            }
        }
        while (isActive) {
            val progressed =
                try {
                    repository.step()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    mutable.update {
                        it.copy(error = "File service is unavailable; progress is retained.")
                    }
                    false
                }
            delay(if (progressed) 25 else 1000)
        }
    }

    suspend fun handle(intent: FileIntent) {
        commands.update { it + 1 }
        mutable.update { it.copy(busy = true, error = null) }
        try {
            when (intent) {
                is FileIntent.Queue -> repository.queueUpload(intent.recipient, intent.source)
                is FileIntent.Save -> repository.save(intent.id, intent.destination)
                is FileIntent.Retry -> repository.retry(intent.id)
                is FileIntent.Cancel -> repository.cancel(intent.id)
                FileIntent.ReceiveCode -> repository.receiveCode()
                is FileIntent.Grant -> repository.grant(intent.fileId, intent.code)
                is FileIntent.RevokeGrant -> repository.revokeGrant(intent.id)
                FileIntent.Refresh -> repository.refresh()
            }
            val status = repository.status()
            mutable.update { it.copy(status = status) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            mutable.update {
                it.copy(
                    error =
                        if (failure is SyncFailure) failure.message
                        else "File action failed. Existing files and queued work are retained."
                )
            }
        } finally {
            commands.update { it - 1 }
            mutable.update { it.copy(busy = commands.value > 0) }
        }
    }
}
