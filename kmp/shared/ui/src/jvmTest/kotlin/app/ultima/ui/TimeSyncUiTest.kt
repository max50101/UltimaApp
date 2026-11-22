package app.ultima.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import app.ultima.domain.*
import app.ultima.presentation.*
import org.jetbrains.skia.Image
import java.io.File
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class TimeSyncUiTest {
    @org.junit.Test(timeout=30000) fun remoteTimerOffersExplicitTakeoverWithoutAdvancingLocalClock() = runDesktopComposeUiTest(width=1440,height=900) {
        val events=mutableListOf<ServerIntent>()
        val time=SyncedTime(RemoteTimer("s","remote","Laptop","Focused"),false,1000,2000)
        val server=ServerState(ServerStatus(connected=true,time=time))
        setContent { DesktopWorkspaceScreen(TaskBoardState(loading=false),ActivityState(loading=false),{},{},server,events::add) }
        onNodeWithText("Last known timer: Focused on Laptop · Never synced").assertIsDisplayed()
        onNodeWithText("No active timer").assertIsDisplayed()
        onNodeWithText("Take timer here").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.TakeTimer),events)
    }
    @org.junit.Test(timeout=30000) fun overlapChoiceRequiresConfirmationAndRunningIntervalsStayDisabled() = runDesktopComposeUiTest(width=1100,height=1000) {
        val events=mutableListOf<ServerIntent>()
        val time=SyncedTime(confirmedMillis=1000,provisionalMillis=3000,reviews=listOf(
            TimeReview("closed","Focused","Desktop",0,2000,false,"Overlapping time"),
            TimeReview("open","Reading","Laptop",1,1000,true,"Still running")))
        val server=ServerState(ServerStatus(connected=true,time=time),lastSyncLabel="Synced 2 seconds ago")
        setContent { MaterialTheme { AccountTimePanel(server,events::add) } }
        onNodeWithText("Confirmed: 0:00:01 · Provisional: 0:00:03").assertIsDisplayed()
        onAllNodesWithText("Keep this interval")[1].assertIsNotEnabled()
        onAllNodesWithText("Keep this interval")[0].performClick()
        assertTrue(events.isEmpty())
        onNodeWithText("Keep this time interval?").assertIsDisplayed()
        File("build/reports/m4-time-review.png").apply { parentFile.mkdirs();writeBytes(Image.makeFromBitmap(onAllNodes(isRoot())[1].captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
        onNodeWithText("Keep interval and exclude overlaps").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.ReviewTime("closed")),events)
    }
    @org.junit.Test(timeout=30000) fun pausedSessionsExposeExplicitRefreshPagingAndResume() = runDesktopComposeUiTest(width=1100,height=1000) {
        val events=mutableListOf<ServerIntent>()
        val time=SyncedTime(pausedSessions=listOf(PausedSession("paused","Writing",0,3000)),pausedLoaded=true,morePaused=true)
        val server=ServerState(ServerStatus(connected=true,time=time))
        setContent { MaterialTheme { AccountTimePanel(server,events::add) } }
        onNodeWithText("Refresh paused sessions").performClick()
        onNodeWithText("Load more paused sessions").performClick()
        onNodeWithText("Resume Writing here").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.LoadPaused(),ServerIntent.LoadPaused(true),ServerIntent.ResumeTimer("paused")),events)
        File("build/reports/m4-paused-sessions.png").apply { parentFile.mkdirs();writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout=30000) fun activeAccountTimerDisablesOtherSessionResume() = runDesktopComposeUiTest(width=1100,height=1000) {
        val time=SyncedTime(remote=RemoteTimer("active","remote","Laptop","Reading"),pausedSessions=listOf(PausedSession("paused","Writing",0,3000)),pausedLoaded=true)
        setContent { MaterialTheme { AccountTimePanel(ServerState(ServerStatus(connected=true,time=time)),{}) } }
        onNodeWithText("Resume Writing here").assertIsNotEnabled()
        onNodeWithText("Pause the active account timer on its owning device before resuming another session.").assertIsDisplayed()
    }

    @org.junit.Test(timeout=30000) fun finishingAccountSessionNeedsConfirmation() = runDesktopComposeUiTest(width=1100,height=1000) {
        val events=mutableListOf<ServerIntent>()
        val time=SyncedTime(pausedSessions=listOf(PausedSession("paused","Writing",0,3000)),pausedLoaded=true)
        setContent { MaterialTheme { AccountTimePanel(ServerState(ServerStatus(connected=true,time=time)),events::add) } }
        onNodeWithText("Finish Writing account session").performClick()
        assertTrue(events.isEmpty())
        onNodeWithText("Finish this account session?").assertIsDisplayed()
        onNodeWithText("Finish account session").performClick()
        assertEquals(listOf<ServerIntent>(ServerIntent.FinishTimer("paused")),events)
    }

}
