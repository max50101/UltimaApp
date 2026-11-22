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
            onNodeWithText("Send something").performClick()
            onNodeWithText("Text to send").performTextInput("Send this deliberately")
            onNodeWithText("Queue text").assertIsNotEnabled()
            onNodeWithText("Choose recipient").performClick()
            onNodeWithText("Laptop").performClick()
            onNodeWithText("Queue text").assertIsEnabled().performClick()
            assertTrue(InboxIntent.Send in events)
            onNodeWithText("Close composer").performScrollTo().performClick()
            onNodeWithText("Received · select text to copy").performScrollTo().assertIsDisplayed()
            onNodeWithText("A link to keep: https://example.test").assertIsDisplayed()
            File("build/reports/m6-inbox.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }
}
