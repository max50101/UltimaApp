package app.ultima.platform.desktop

import java.nio.file.Files
import java.nio.file.Path

internal fun interface FocusApplicationCatalog {
    fun applications(): Map<String, Set<Path>>
}

/** Closed catalog of native ELF launchers, including the per-user Flatpak Steam data root. */
internal class NativeSteamCatalog(
    private val home: Path = Path.of(System.getProperty("user.home"))
) : FocusApplicationCatalog {
    override fun applications(): Map<String, Set<Path>> {
        val flatpak = home.resolve(".var/app/com.valvesoftware.Steam")
        val layouts = setOf("ubuntu12_32", "steamrt64")
        val candidates =
            listOf(
                    home.resolve(".local/share/Steam"),
                    home.resolve(".steam/steam"),
                    flatpak.resolve(".local/share/Steam"),
                    flatpak.resolve("data/Steam"),
                )
                .flatMap { root -> layouts.map { root.resolve("$it/steam") } }
        val binaries = candidates.mapNotNull { candidate ->
            try {
                candidate.toRealPath().takeIf {
                    it.fileName.toString() == "steam" &&
                        it.parent?.fileName?.toString() in layouts &&
                        (!candidate.startsWith(flatpak) || it.startsWith(flatpak.toRealPath())) &&
                        Files.isRegularFile(it) &&
                        Files.isExecutable(it) &&
                        Files.newInputStream(it).use { input ->
                            input.readNBytes(4).contentEquals(byteArrayOf(0x7f, 0x45, 0x4c, 0x46))
                        }
                }
            } catch (_: java.io.IOException) {
                null
            }
        }
        return binaries.toSet().takeIf { it.isNotEmpty() }?.let { mapOf("steam" to it) }.orEmpty()
    }
}
