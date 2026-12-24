package app.ultima.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import app.ultima.domain.*
import app.ultima.presentation.*
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class ServerUiTest {
    @org.junit.Test(timeout = 30000)
    fun vpnRouteCanBeSelectedAndRemovedWhileOffline() = runDesktopComposeUiTest(width = 1100, height = 1150) {
        val events = mutableListOf<ServerIntent>()
        val account = LinkedAccount(ServerConnection("https://192.168.1.2:8443", "ab".repeat(32)), "a", "Personal", "mac", "Mac")
        var state by mutableStateOf(ServerState(ServerStatus(account), vpnAddress = ""))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Set up VPN route").performClick()
        onNodeWithText("Verify and enable auto-switching").assertIsNotEnabled()
        onNodeWithTag("server-vpn-address").performTextInput("10.8.1.2")
        onNodeWithText("Verify and enable auto-switching").performClick()
        assertEquals(ServerIntent.SetVpnRoute("10.8.1.2"), events.last())
        runOnIdle { state = state.copy(vpnAddress = "10.8.1.2") }
        onNodeWithText("Auto · LAN or VPN (10.8.1.2)").performClick()
        onNodeWithText("Use direct connection").performClick()
        assertEquals(ServerIntent.SetVpnRoute(""), events.last())
    }

    @org.junit.Test(timeout = 30000)
    fun hostControlsRequireConfirmationAndRemainAvailableOffline() = runDesktopComposeUiTest(width = 1100, height = 1150) {
        val events = mutableListOf<ServerIntent>()
        val account = LinkedAccount(ServerConnection("https://pc"), "a", "Personal", "pc", "PC")
        val state = ServerState(ServerStatus(account, reconnecting = true), host = LocalServer(true, "healthy", true, "abc"))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Reconnecting").assertExists()
        onNodeWithText("Stop server").performScrollTo().performClick()
        assertTrue(events.isEmpty())
        onNodeWithText("Cancel").performClick()
        assertTrue(events.isEmpty())
        onNodeWithText("Restart server").performClick()
        onNodeWithText("Confirm").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.ManageHost(HostAction.RESTART)), events)
    }

    @org.junit.Test(timeout = 30000) fun pairingRequiresVisibleConsentsAndKeepsCredentialsMasked() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        val events = mutableListOf<ServerIntent>()
        setContent { MaterialTheme { ServerScreen(ServerState(), events::add) } }
        // The manual fields are the Advanced alternative to the connection link.
        onNodeWithText("Server URL").assertDoesNotExist()
        onNodeWithText("Connect").performScrollTo().assertIsNotEnabled()
        onNodeWithText("Advanced: enter details manually").performScrollTo().performClick()
        onNodeWithText("Server URL").performTextClearance()
        onNodeWithText("Server URL").performTextInput("http://127.0.0.1:8080")
        onNodeWithText("One-use pairing code").performTextInput("private-code")
        onNodeWithText("Link this workspace and its existing local records to this account").performScrollTo().performClick()
        onNodeWithText("Keep credentials only until the app closes (re-pair next time)").performScrollTo().performClick()
        onNodeWithText("Connect").performScrollTo().performClick()
        val intent = events.filterIsInstance<ServerIntent.Pair>().single()
        assertTrue(intent.linkGuest)
        assertTrue(intent.sessionOnly)
        assertEquals("private-code", intent.code)
    }
    @org.junit.Test(timeout = 30000) fun aNewDeviceJoinsByAccountIdOnTheServerItFound() = runDesktopComposeUiTest(width = 1100, height = 1300) {
        val events = mutableListOf<ServerIntent>()
        var state by mutableStateOf(ServerState(joinAvailable = true, defaultDeviceName = "Mac"))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        // The search starts by itself; the link form stays as the alternative.
        assertEquals(listOf<ServerIntent>(ServerIntent.FindServers), events)
        onNodeWithText("Or connect with a link").performScrollTo().assertIsDisplayed()
        state = state.copy(join = JoinView(JoinStage.ENTER, listOf("https://192.168.0.100:8443")))
        onNodeWithText("Server found: https://192.168.0.100:8443").performScrollTo().assertIsDisplayed()
        onNodeWithTag("account-id").performTextInput("482 119 034")
        // Linking the local records stays an explicit choice.
        onNodeWithText("Join").performScrollTo().assertIsNotEnabled()
        onNode(hasText("Link this workspace and its existing local records to this account") and hasAnyAncestor(hasTestTag("account-join"))).performScrollTo().performClick()
        onNodeWithText("Join").performScrollTo().performClick()
        assertEquals(
            ServerIntent.StartJoin("https://192.168.0.100:8443", "482 119 034", "Mac", true, false),
            events.filterIsInstance<ServerIntent.StartJoin>().single(),
        )
        state = state.copy(join = JoinView(JoinStage.COMPARE, code = "048213"))
        onNodeWithTag("join-code").performScrollTo().assertTextEquals("048 213")
        File("build/reports/screens-account-join.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout = 30000) fun allowNeedsTheCodeAndTheUsersComparison() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val events = mutableListOf<ServerIntent>()
        var request by mutableStateOf(JoinApproval("j1", "Mac", JoinRequestState.WAITING_FOR_REVEAL, Long.MAX_VALUE))
        setContent { MaterialTheme { JoinApprovalDialog(request, ServerState(), events::add) } }
        onNodeWithText("Allow Mac to join?").assertIsDisplayed()
        onNodeWithText("Allow").assertIsNotEnabled()
        request = request.copy(state = JoinRequestState.READY_TO_COMPARE, code = "048213")
        onNodeWithTag("approval-code").assertTextEquals("048 213")
        onNodeWithText("Allow").assertIsNotEnabled()
        onNodeWithText("Mac shows the same code").performClick()
        onNodeWithText("Allow").performClick()
        onNodeWithText("Decline").performClick()
        assertEquals(listOf(ServerIntent.AllowJoin("j1"), ServerIntent.DeclineJoin("j1")), events)
        File("build/reports/screens-join-approval.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onNodeWithTag("join-approval").captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout = 30000) fun aConnectedDeviceShowsItsAccountId() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443"), "a", "Personal", "desktop", "Desktop")
        val state = ServerState(ServerStatus(account, connected = true, accountNumber = AccountId("482119034")), joinAvailable = true)
        setContent { MaterialTheme { ServerScreen(state) {} } }
        onNodeWithText("482 119 034").assertIsDisplayed()
        onNodeWithText("Copy").assertIsDisplayed()
        // A connected workspace offers no join form.
        onNodeWithTag("account-join").assertDoesNotExist()
    }
    @org.junit.Test(timeout = 30000) fun aLinkedWorkspaceWithoutAKeySignsInAgainWithoutTypingAnything() = runDesktopComposeUiTest(width = 1100, height = 1300) {
        val account = LinkedAccount(ServerConnection("https://192.168.0.100:8443"), "a", "Personal", "mac", "Mac")
        val events = mutableListOf<ServerIntent>()
        var state by mutableStateOf(ServerState(ServerStatus(account, connected = false, accountNumber = AccountId("482119034")), joinAvailable = true))
        setContent { MaterialTheme { ServerScreen(state) { events += it } } }
        onNodeWithText("Sign in again with your account ID").performScrollTo().assertIsDisplayed()
        onNodeWithTag("rejoin-account-id").assertTextEquals("Account ID 482 119 034")
        onNodeWithText("To add a device", substring = true).assertDoesNotExist()
        onNodeWithText("previous sign-in of this device stops working", substring = true).assertExists()
        // Nothing is searched for, and the consent to link records is not asked again.
        assertTrue(events.none { it == ServerIntent.FindServers })
        onNode(hasText("Link this workspace and its existing local records to this account") and hasAnyAncestor(hasTestTag("account-join"))).assertDoesNotExist()
        onNodeWithTag("rejoin").performScrollTo().performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.StartJoin("https://192.168.0.100:8443", "482119034", "Mac", false, false)), events)
        File("build/reports/screens-account-rejoin.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }

        // A failure returns to this first step, not to a search.
        state = state.copy(join = JoinView(JoinStage.FAILED), error = "This device was removed from your account.")
        onNode(hasText("This device was removed from your account.") and hasAnyAncestor(hasTestTag("account-join"))).assertExists()
        onNodeWithText("Try again").performScrollTo().performClick()
        assertEquals(ServerIntent.CancelJoin, events.last())

        // Linked before the number was kept: the account ID is typed once.
        events.clear()
        state = ServerState(ServerStatus(account, connected = false), joinAvailable = true)
        onNodeWithTag("rejoin").assertIsNotEnabled()
        onNodeWithTag("account-id").performScrollTo().performTextInput("482 119 034")
        onNodeWithTag("rejoin").performScrollTo().performClick()
        assertEquals(ServerIntent.StartJoin("https://192.168.0.100:8443", "482 119 034", "Mac", false, false), events.last())

        // A locked workspace is recovered another way and offers no join.
        state = ServerState(ServerStatus(account, connected = false, locked = true), joinAvailable = true)
        onNodeWithTag("account-join").assertDoesNotExist()
    }
    @org.junit.Test(timeout = 30000) fun theApprovalSaysWhoIsAskingAndRefusesWhatCannotBeAllowed() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val events = mutableListOf<ServerIntent>()
        var request by mutableStateOf(JoinApproval("j1", "Mac", JoinRequestState.READY_TO_COMPARE, Long.MAX_VALUE, "048213", JoinKind.AGAIN))
        setContent { MaterialTheme { JoinApprovalDialog(request, ServerState(), events::add) } }
        // Signing in again: named as such, with what Allow does; the code is still compared.
        onNodeWithText("Mac is signing in again").assertIsDisplayed()
        onNodeWithText("Its previous sign-in stops working.", substring = true).assertExists()
        onNodeWithText("Allow").assertIsNotEnabled()
        onNodeWithText("Mac shows the same code").performClick()
        onNodeWithText("Allow").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.AllowJoin("j1")), events)
        File("build/reports/screens-join-again.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onNodeWithTag("join-approval").captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }

        // Removed from the account, or claiming to be this device: only Decline.
        request = request.copy(id = "j2", kind = JoinKind.REMOVED)
        onNodeWithText("Mac was removed from this account").assertIsDisplayed()
        onNodeWithText("connection link", substring = true).assertExists()
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithTag("approval-code").assertDoesNotExist()
        request = request.copy(id = "j3", kind = JoinKind.THIS_DEVICE)
        onNodeWithText("A request uses this device's identity").assertIsDisplayed()
        onNodeWithText("Allow").assertDoesNotExist()
        onNodeWithText("Decline").performClick()
        assertEquals(ServerIntent.DeclineJoin("j3"), events.last())
    }
    @org.junit.Test(timeout = 30000) fun conflictsExposeFullDraftAndDeletionRequiresCopy() = runDesktopComposeUiTest(width = 1200, height = 900) {
        val events = mutableListOf<ServerIntent>()
        val conflict = TaskSyncConflict("task", "Local", "Remote", true, "This task changed on another device. Your draft is preserved.", TaskDraft("Local", "Unsynced notes"), TaskDraft("Remote", "Server notes"))
        val state = ServerState(ServerStatus(conflicts = listOf(conflict), message = "Offline draft preserved"))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Compare task details").performScrollTo().performClick()
        onNodeWithText("Your draft: Local\nTo do · Area: None · Date: None · Estimate: None\nNotes: Unsynced notes").performScrollTo().assertExists()
        onNodeWithText("Keep draft as new task").performScrollTo().performClick()
        assertTrue(events.contains(ServerIntent.Resolve("task", true)))
        File("build/reports/m4-server-conflict.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout = 30000) fun connectedScreenListsDevicesWithTheirStateAndRequests() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        val events = mutableListOf<ServerIntent>()
        val account = LinkedAccount(ServerConnection("https://server.example"), "a", "Personal", "desktop", "Desktop")
        val devices = listOf(PairedDevice("desktop", "Desktop", false), PairedDevice("laptop", "Laptop", false, seenSecondsAgo = 5), PairedDevice("old", "Old laptop", true))
        val state = ServerState(ServerStatus(account, connected = true, devices = devices, requests = listOf(PairRequest("r", "Tablet"))))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Online").assertExists()
        onNodeWithText("2 paired").performScrollTo().assertIsDisplayed()
        onNodeWithText("Online now").assertExists()
        onNodeWithText("This device").assertIsDisplayed()
        onNodeWithText("Revoked").assertIsDisplayed()
        onAllNodesWithText("Revoke")[2].assertIsNotEnabled()
        onNodeWithText("1 waiting").performScrollTo().assertIsDisplayed()
        onNodeWithText("Approve device").performClick()
        onNodeWithText("Add a device").performScrollTo().performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.Confirm("r"), ServerIntent.CreateCode), events)
        File("build/reports/screens-devices-connected.png").apply { parentFile.mkdirs(); writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout = 30000) fun deviceRevocationRequiresConfirmation() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val events = mutableListOf<ServerIntent>()
        val account = LinkedAccount(ServerConnection("https://server.example"), "a", "Personal", "desktop", "Desktop")
        val state = ServerState(ServerStatus(account, connected = true, devices = listOf(PairedDevice("laptop", "Laptop", false))))
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Revoke").performClick()
        assertFalse(events.any { it is ServerIntent.Revoke })
        onNodeWithText("Revoke device?").assertIsDisplayed()
        onAllNodesWithText("Revoke")[1].performClick()
        assertTrue(events.contains(ServerIntent.Revoke("laptop")))
    }
    @org.junit.Test(timeout = 30000) fun aPastedLinkIsTheOnlyValueNeededAndWaitingNeedsNoSecondPress() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        var state by mutableStateOf(ServerState(defaultDeviceName = "workstation"))
        val events = mutableListOf<ServerIntent>()
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("workstation").assertExists()
        onNodeWithText("Connection link").performTextInput("ultima-pair:1:abc")
        onNodeWithText("Link this workspace and its existing local records to this account").performScrollTo().performClick()
        onNodeWithText("Connect").performScrollTo().performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.PairWithLink("ultima-pair:1:abc", "workstation", true, false, false)), events)
        // The link is masked like the code it contains.
        onNodeWithText("Connection link").assert(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.EditableText, androidx.compose.ui.text.AnnotatedString("•".repeat(17))))

        state = state.copy(waitingApproval = true)
        onNodeWithText("Waiting for approval on your other device. This finishes by itself.").assertExists()
        onNodeWithText("Connect").assertDoesNotExist()
        onNodeWithText("Cancel").performScrollTo().performClick()
        assertEquals(ServerIntent.CancelPairing, events.last())
    }
    @org.junit.Test(timeout = 30000) fun addADeviceShowsOneLinkAndAsksToAllowTheRequestByItself() = runDesktopComposeUiTest(width = 1100, height = 1100) {
        val account = LinkedAccount(ServerConnection("https://server.example"), "a", "Personal", "desktop", "Desktop")
        var state by mutableStateOf(ServerState(ServerStatus(account, connected = true)))
        val events = mutableListOf<ServerIntent>()
        setContent { MaterialTheme { ServerScreen(state, events::add) } }
        onNodeWithText("Add a device").performScrollTo().performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.CreateCode), events)

        state = state.copy(pairingLink = "ultima-pair:1:secret", pairingSecondsLeft = 245)
        onNodeWithTag("add-device").performScrollTo().assertExists()
        onNodeWithText("Expires in 4:05").assertExists()
        // The link itself is never drawn; it only goes to the clipboard.
        onNodeWithText("ultima-pair:1:secret", substring = true).assertDoesNotExist()
        onNodeWithText("Waiting for the new device. Its request will appear here.").assertExists()
        onNodeWithText("Copy link").performClick()
        onNodeWithText("Copied").assertExists()

        state = state.copy(status = state.status.copy(requests = listOf(PairRequest("r1", "MacBook"))))
        onNodeWithText("Allow MacBook to join?").assertExists()
        onNodeWithText("Pairing requests").assertDoesNotExist()
        onNodeWithText("Decline").performClick()
        onNodeWithText("Allow").performClick()
        assertEquals(listOf(ServerIntent.Decline("r1"), ServerIntent.Confirm("r1")), events.takeLast(2))
        onNodeWithText("Hide link").performClick()
        assertEquals(ServerIntent.HideCode, events.last())
    }
}
