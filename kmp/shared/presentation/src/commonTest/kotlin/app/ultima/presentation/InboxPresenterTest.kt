package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class InboxPresenterTest {
    private class Repository : InboxRepository {
        var reject = true
        var pending: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        val sent = mutableListOf<Pair<String, String>>()

        override suspend fun inboxStatus() =
            InboxStatus(true, listOf(PairedDevice("laptop", "Laptop", false)))

        override suspend fun queueText(recipient: String, text: String, fileId: String?) {
            if (reject) throw SyncFailure("Local save failed")
            started.complete(Unit)
            pending?.await()
            sent.add(recipient to text)
        }

        override suspend fun refreshInbox() = Unit

        override suspend fun retryInbox() = Unit

        override suspend fun cancelInbox(id: String) = Unit
    }

    @Test
    fun sendsOnlyAfterSelectionAndPreservesDraftUntilDurableQueueAcceptsIt() = runBlocking {
        val repository = Repository()
        val presenter = InboxPresenter(repository)
        presenter.handle(InboxIntent.Draft("Keep this text"))
        presenter.handle(InboxIntent.Send)
        assertEquals("Keep this text", presenter.state.value.draft)
        assertTrue(repository.sent.isEmpty())
        presenter.handle(InboxIntent.Recipient("laptop"))
        presenter.handle(InboxIntent.Send)
        assertEquals("Keep this text", presenter.state.value.draft)
        assertEquals("Local save failed", presenter.state.value.error)
        repository.reject = false
        presenter.handle(InboxIntent.Send)
        assertEquals(listOf("laptop" to "Keep this text"), repository.sent)
        assertEquals("", presenter.state.value.draft)
    }

    @Test
    fun editingDuringAQueueCommitKeepsTheNewDraft() = runBlocking {
        val repository =
            Repository().apply {
                reject = false
                pending = CompletableDeferred()
            }
        val presenter = InboxPresenter(repository)
        presenter.handle(InboxIntent.Recipient("laptop"))
        presenter.handle(InboxIntent.Draft("First text"))
        val send = launch { presenter.handle(InboxIntent.Send) }
        repository.started.await()
        presenter.handle(InboxIntent.Draft("Next text"))
        repository.pending!!.complete(Unit)
        send.join()
        assertEquals("Next text", presenter.state.value.draft)
        assertEquals(listOf("laptop" to "First text"), repository.sent)
    }
}
