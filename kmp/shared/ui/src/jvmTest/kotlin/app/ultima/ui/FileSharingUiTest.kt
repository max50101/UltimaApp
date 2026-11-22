package app.ultima.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import java.io.File
import kotlin.test.*
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class FileSharingUiTest {
    @org.junit.Test(timeout = 30000)
    fun accountSharingAndRevocationRequireExplicitActions() =
        runDesktopComposeUiTest(width = 1100, height = 1600) {
            val events = mutableListOf<FileIntent>()
            val picked = mutableListOf<String>()
            val code = "a".repeat(64)
            val state =
                FileTransferView(
                    status =
                        FileTransferStatus(
                            linked = true,
                            items =
                                listOf(
                                    FileTransferItem(
                                        "upload",
                                        "staging.zip",
                                        "Sharing source",
                                        4,
                                        4,
                                        TransferDirection.OUTGOING,
                                        TransferPhase.UPLOADED,
                                        shareable = true,
                                    )
                                ),
                        )
                )
            setContent {
                MaterialTheme {
                    Column {
                        FileSharingPanel(state, false, { events.add(it) }, { picked.add(it) })
                        SharedGrantCard(
                            FileGrantItem(
                                "grant",
                                "upload",
                                "staging.zip",
                                "Recipient",
                                false,
                                "ACTIVE",
                                null,
                            ),
                            false,
                            { events.add(it) },
                        )
                    }
                }
            }
            assertTrue(events.isEmpty())
            assertTrue(picked.isEmpty())
            onNodeWithText("Choose file to share").performClick()
            assertEquals(listOf("@share"), picked)
            onNodeWithText("Grant account access").assertIsNotEnabled()
            onNodeWithText("Choose uploaded sharing source").performClick()
            onNode(hasText("staging.zip") and hasClickAction()).performClick()
            onNodeWithText("Recipient's receive code").performTextInput(code)
            onNodeWithText("Grant account access").performClick()
            assertTrue(FileIntent.Grant("upload", code) in events)
            onNodeWithText("Create receive code").performClick()
            assertTrue(FileIntent.ReceiveCode in events)
            onNodeWithText("Revoke account access").performClick()
            assertFalse(events.any { it is FileIntent.RevokeGrant })
            onNodeWithText("Confirm revoke access").performClick()
            assertTrue(FileIntent.RevokeGrant("grant") in events)
            File("build/reports/m6-sharing.png").apply {
                parentFile.mkdirs()
                writeBytes(
                    Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap())
                        .encodeToData()!!
                        .bytes
                )
            }
        }
}
