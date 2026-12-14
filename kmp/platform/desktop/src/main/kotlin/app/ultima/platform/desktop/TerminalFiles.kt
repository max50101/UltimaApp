package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.*
import javax.imageio.ImageIO
import javax.imageio.stream.FileImageInputStream
import kotlinx.coroutines.CancellationException

/** Local terminal helper. Recheck the grant and the authenticated recipient on every action. */
class TerminalFiles(
    private val transfers: FileTransfers,
    private val recipient: suspend (String) -> String?,
) {
    private fun safe(s: String) = s.none { it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029' }

    private fun resolve(root: Path, raw: String, create: Boolean = false): Path {
        require(safe(raw))
        val path = root.resolve(raw).normalize()
        require(path.startsWith(root))
        var current = root
        for (part in root.relativize(path)) {
            require(!part.toString().startsWith("."))
            current = current.resolve(part)
            require(!Files.isSymbolicLink(current))
        }
        if (create) {
            require(path != root && path.parent.toRealPath() == path.parent && Files.notExists(path, LinkOption.NOFOLLOW_LINKS))
        } else {
            require(path.toRealPath() == path && (Files.isRegularFile(path) || Files.isDirectory(path)))
        }
        return path
    }

    internal suspend fun execute(folder: TerminalFolder, command: String): String {
        if (folder.path.isBlank()) return "Enable Terminal file access in the host terminal settings."
        try {
            val args = command.split('\t')
            val peer = recipient(args[1]) ?: return "Share with one trusted device and type from that device first."
            val root = Path.of(folder.path).normalize()
            require(root.isAbsolute && root.parent != null && safe(folder.path) && root.toRealPath() == root && Files.isDirectory(root))
            val path = resolve(root, args[3])
            val op = args[2]
            if (op == "list") {
                val rows = Files.newDirectoryStream(path).use { entries ->
                    entries.asSequence().filter {
                        safe(it.name()) && !it.name().startsWith(".") && !Files.isSymbolicLink(it) &&
                            (Files.isDirectory(it) || Files.isRegularFile(it))
                    }.take(1001).map {
                        if (Files.isDirectory(it)) "D\t-\t${it.name()}" else "F\t${Files.size(it)}\t${it.name()}"
                    }.sortedWith(compareBy({ it.first() }, { it.substringAfterLast('\t').lowercase() })).toList()
                }
                val mode = if (folder.writable) "write" else "read"
                return "OK\t$mode\t$root\t$path\n" + rows.joinToString("\n")
            }
            if (op == "preview") return "OK\n" + preview(path)
            if (op == "send") {
                require(Files.isRegularFile(path))
                transfers.queueUpload(peer, path.toString())
                return "Queued. Open Inbox on the viewing device and choose Save as."
            }
            if (!folder.writable) return "Enable file changes on the host first."
            when (op) {
                "mkdir" -> {
                    require(Files.isDirectory(path))
                    Files.createDirectory(resolve(root, path.resolve(args[4]).toString(), create = true))
                }
                "move" -> {
                    require(path != root && args[5] == "confirm")
                    Files.move(path, resolve(root, path.parent.resolve(args[4]).toString(), create = true))
                }
                "delete" -> {
                    require(path != root && args[4] == "confirm")
                    Files.delete(path) // Never recursively remove a directory.
                }
                "inbox", "receive" -> {
                    require(Files.isDirectory(path))
                    val incoming = transfers.status().items.filter {
                        it.sourceDeviceId == peer && it.direction == TransferDirection.INCOMING &&
                            it.phase == TransferPhase.AVAILABLE && safe(it.name)
                    }
                    if (op == "inbox") return "OK\n" + incoming.joinToString("\n") { "${it.id}\t${it.size}\t${it.name}" }
                    val item = incoming.single { it.id == args[4] }
                    require(item.name == Path.of(item.name).name())
                    transfers.save(item.id, resolve(root, path.resolve(item.name).toString(), create = true).toString())
                    return "Save queued. Refresh after the transfer completes."
                }
                else -> return "Unknown file action."
            }
            return "Done."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SyncFailure) {
            return "Transfer unavailable. Check Inbox and the 64 MiB limit."
        } catch (_: Exception) {
            return "Check the approved folder, file name and permissions. Links, hidden entries and overwrites are blocked."
        }
    }

    private fun Path.name() = fileName.toString()

    private fun preview(path: Path): String {
        require(Files.isRegularFile(path))
        val size = Files.size(path)
        if (path.name().substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg") && size <= 16777216) {
            FileImageInputStream(path.toFile()).use { stream ->
                val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull()
                if (reader != null) try {
                    reader.input = stream
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    require(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 32000000)
                    val step = maxOf((w + 71) / 72, (h + 39) / 40)
                    val image = reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) })
                    fun rgb(x: Int, y: Int): String {
                        val c = image.getRGB(x, y.coerceAtMost(image.height - 1))
                        return "${c shr 16 and 255};${c shr 8 and 255};${c and 255}"
                    }
                    return buildString {
                        appendLine("$w × $h · $size bytes")
                        for (y in 0 until image.height step 2) {
                            for (x in 0 until image.width) append("\u001b[38;2;${rgb(x,y)};48;2;${rgb(x,y+1)}m▀")
                            appendLine("\u001b[0m")
                        }
                    }
                } finally {
                    reader.dispose()
                }
            }
        }
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(8192) }
        val text = bytes.decodeToString()
        if ('\u0000' in text || '\ufffd' in text) return "$size bytes · Download for full preview."
        return text.filter { it in "\n\t" || (!it.isISOControl() && it.category != CharCategory.FORMAT) } +
            if (size > bytes.size) "\n… first 8 KiB" else ""
    }
}
