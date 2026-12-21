package app.ultima.desktop

import app.ultima.domain.ProjectRequest
import app.ultima.domain.SharedFolder
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.*
import java.nio.file.attribute.PosixFilePermissions

/** Workspace-local shortcuts. Never restore a share or translate a remote name into a local path. */
internal class FileFavorites(workspace: Path, owner: String?) {
    private val file = workspace.resolve(".file-favorites-" + (owner?.also { require(ProjectRequest.uuid.matches(it)) } ?: "local"))

    fun load(): List<FileLocation> {
        if (Files.notExists(file, NOFOLLOW_LINKS)) return emptyList()
        require(Files.isRegularFile(file, NOFOLLOW_LINKS) && Files.size(file) <= 2_097_152)
        return DataInputStream(Files.newInputStream(file, NOFOLLOW_LINKS).buffered()).use { input ->
            fun id() = input.readUTF().also { require(ProjectRequest.uuid.matches(it) && it != ProjectRequest.ROOT) }
            require(input.readInt() == 1)
            List(input.readInt().also { require(it in 0..128) }) {
                if (input.readBoolean()) {
                    val path = Path.of(input.readUTF())
                    require(path.isAbsolute && path.parent != null && path.normalize() == path)
                    FileLocation(local = SharedFolder(id(), path.toString(), path.fileName.toString(), input.readUTF(), ""))
                } else {
                    val peer = id()
                    val name = input.readUTF()
                    var parent = ProjectRequest.ROOT
                    val trail = List(input.readInt().also { require(it in 1..128) }) {
                        PublishedFile(id(), -1, 0, parent, input.readUTF()).also { parent = it.id }
                    }
                    FileLocation(peer, name, trail = trail)
                }
            }.distinctBy { it.locationKey }
        }
    }

    fun save(items: List<FileLocation>) {
        require(items.size <= 128)
        val temp = Files.createTempFile(file.parent, ".favorites-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        try {
            DataOutputStream(Files.newOutputStream(temp).buffered()).use { out ->
                out.writeInt(1)
                out.writeInt(items.size)
                for (item in items) {
                    val local = item.local
                    out.writeBoolean(local != null)
                    if (local != null) {
                        require(item.trail.isEmpty())
                        out.writeUTF(local.path)
                        out.writeUTF(local.id)
                        out.writeUTF(local.key)
                    } else {
                        out.writeUTF(requireNotNull(item.peer))
                        out.writeUTF(item.name)
                        require(item.trail.size in 1..128)
                        out.writeInt(item.trail.size)
                        for (folder in item.trail) {
                            out.writeUTF(folder.id)
                            out.writeUTF(folder.name)
                        }
                    }
                }
            }
            require(Files.size(temp) <= 2_097_152)
            Files.move(temp, file, ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }
}
