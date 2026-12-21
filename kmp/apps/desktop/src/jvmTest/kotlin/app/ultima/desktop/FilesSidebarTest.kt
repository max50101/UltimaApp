package app.ultima.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.*
import app.ultima.domain.PairedDevice
import app.ultima.domain.SharedFolder
import app.ultima.ui.WorkspaceTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class FilesSidebarTest {
    private val peers = listOf(
        PairedDevice("mac001", "Maksonciks-MacBook-Air.local", false, seenSecondsAgo = 5),
        PairedDevice("3b9dfc01", "iPhone", false, seenSecondsAgo = 45),
        PairedDevice("54836a02", "iPhone", false, seenSecondsAgo = 44),
        PairedDevice("dad37303", "iPhone", false, seenSecondsAgo = 63),
    )

    private fun folder(name: String) = SharedFolder(name, "/home/user/$name", name, "", "")

    @Test
    fun shortcutsSurviveReopeningAndStayWithinTheWorkspace() {
        val root = java.nio.file.Files.createTempDirectory("favorites")
        try {
            val first = java.util.UUID.randomUUID().toString()
            val second = java.util.UUID.randomUUID().toString()
            val local = FileLocation(local = folder("Screenshots").copy(id = first))
            val remote = FileLocation(first, "Host", trail = listOf(
                PublishedFile(second, -1, 0, app.ultima.domain.ProjectRequest.ROOT, "Remote")))
            FileFavorites(root, first).save(listOf(local, remote))
            assertEquals(listOf(local, remote), FileFavorites(root, first).load())
            assertEquals(emptyList(), FileFavorites(root, second).load())
            FileFavorites(root, first).save(emptyList())
            assertEquals(emptyList(), FileFavorites(root, first).load())
        } finally { root.toFile().deleteRecursively() }
    }

    @Test
    fun fileDropsRequireTheLiveReferenceAndCorrectDirection() {
        val drops = FileDrops()
        val file = PublishedFile("test", 4, 0, "", "image.jpg")
        drops.active = FileDrops.Drag(FileLocation(local = folder("Pictures")), file, "local")
        assertEquals(false, drops.receive("local", null))
        assertEquals(false, drops.receive("stale", peers.first()))
        assertEquals(true, drops.receive("local", peers.first()))
        assertEquals(false, drops.receive("local", peers.first()))
        drops.pending = null
        drops.active = FileDrops.Drag(FileLocation("peer"), file, "remote")
        assertEquals(false, drops.receive("remote", peers.first()))
        assertEquals(true, drops.receive("remote", null))
    }

    @Test
    fun reopeningLocalFolderUpdatesShortcutWithoutMergingOtherPaths() {
        val locations = FileLocations()
        val first = FileLocation(local = folder("Screenshots"))
        val other = FileLocation(local = folder("Screenshots").copy(id = "other", path = "/home/other/Screenshots"))
        val reopened = FileLocation(local = folder("Screenshots").copy(id = "new-grant"))
        locations.visit(first)
        locations.favorites = listOf(first)
        locations.visit(other)
        locations.visit(reopened)
        assertEquals(listOf(reopened, other), locations.recent)
        assertEquals(listOf(reopened), locations.favorites)
    }

    @Test
    fun devicesAndShortcutsNavigateIndependently() = runDesktopComposeUiTest(width = 252, height = 708) {
        val locations = FileLocations()
        for (name in listOf("Android", "Sdk", "maks")) locations.visit(FileLocation(local = folder(name)))
        val events = mutableListOf<String>()
        setContent {
            WorkspaceTheme {
                FilesSidebar(locations, peers, emptyList(), locations::visit, { events += "open" },
                    { events += "share" }, {}, { events += "transfers" }, { events += "results" },
                    back = null, modifier = Modifier.fillMaxSize())
            }
        }
        onNodeWithText("This computer").assertIsNotSelected()
        onNodeWithText("maks").assertIsSelected()
        onAllNodesWithText("Online").assertCountEquals(2)
        onAllNodesWithText("Offline").assertCountEquals(2)
        onNodeWithText("Android").assertIsDisplayed()
        onNodeWithText("Share folder…").assertIsDisplayed()
        File("build/reports/files-sidebar.png").apply {
            parentFile.mkdirs()
            writeBytes(Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        }
        onNodeWithText("54836a").performClick().assertIsSelected()
        assertEquals(peers[2].id, locations.current.peer)
        onNodeWithText("3b9dfc").assertIsNotSelected()
        onNodeWithText("This computer").performClick().assertIsSelected()
        onNodeWithText("Sdk").performClick()
        runOnIdle { locations.favorites = listOf(locations.current) }
        onNodeWithText("Sdk").assertIsSelected()
        onNodeWithText("Open local folder…").performClick()
        onNodeWithText("Project results").performClick()
        onNodeWithText("Transfers").performClick()
        onNodeWithText("Share folder…").performClick()
        assertEquals(listOf("open", "results", "transfers", "share"), events)
    }

    @Test
    fun sharingAndBackStayAccessibleWithOverflow() = runDesktopComposeUiTest(width = 320, height = 400) {
        val shared = folder("Screenshots").copy(viewer = peers[1].id)
        val devices = mutableStateOf(peers)
        val folders = mutableStateOf(listOf(shared))
        val events = mutableListOf<String>()
        val locations = FileLocations()
        setContent {
            WorkspaceTheme {
                FilesSidebar(locations, devices.value, folders.value, locations::visit, {}, {},
                    { events += it; folders.value = emptyList() }, {}, null, { events += "back" },
                    Modifier.fillMaxSize())
            }
        }
        onNodeWithText("Project results").assertDoesNotExist()
        onNodeWithText("Transfers").performScrollTo().assertIsDisplayed()
        onNodeWithText("Share folder…").assertIsDisplayed()
        onNodeWithText("Sharing from here").performClick()
        onNodeWithText(shared.path).assertIsDisplayed()
        onNodeWithText("iPhone · 3b9dfc01").assertIsDisplayed()
        onNodeWithText("Stop sharing").performClick()
        onNodeWithText("Sharing from here").assertDoesNotExist()
        runOnIdle { devices.value = emptyList() }
        onNodeWithText("Share folder…").assertIsNotEnabled()
        onNodeWithText("‹ Back to files").assertIsDisplayed().performClick()
        assertEquals(listOf(shared.id, "back"), events)
    }
}
