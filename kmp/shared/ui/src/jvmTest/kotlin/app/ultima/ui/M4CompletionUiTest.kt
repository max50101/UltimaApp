package app.ultima.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.asSkiaBitmap
import org.jetbrains.skia.Image
import java.io.File
import app.ultima.domain.*
import app.ultima.presentation.*
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class M4CompletionUiTest {
    @org.junit.Test(timeout=30000) fun lockedWorkspaceHidesTasksTimersAndPendingForms()=runDesktopComposeUiTest(width=1440,height=900) {
        val task=Task("secret","owner",TaskDraft("Private task"),1,1)
        val running=TrackedSession("time","secret","Private activity",0,TimerStatus.RUNNING,1,5000,false,false)
        setContent { DesktopWorkspaceScreen(TaskBoardState(tasks=listOf(task),loading=false),ActivityState(time=TimeOverview(listOf(running),5000),loading=false,reminderEditor=ReminderEditor("secret","Private reminder","2030-01-01 12:00","UTC")),{},{},ServerState(ServerStatus(locked=true)),{},locked=true) }
        onNodeWithText("Private task").assertDoesNotExist()
        onNodeWithText("Private activity").assertDoesNotExist()
        onNodeWithText("Private reminder").assertDoesNotExist()
        onNodeWithTag("persistent-timer").assertDoesNotExist()
        onNodeWithText("Server & devices").assertIsDisplayed()
        File("build/reports/m4-locked-workspace.png").apply { parentFile.mkdirs();writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes) }
    }
    @org.junit.Test(timeout=30000) fun reminderRecipientIsAnExplicitChoice()=runDesktopComposeUiTest(width=1440,height=1000) {
        val events=mutableListOf<ActivityIntent>()
        val account=LinkedAccount(ServerConnection("https://server.example"),"account","Personal","local","Desktop")
        val server=ServerState(ServerStatus(account,connected=true,devices=listOf(PairedDevice("recipient","Laptop",false))))
        setContent { DesktopWorkspaceScreen(TaskBoardState(loading=false),ActivityState(loading=false,reminderEditor=ReminderEditor("task","Alert","2030-01-01 12:00","UTC")),{},events::add,server,{}) }
        onNodeWithText("Laptop").performScrollTo().performClick()
        assertEquals("recipient",events.filterIsInstance<ActivityIntent.ReminderDraft>().single().editor.targetDeviceId)
    }
    @org.junit.Test(timeout=30000) fun recoveryRequiresConfirmationBeforeChangingSyncMetadata()=runDesktopComposeUiTest(width=1440,height=900) {
        val events=mutableListOf<ServerIntent>()
        setContent { ServerScreen(ServerState(ServerStatus(connected=true)),events::add) }
        onNodeWithText("Recover server snapshot").performClick()
        assertFalse(events.any { it==ServerIntent.RecoverSnapshot })
        onNodeWithText("Recover snapshot").performClick()
        assertTrue(events.contains(ServerIntent.RecoverSnapshot))
    }
}
