package app.ultima.ui

import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class InboxScreenTest {
    @org.junit.Test(timeout = 30000)
    fun onlyReceivedImagesOfferPreviewAndViewingDoesNotSave() = runDesktopComposeUiTest(width = 600, height = 420) {
        val viewed = mutableListOf<String>()
        val image = FileTransferItem("one", "shot.PNG", "Mac", 123, 0, TransferDirection.INCOMING, TransferPhase.AVAILABLE)
        setContent {
            CompositionLocalProvider(LocalInboxImage provides { viewed.add(it.id) }) {
                androidx.compose.foundation.layout.Column {
                    FileTransferCard(image, false, false, {}, { _, _ -> fail("Unexpected save") })
                    InboxImageButton(image.copy(name = "work.pdf"), false)
                    InboxImageButton(image.copy(direction = TransferDirection.OUTGOING), false)
                    InboxImageButton(image.copy(phase = TransferPhase.EXPIRED), false)
                }
            }
        }
        onNodeWithText("View image").assertIsDisplayed().performClick()
        assertEquals(listOf("one"), viewed)
        onNodeWithText("Save as…").assertExists()
    }

    @org.junit.Test(timeout = 30000)
    fun recipientSelectionIsExplicitAndReceivedTextRequiresManualCopy() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            var state by
                mutableStateOf(
                    InboxState(
                        status =
                            InboxStatus(
                                true,
                                listOf(PairedDevice("laptop", "Laptop", false)),
                                listOf(
                                    InboxItem(
                                        "received",
                                        "Laptop",
                                        "A link to keep: https://example.test",
                                        InboxDelivery.RECEIVED,
                                        1,
                                    )
                                ),
                            )
                    )
                )
            val events = mutableListOf<InboxIntent>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.INBOX, loading = false),
                    {},
                    {},
                    inbox = state,
                    onInbox = { intent ->
                        events.add(intent)
                        state =
                            when (intent) {
                                is InboxIntent.Draft -> state.copy(draft = intent.text)
                                is InboxIntent.Recipient -> state.copy(recipient = intent.id)
                                else -> state
                            }
                    },
                    workspaceActions = { WorkspaceMenu("Personal", true, false, {}, {}, {}) },
                )
            }
            onNodeWithText("New message").performClick()
            onNodeWithText("Text to send").performTextInput("Send this deliberately")
            onNodeWithText("Queue text").assertIsNotEnabled()
            onNodeWithText("Choose recipient").performClick()
            onNodeWithText("Laptop").performClick()
            onNodeWithText("Queue text").assertIsEnabled().performClick()
            assertTrue(InboxIntent.Send in events)
            onNodeWithText("Close composer").performScrollTo().performClick()
            onNodeWithText("Received · select text to copy").performScrollTo().assertIsDisplayed()
            onNodeWithText("A link to keep: https://example.test").assertIsDisplayed()
            // Files live on their own tab; nothing of them shows among the messages.
            onNodeWithText("Choose file to send").assertDoesNotExist()
            onNodeWithTag("inbox-tab-files").performClick()
            onNodeWithText("A link to keep: https://example.test").assertDoesNotExist()
            onNodeWithText("Queue text").assertDoesNotExist()
            onNodeWithTag("inbox-tab-messages").performClick()
            File("build/reports/m6-inbox.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }

    @org.junit.Test(timeout = 30000)
    fun filesHaveTheirOwnTabRecipientAndCount() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            val chosen = mutableListOf<String>()
            val refreshed = mutableListOf<Any>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.INBOX, loading = false),
                    {},
                    {},
                    inbox =
                        InboxState(
                            status =
                                InboxStatus(
                                    true,
                                    listOf(PairedDevice("laptop", "Laptop", false)),
                                    listOf(
                                        InboxItem("queued", "Laptop", "Later", InboxDelivery.QUEUED, 1)
                                    ),
                                )
                        ),
                    onInbox = { refreshed.add(it) },
                    files =
                        FileTransferView(
                            status =
                                FileTransferStatus(
                                    linked = true,
                                    items =
                                        listOf(
                                            FileTransferItem(
                                                "incoming",
                                                "notes.zip",
                                                "Laptop",
                                                1024,
                                                0,
                                                TransferDirection.INCOMING,
                                                TransferPhase.AVAILABLE,
                                            )
                                        ),
                                ),
                            error = "A transfer needs attention.",
                        ),
                    onFiles = { refreshed.add(it) },
                    chooseFile = { chosen.add(it) },
                )
            }
            // Each tab says how much waits on it.
            onNodeWithTag("inbox-tab-messages").assertTextEquals("Messages · 1").assertIsSelected()
            onNodeWithTag("inbox-tab-files").assertTextEquals("Files · 1")
            onNodeWithText("notes.zip").assertDoesNotExist()
            onNodeWithText("A transfer needs attention.").assertDoesNotExist()

            onNodeWithTag("inbox-tab-files").performClick()
            onNodeWithText("notes.zip").assertIsDisplayed()
            onNodeWithText("A transfer needs attention.").assertIsDisplayed()
            onNodeWithText("Later").assertDoesNotExist()
            onNodeWithText("Refresh").performClick()
            assertEquals(listOf<Any>(FileIntent.Refresh), refreshed)

            // The file recipient is chosen here, not borrowed from the message composer.
            onNodeWithText("Send a file").performClick()
            onNodeWithText("Choose file to send").assertIsNotEnabled()
            onNodeWithText("Choose recipient").performClick()
            onNodeWithText("Laptop").performClick()
            onNodeWithText("Choose file to send").assertIsEnabled().performClick()
            assertEquals(listOf("laptop"), chosen)
        }
    @org.junit.Test(timeout = 30000)
    fun aMessageShowsItsFileAndTheComposerAttachesOne() =
        runDesktopComposeUiTest(width = 1440, height = 1000) {
            fun file(id: String, name: String, direction: TransferDirection, phase: TransferPhase) =
                FileTransferItem(id, name, "Laptop", 2048, 0, direction, phase, attached = true)
            var state by
                mutableStateOf(
                    InboxState(
                        status =
                            InboxStatus(
                                true,
                                listOf(PairedDevice("laptop", "Laptop", false)),
                                listOf(
                                    InboxItem(
                                        "with-file",
                                        "Laptop",
                                        "",
                                        InboxDelivery.RECEIVED,
                                        2,
                                        fileId = "arrived",
                                    ),
                                    InboxItem(
                                        "waiting",
                                        "Laptop",
                                        "The file follows",
                                        InboxDelivery.RECEIVED,
                                        1,
                                        fileId = "missing",
                                    ),
                                ),
                            ),
                        recipient = "laptop",
                    )
                )
            val saves = mutableListOf<String>()
            var picker = 0
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.INBOX, loading = false),
                    {},
                    {},
                    inbox = state,
                    onInbox = { intent ->
                        state =
                            when (intent) {
                                is InboxIntent.Detach -> state.copy(attachment = null)
                                else -> state
                            }
                    },
                    files =
                        FileTransferView(
                            status =
                                FileTransferStatus(
                                    linked = true,
                                    items =
                                        listOf(
                                            file(
                                                "arrived",
                                                "plan.pdf",
                                                TransferDirection.INCOMING,
                                                TransferPhase.AVAILABLE,
                                            ),
                                            // Not the message's file: it goes the other way.
                                            file(
                                                "missing",
                                                "someone-elses.bin",
                                                TransferDirection.OUTGOING,
                                                TransferPhase.UPLOADED,
                                            ),
                                        ),
                                ),
                            error = "The file could not be saved.",
                        ),
                    saveFile = { id, _ -> saves.add(id) },
                    attachFile = { picker++ },
                )
            }
            // The file is one line in its message, saved from here as from Files.
            onNodeWithText("plan.pdf").assertIsDisplayed()
            onNodeWithText("Save as…").performClick()
            assertEquals(listOf("arrived"), saves)
            onNodeWithText("The file follows").assertIsDisplayed()
            onNodeWithText("someone-elses.bin").assertDoesNotExist()
            onNodeWithTag("message-file-error").assertTextEquals("The file could not be saved.")
            onNodeWithText("Not on this device.", substring = true).assertIsDisplayed()

            onNodeWithText("New message").performClick()
            onNodeWithText("Queue text").assertIsNotEnabled()
            onNodeWithText("Attach file").performClick()
            assertEquals(1, picker)
            state = state.copy(attachment = "/home/me/private folder/notes.zip")
            // Only the name is shown, and a file alone is enough to send.
            onNodeWithTag("inbox-attachment").assertTextEquals("Attached: notes.zip")
            onNodeWithText("Queue text and file").assertIsEnabled()
            onNodeWithText("Remove").performClick()
            onNodeWithTag("inbox-attachment").assertDoesNotExist()
            onNodeWithText("Queue text").assertIsNotEnabled()

            onNodeWithTag("inbox-tab-files").performClick()
            onAllNodesWithText("Attached to a message").assertCountEquals(2)
        }

}
