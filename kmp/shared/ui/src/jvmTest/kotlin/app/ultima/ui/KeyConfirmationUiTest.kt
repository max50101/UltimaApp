package app.ultima.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import app.ultima.domain.*
import app.ultima.presentation.*
import kotlin.test.*

/** ADR-042: what the user sees of confirming device keys. */
@OptIn(ExperimentalTestApi::class)
class KeyConfirmationUiTest {
    private val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443", "cd".repeat(32)), "a", "Personal", "this", "Desktop")

    private fun connected(vararg devices: PairedDevice, available: Boolean = true) =
        ServerState(ServerStatus(account, connected = true, devices = devices.toList()), confirmAvailable = available)

    @org.junit.Test(timeout = 30000) fun theDeviceListSaysWhichKeysAreConfirmedAndOffersTheComparison() = runDesktopComposeUiTest(width = 1100, height = 1500) {
        val events = mutableListOf<ServerIntent>()
        var state by mutableStateOf(
            connected(
                PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE),
                PairedDevice("l", "Laptop", false, KeyTrust.CONFIRMED),
                PairedDevice("p", "Phone", false, KeyTrust.VOUCHED),
                PairedDevice("g", "Gone", true, KeyTrust.UNCONFIRMED),
            )
        )
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Confirmed on this device").performScrollTo().assertIsDisplayed()
        onNodeWithText("Confirmed by another of your devices").assertExists()
        onAllNodesWithText("Confirmed").assertCountEquals(2)
        // Everything in use is confirmed, and a removed device needs nothing: no comparison is offered.
        onNodeWithTag("confirm-devices").assertDoesNotExist()
        onNodeWithText("Not confirmed").assertDoesNotExist()

        state = connected(
            PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE),
            PairedDevice("l", "Laptop", false, KeyTrust.UNCONFIRMED),
            PairedDevice("p", "Phone", false, KeyTrust.CHANGED),
        )
        onNodeWithText("Not confirmed").performScrollTo().assertIsDisplayed()
        onNodeWithText("Keys changed").assertExists()
        onNodeWithText("Its keys changed since you confirmed them", substring = true).assertExists()
        onNodeWithText("the server alone is not believed", substring = true).assertExists()
        onNodeWithText("must be confirmed again after every start", substring = true).assertExists()
        events.clear()
        onNodeWithTag("compare-number").performScrollTo().performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.CompareNumber), events.filterNot { it == ServerIntent.RefreshDevices })

        // When the server could not be asked, nothing is claimed either way.
        state = connected(PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE), PairedDevice("l", "Laptop", false, KeyTrust.UNKNOWN))
        onNodeWithText("Not checked").performScrollTo().assertIsDisplayed()
        onNodeWithText("Could not be checked now", substring = true).assertExists()
        onNodeWithText("Confirmed").assertDoesNotExist()

        // A runtime without device keys shows the list as before.
        state = connected(PairedDevice("this", "Desktop", false), PairedDevice("l", "Laptop", false), available = false)
        onNodeWithText("Paired device").assertExists()
        onNodeWithText("Not confirmed").assertDoesNotExist()
        onNodeWithTag("confirm-devices").assertDoesNotExist()
    }

    @org.junit.Test(timeout = 30000) fun theComparisonShowsTheNumberAndEndsOnlyOnTheOtherDevice() = runDesktopComposeUiTest(width = 1100, height = 1300) {
        val events = mutableListOf<ServerIntent>()
        val devices = arrayOf(PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE), PairedDevice("l", "Laptop", false, KeyTrust.UNCONFIRMED))
        var state by mutableStateOf(connected(*devices).copy(join = JoinView(JoinStage.WAITING)))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithTag("key-comparison").assertIsDisplayed()
        onNodeWithText("press Show the number there", substring = true).assertExists()
        onNodeWithTag("compare-code").assertDoesNotExist()
        // A second comparison cannot be started while one runs.
        onNodeWithTag("compare-number").performScrollTo().assertIsNotEnabled()

        state = state.copy(join = JoinView(JoinStage.COMPARE, code = "048213"))
        onNodeWithTag("compare-code").performScrollTo().assertTextEquals("048 213")
        onNodeWithText("Only if the two numbers are exactly the same", substring = true).assertExists()
        // Nothing here says "they match": that is said on the other device and asked afterwards.
        onNodeWithTag("key-check").assertDoesNotExist()
        events.clear()
        onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(ServerIntent.CancelJoin, events.last())

        state = state.copy(join = JoinView(JoinStage.DECLINED))
        onNodeWithText("Nothing was confirmed.", substring = true).assertExists()
        onNodeWithText("Close").performScrollTo().performClick()
        assertEquals(ServerIntent.CancelJoin, events.last())
    }

    @org.junit.Test(timeout = 30000) fun theQuestionNamesTheNumberAndBothAnswersAreExplicit() = runDesktopComposeUiTest(width = 1100, height = 1300) {
        val events = mutableListOf<ServerIntent>()
        var state by mutableStateOf(connected(PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE)).copy(keyCheck = KeyCheck("048213")))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithTag("key-check").assertIsDisplayed()
        onNodeWithTag("key-check-code").assertTextEquals("048 213")
        onNodeWithText("Answer yes only if you looked at both", substring = true).assertExists()
        // The button that confirms repeats the number it confirms.
        onNodeWithText("Yes, it showed 048 213").assertExists()
        events.clear()
        onNodeWithTag("key-check-different").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.AnswerKeyCheck(false)), events.filterNot { it == ServerIntent.RefreshDevices })
        events.clear()
        onNodeWithTag("key-check-same").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.AnswerKeyCheck(true)), events.filterNot { it == ServerIntent.RefreshDevices })
        state = state.copy(keyCheck = null)
        onNodeWithTag("key-check").assertDoesNotExist()
    }

    @org.junit.Test(timeout = 30000) fun theApprovalForAConnectedDeviceSaysThatOnlyKeysAreConfirmed() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val events = mutableListOf<ServerIntent>()
        val request = JoinApproval("j1", "Mac", JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213", JoinKind.CONFIRM)
        setContent { MaterialTheme { JoinApprovalDialog(request, ServerState(), events::add) } }
        onNodeWithText("Confirm Mac?").assertIsDisplayed()
        onNodeWithText("Nothing about its sign-in changes.", substring = true).assertExists()
        onNodeWithText("Its previous sign-in stops working.", substring = true).assertDoesNotExist()
        onNodeWithTag("approval-code").assertTextEquals("048 213")
        // Allow stays off until the user says the other device shows the same.
        onNodeWithText("Allow").assertIsNotEnabled()
        onNodeWithText("Mac shows the same code").performClick()
        onNodeWithText("Allow").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.AllowJoin("j1")), events)
    }

    @org.junit.Test(timeout = 30000) fun theNumberIsShownOnlyWhenAskedAndTheTickStartsEmptyForEveryRequest() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val events = mutableListOf<ServerIntent>()
        var request by mutableStateOf(JoinApproval("j1", "Mac", JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE))
        setContent { MaterialTheme { JoinApprovalDialog(request, ServerState(), events::add) } }
        // Before the user asks, no number, no Allow.
        onNodeWithTag("approval-code").assertDoesNotExist()
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText("only if you started this on Mac yourself", substring = true).assertExists()
        onNodeWithTag("show-join-number").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.ShowJoinNumber("j1")), events)

        request = request.copy(state = JoinRequestState.READY_TO_COMPARE, code = "048213")
        onNodeWithTag("show-join-number").assertDoesNotExist()
        onNodeWithText("Mac shows the same code").performClick()
        onNodeWithText("Allow").assertIsEnabled()
        // Another request, or another number for the same one: the tick is gone.
        request = request.copy(id = "j2")
        onNodeWithText("Allow").assertIsNotEnabled()
        onNodeWithText("Mac shows the same code").performClick()
        onNodeWithText("Allow").assertIsEnabled()
        request = request.copy(code = "111222")
        onNodeWithText("Allow").assertIsNotEnabled()
    }

    @org.junit.Test(timeout = 30000) fun aComparisonCutShortIsToldAndARemovedOrKeylessDeviceIsNotOfferedOne() = runDesktopComposeUiTest(width = 1100, height = 1500) {
        val events = mutableListOf<ServerIntent>()
        var state by mutableStateOf(
            connected(
                PairedDevice("this", "Desktop", false, KeyTrust.THIS_DEVICE),
                PairedDevice("l", "Laptop", false, KeyTrust.REMOVED),
            ).copy(joinWarning = "The request of Mac that this device showed a number for was taken away or changed by the server.")
        )
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithTag("join-warning").assertIsDisplayed()
        onNodeWithText("taken away or changed by the server", substring = true).assertExists()
        onNodeWithTag("dismiss-join-warning").performClick()
        assertEquals(ServerIntent.DismissJoinWarning, events.last())
        // A device that was removed says so, whatever the server shows for it.
        onNodeWithText("Removed").performScrollTo().assertIsDisplayed()
        onNodeWithText("accepts nothing from it any more", substring = true).assertExists()

        // This device has no usable keys of its own: no comparison is offered, with the reason.
        state = connected(PairedDevice("this", "Desktop", false, KeyTrust.UNCONFIRMED), PairedDevice("l", "Laptop", false, KeyTrust.UNCONFIRMED))
        onNodeWithTag("join-warning").assertDoesNotExist()
        onNodeWithTag("confirm-devices").performScrollTo().assertIsDisplayed()
        onNodeWithText("has no usable keys of its own", substring = true).assertExists()
        onNodeWithTag("compare-number").assertDoesNotExist()
    }

    @org.junit.Test(timeout = 30000) fun theNextRequestCarriesTheWarningAboutTheOneBefore() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val request = JoinApproval("j2", "Mac", JoinRequestState.WAITING_FOR_APPROVER, Long.MAX_VALUE)
        setContent { MaterialTheme { JoinApprovalDialog(request, ServerState(joinWarning = "The request of Mac was taken away. That does not happen by itself."), {}) } }
        onNodeWithTag("approval-warning").assertIsDisplayed()
        onNodeWithTag("show-join-number").assertIsDisplayed()
    }
}
