package app.ultima.presentation

import app.ultima.domain.*
import kotlin.test.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class InboxPresenterTest {
    private class Repository : InboxRepository {
        var reject = true
        var items = emptyList<InboxItem>()
        val cancelledSends = mutableListOf<String>()
        var pending: CompletableDeferred<Unit>? = null
        val started = CompletableDeferred<Unit>()
        val sent = mutableListOf<Pair<String, String>>()
        val files = mutableListOf<String?>()

        override suspend fun inboxStatus() =
            InboxStatus(true, listOf(PairedDevice("laptop", "Laptop", false)), items)

        override suspend fun queueText(recipient: String, text: String, fileId: String?) {
            if (reject) throw SyncFailure("Local save failed")
            started.complete(Unit)
            pending?.await()
            sent.add(recipient to text)
            files.add(fileId)
        }

        override suspend fun refreshInbox() = Unit

        override suspend fun retryInbox() = Unit

        override suspend fun cancelInbox(id: String) {
            cancelledSends.add(id)
        }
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
    private class Transfers : FileTransfers {
        val queued = mutableListOf<Pair<String, String>>()
        val cancelled = mutableListOf<String>()

        override suspend fun status() = FileTransferStatus()

        override suspend fun queueUpload(recipient: String, source: String): String {
            queued.add(recipient to source)
            return "file-${queued.size}"
        }

        override suspend fun save(id: String, destination: String) = Unit

        override suspend fun retry(id: String) = Unit

        override suspend fun cancel(id: String) {
            cancelled.add(id)
        }

        override suspend fun refresh() = Unit

        override suspend fun step() = false
    }

    @Test
    fun anAttachedFileIsQueuedOnlyOnSendAndNamedByTheMessage() = runBlocking {
        val repository = Repository().apply { reject = false }
        val transfers = Transfers()
        val presenter = InboxPresenter(repository, transfers)
        presenter.handle(InboxIntent.Recipient("laptop"))
        presenter.handle(InboxIntent.Attach("/home/me/first.pdf"))
        presenter.handle(InboxIntent.Attach("/home/me/plan.pdf"))
        assertTrue(transfers.queued.isEmpty())
        presenter.handle(InboxIntent.Send)
        assertEquals(listOf("laptop" to "/home/me/plan.pdf"), transfers.queued)
        // A file alone is sent under its name, never with an empty text.
        assertEquals(listOf("laptop" to "plan.pdf"), repository.sent)
        assertEquals(listOf<String?>("file-1"), repository.files)
        assertNull(presenter.state.value.attachment)

        // Removed before sending: the message goes without a file.
        presenter.handle(InboxIntent.Attach("/home/me/other.pdf"))
        presenter.handle(InboxIntent.Detach)
        presenter.handle(InboxIntent.Draft("Only text"))
        presenter.handle(InboxIntent.Send)
        assertEquals(1, transfers.queued.size)
        assertEquals(listOf<String?>("file-1", null), repository.files)
    }

    @Test
    fun aFileDoesNotGoOutAloneWhenItsMessageIsRefused() = runBlocking {
        val repository = Repository()
        val transfers = Transfers()
        val presenter = InboxPresenter(repository, transfers)
        presenter.handle(InboxIntent.Recipient("laptop"))
        presenter.handle(InboxIntent.Draft("With a file"))
        presenter.handle(InboxIntent.Attach("/home/me/plan.pdf"))
        presenter.handle(InboxIntent.Send)
        assertEquals(listOf("file-1"), transfers.cancelled)
        assertEquals("Local save failed", presenter.state.value.error)
        assertEquals("With a file", presenter.state.value.draft)
        assertEquals("/home/me/plan.pdf", presenter.state.value.attachment)
    }

    @Test
    fun cancellingAWaitingMessageWithdrawsItsFileAndAnOversizedTextCopiesNothing() = runBlocking<Unit> {
        val repository =
            Repository().apply {
                reject = false
                items =
                    listOf(
                        InboxItem("waiting", "Laptop", "a", InboxDelivery.QUEUED, 1, fileId = "f1"),
                        InboxItem("sent", "Laptop", "b", InboxDelivery.SENT, 2, fileId = "f2"),
                    )
            }
        val transfers = Transfers()
        val presenter = InboxPresenter(repository, transfers)
        presenter.handle(InboxIntent.Cancel("waiting"))
        presenter.handle(InboxIntent.Cancel("sent"))
        assertEquals(listOf("waiting", "sent"), repository.cancelledSends)
        assertEquals(listOf("f1"), transfers.cancelled)

        presenter.handle(InboxIntent.Recipient("laptop"))
        presenter.handle(InboxIntent.Draft("x".repeat(16385)))
        presenter.handle(InboxIntent.Attach("/home/me/plan.pdf"))
        presenter.handle(InboxIntent.Send)
        assertTrue(transfers.queued.isEmpty())
        assertTrue(repository.sent.isEmpty())
        assertNotNull(presenter.state.value.error)
    }

}
