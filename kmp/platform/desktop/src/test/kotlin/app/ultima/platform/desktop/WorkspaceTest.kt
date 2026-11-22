package app.ultima.platform.desktop

import java.nio.file.Files
import kotlin.test.*

class WorkspaceTest {
    @Test fun selectedDirectoryIsRememberedWithoutChangingAccountData() {
        val root=Files.createTempDirectory("ultima-workspaces-")
        val fallback=root.resolve("default")
        val selected=root.resolve("Other account Ω with spaces")
        val preference=root.resolve("settings/current")
        assertEquals(fallback,DesktopWorkspaces(preference,fallback).initial())
        assertTrue(DesktopWorkspaces(preference,fallback).select(selected))
        assertEquals(selected.toAbsolutePath(),DesktopWorkspaces(preference,fallback).initial())
        assertFalse(Files.exists(selected)) // Selecting a preference does not create or alter a database.
    }
    @Test fun explicitDirectoryOverrideWinsAndMalformedPreferenceFallsBack() {
        val root=Files.createTempDirectory("ultima-workspace-override-")
        val preference=root.resolve("current");Files.writeString(preference,"bad\u0000path")
        val fallback=root.resolve("default")
        assertEquals(fallback,DesktopWorkspaces(preference,fallback).initial())
        val explicit=root.resolve("explicit")
        val registry=DesktopWorkspaces(preference,fallback,explicit)
        assertTrue(registry.select(root.resolve("other")))
        assertEquals(explicit,registry.initial())
        assertEquals("bad\u0000path",Files.readString(preference))
    }
}
