package app.ultima.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class FileTransferUiTest {
    @Test
    fun pasteImageIsAvailableInBothInboxTabsButOnlyFilesInterceptsPaste() =
        runDesktopComposeUiTest(width = 660, height = 750) {
            val requests = mutableListOf<String?>()
            setContent {
                CompositionLocalProvider(LocalPasteImage provides { requests.add(it); Unit }) {
                    InboxScreen(
                        InboxState(status = InboxStatus(linked = true), recipient = "mac"), {},
                        FileTransferView(status = FileTransferStatus(linked = true)),
                    )
                }
            }
            fun paste() = onRoot().performKeyInput {
                keyDown(Key.MetaLeft)
                pressKey(Key.V)
                keyUp(Key.MetaLeft)
            }
            onNodeWithText("Paste image").assertIsDisplayed().performClick()
            paste()
            assertEquals(listOf<String?>("mac"), requests)
            onNodeWithTag("inbox-tab-files").performClick()
            onNodeWithText("Paste image").assertIsDisplayed().performClick()
            paste()
            assertEquals(listOf<String?>("mac", null, null), requests)
        }

    @Test
    fun terminalFilesMenuOffersClipboardImageForTheSelectedComputer() =
        runDesktopComposeUiTest(width = 1280, height = 800) {
            val requests = mutableListOf<String?>()
            val remote = RemoteTerminal("pc", "PC", "r1", "Shell", 120, 40)
            setContent {
                CompositionLocalProvider(LocalPasteImage provides { requests.add(it); Unit }) {
                    TerminalsScreen(TerminalsState(filesAvailable = true, viewing = remote), {}, { _, _ -> })
                }
            }
            onNodeWithText("Files").performClick()
            onNodeWithText("Paste image…").assertIsDisplayed().performClick()
            assertEquals(listOf<String?>("pc"), requests)
        }


    @org.junit.Test(timeout = 30000)
    fun downloadRequiresExplicitSaveAndRevocationRequiresConfirmation() =
        runDesktopComposeUiTest(width = 1440, height = 1100) {
            val events = mutableListOf<FileIntent>()
            val saves = mutableListOf<String>()
            setContent {
                DesktopWorkspaceScreen(
                    TaskBoardState(loading = false),
                    ActivityState(destination = WorkspaceDestination.INBOX, loading = false),
                    {},
                    {},
                    inbox = InboxState(status = InboxStatus(linked = true)),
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
                                            ),
                                            FileTransferItem(
                                                "outgoing",
                                                "report.pdf",
                                                "Laptop",
                                                2048,
                                                2048,
                                                TransferDirection.OUTGOING,
                                                TransferPhase.UPLOADED,
                                            ),
                                        ),
                                )
                        ),
                    onFiles = { events.add(it) },
                    saveFile = { id, _ -> saves.add(id) },
                )
            }
            assertTrue(saves.isEmpty())
            onNodeWithText("notes.zip").assertDoesNotExist()
            onNodeWithTag("inbox-tab-files").performClick()
            onNodeWithText("Send a file").performClick()
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Choose file to send"))
            onNodeWithText("Choose file to send").assertIsNotEnabled()
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Close composer"))
            onNodeWithText("Close composer").performClick()
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Save as…"))
            onNodeWithText("Save as…").performClick()
            assertEquals(listOf("incoming"), saves)
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Revoke file"))
            onNodeWithText("Revoke file").performClick()
            assertTrue(events.isEmpty())
            onNodeWithText("Confirm revoke file").performClick()
            assertEquals(listOf<FileIntent>(FileIntent.Cancel("outgoing")), events)
            onNode(hasScrollToIndexAction()).performScrollToNode(hasText("notes.zip"))
            File("build/reports/m6-files-desktop.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }

    @org.junit.Test(timeout = 30000)
    fun saveReceiptDoesNotImplyReadingAndPendingReportDoesNotHideLocalSuccess() =
        runDesktopComposeUiTest(width = 1000, height = 1000) {
            setContent {
                androidx.compose.material3.MaterialTheme {
                    androidx.compose.foundation.layout.Column {
                        FileTransferCard(
                            FileTransferItem(
                                "sent",
                                "report.pdf",
                                "Laptop",
                                3,
                                3,
                                TransferDirection.OUTGOING,
                                TransferPhase.UPLOADED,
                                recipientSavedAt = 123,
                            ),
                            false,
                            false,
                            {},
                            { _, _ -> },
                        )
                        FileTransferCard(
                            FileTransferItem(
                                "saved",
                                "notes.zip",
                                "Desktop",
                                3,
                                3,
                                TransferDirection.INCOMING,
                                TransferPhase.DOWNLOADED,
                                receiptPending = true,
                            ),
                            false,
                            false,
                            {},
                            { _, _ -> },
                        )
                    }
                }
            }
            onNodeWithText("Recipient reports saved and verified").assertIsDisplayed()
            onNodeWithText("Saved and verified").assertIsDisplayed()
            onNodeWithText("Saved locally · receipt waiting to send").assertIsDisplayed()
            onNodeWithText("Read").assertDoesNotExist()
        }
}
