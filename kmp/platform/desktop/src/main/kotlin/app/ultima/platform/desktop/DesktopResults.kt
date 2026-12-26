package app.ultima.platform.desktop

import app.ultima.domain.ProjectRequest
import app.ultima.domain.SharedFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

private fun visibleName(name: String) = name.isNotBlank() && !name.startsWith('.') &&
    name.encodeToByteArray().size <= 200 &&
    name.none { it.isISOControl() || it.category == CharCategory.FORMAT || it in "\\:\u2028\u2029" }

/** Called only with a local directory picker result. Bind the grant to the selected directory. */
fun selectedFolder(path: Path, viewer: String = ""): SharedFolder {
    val root = path.toRealPath()
    require(root.parent != null && visibleName(root.fileName.toString()))
    val attr = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
    require(attr.isDirectory && attr.fileKey() != null)
    return SharedFolder(UUID.randomUUID().toString(), root.toString(), root.fileName.toString(), attr.fileKey().toString(), viewer)
}

/** Session directories are the publication boundary. No path is accepted from a viewer. */
internal class DesktopResults(private val workspace: Path) {
    private val privateDir = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    // Cache only host-discovered paths, never image bytes. Revalidate each entry before and
    // after reading so a transfer cannot silently switch to a replacement file.
    private val recent = LinkedHashMap<String, Item>()
    private val base get() = workspace.toRealPath().resolve("results")

    fun create(owner: String, session: String): Path {
        require(ProjectRequest.uuid.matches(owner) && ProjectRequest.uuid.matches(session))
        val root = base
        for (dir in listOf(root, root.resolve(owner))) {
            try { Files.createDirectory(dir, privateDir) } catch (_: FileAlreadyExistsException) { }
            require(Files.isDirectory(dir, NOFOLLOW_LINKS) && dir.toRealPath() == dir)
        }
        return Files.createDirectory(root.resolve(owner).resolve(session), privateDir)
    }

    fun savePreview(owner: String, session: String, token: String, png: ByteArray): String {
        require(listOf(owner, session, token).all { ProjectRequest.uuid.matches(it) })
        val folder = base.resolve(owner).resolve(session)
        require(folder.toRealPath() == folder)
        val name = "preview-$token.png"
        val file = folder.resolve(name)
        val temp = Files.createTempFile(folder, ".preview-", ".part")
        try {
            Files.write(temp, png)
            Files.createLink(file, temp)
        } catch (_: FileAlreadyExistsException) {
            require(item(file)?.bytes == png.size.toLong() && Files.mismatch(temp, file) == -1L)
        } finally { Files.deleteIfExists(temp) }
        return name
    }

    private class Item(val path: Path, val attributes: BasicFileAttributes, val grant: String? = null,
                       val session: String = path.parent.fileName.toString()) {
        @Volatile var checkedImage = false
        val name = path.fileName.toString()
        val time = attributes.lastModifiedTime().toMillis()
        val bytes = if (attributes.isDirectory) -1L else attributes.size()
        val id = UUID.nameUUIDFromBytes(
            (if (attributes.isDirectory) "$grant/$session/$name/${attributes.fileKey()}"
             else "$grant/$session/$name/$bytes/${attributes.lastModifiedTime()}/${attributes.fileKey()}").encodeToByteArray()
        ).toString()
        val row get() = "$id\t$bytes\t$time\t$session\t$name"
    }

    private fun item(path: Path, grant: String? = null, parent: String = path.parent.fileName.toString()): Item? {
        if (!visibleName(path.fileName.toString())) return null
        val attr = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        if (grant != null && attr.isDirectory) return Item(path, attr, grant, parent)
        if (!attr.isRegularFile || attr.size() !in 1..67108864L ||
            (Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS) as Number).toInt() != 1) return null
        return Item(path, attr, grant, parent)
    }

    private val browser = LinkedHashMap<String, Item>(256, 0.75f, true)

    fun browse(folder: SharedFolder, query: String): String {
        val root = Path.of(folder.path)
        fun checkRoot() {
            require(root.toRealPath() == root)
            val attr = Files.readAttributes(root, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require(attr.isDirectory && attr.fileKey()?.toString() == folder.key)
        }
        checkRoot()
        val parts = query.split(' ')
        require(parts.size == 3 && ProjectRequest.uuid.matches(parts[1]))
        val token = parts[1]
        val entry = if (token == folder.id) null else synchronized(browser) { browser[token] }
            ?.takeIf { it.grant == folder.id && it.path.startsWith(root) } ?: error("Refresh folder")
        val response = if (parts[0] == "list") {
            val dir = entry?.path ?: root
            require(dir.toRealPath() == dir && (entry == null ||
                entry.attributes.isDirectory && item(dir, folder.id, entry.session)?.id == token))
            val offset = parts[2].toInt()
            require(offset in 0..9800 && offset % 200 == 0)
            val entries = Files.newDirectoryStream(dir).use { paths ->
                paths.asSequence().take(10000).mapNotNull { child ->
                    try { item(child, folder.id, token) } catch (_: java.io.IOException) { null }
                }.sortedWith(compareBy<Item>({ !it.attributes.isDirectory }, { it.name.lowercase() }, { it.name }))
                    .drop(offset).take(201).toList()
            }
            require(dir.toRealPath() == dir)
            synchronized(browser) {
                for (child in entries) browser[child.id] = child
                while (browser.size > 4096) browser.remove(browser.keys.first())
            }
            entries.joinToString("\n") { it.row }
        } else {
            require(entry != null && entry.attributes.isRegularFile)
            content(entry, parts)
        }
        checkRoot()
        return response
    }

    private fun index(owner: String, session: String?): List<Item> {
        val root = base.resolve(owner)
        if (Files.notExists(root, NOFOLLOW_LINKS)) return emptyList()
        require(root.toRealPath() == root)
        val folders = if (session != null) listOf(root.resolve(session)) else Files.newDirectoryStream(root).use { dirs ->
            dirs.filter { ProjectRequest.uuid.matches(it.fileName.toString()) && Files.isDirectory(it, NOFOLLOW_LINKS) }
                .sortedByDescending { Files.getLastModifiedTime(it, NOFOLLOW_LINKS) }.take(100)
        }
        return folders.flatMap { dir ->
            require(dir.toRealPath() == dir)
            Files.newDirectoryStream(dir).use { children ->
                children.asSequence().take(1000).mapNotNull { runCatching { item(it) }.getOrNull() }
                    .sortedByDescending { it.time }.take(100).toList()
            }
        }.sortedWith(compareByDescending<Item> { it.time }.thenBy { it.name }).take(100)
    }

    fun screenshots(owner: String, session: String): Set<String> =
        index(owner, session).filter { it.name.substringAfterLast('.').lowercase() in setOf("png", "jpg", "jpeg") }
            .mapTo(mutableSetOf()) { it.id }

    fun read(owner: String, session: String?, query: String, shell: String? = null): String {
        require(ProjectRequest.uuid.matches(owner) && (session == null || ProjectRequest.uuid.matches(session)))
        require(shell == null || (session == null && owner != ProjectRequest.ROOT && ProjectRequest.uuid.matches(shell)))
        fun entries(): List<Item> {
            val files = index(owner, session)
            if (shell == null) return files
            return (files + index(ProjectRequest.ROOT, shell))
                .sortedWith(compareByDescending<Item> { it.time }.thenBy { it.name }).take(100)
        }
        if (query == "list") {
            val entries = entries()
            synchronized(recent) {
                for (entry in entries) {
                    recent.remove(entry.id)
                    recent[entry.id] = entry
                }
                while (recent.size > 512) recent.remove(recent.keys.first())
            }
            return entries.joinToString("\n") { it.row }
        }
        val parts = query.split(' ')
        require(parts.size == 3 && ProjectRequest.uuid.matches(parts[1]))
        val entry = synchronized(recent) { recent[parts[1]] }
            ?: entries().single { it.id == parts[1] }
        val path = entry.path
        val inScope = path.parent.parent == base.resolve(owner) && (session == null || session == entry.session)
        val inShell = shell != null && path.parent == base.resolve(ProjectRequest.ROOT).resolve(shell)
        require(entry.grant == null && (inScope || inShell))
        return content(entry, parts)
    }

    // Only the chat exchange calls this with a link parsed from an assistant message.
    // No directory traversal, nested folders, symlinks, hardlinks or another user's files.
    internal fun chatImage(link: String, session: String, output: Path? = null): String? {
        val path = Path.of(link.removePrefix("sandbox:"))
        val temporary = path.parent == Path.of("/tmp") && path.nameCount == 2
        if (!temporary && (output == null || path.parent != output)) return null
        if (path.fileName.toString().substringAfterLast('.').lowercase() !in setOf("png", "jpg", "jpeg")) return null
        return try {
            if (!temporary && path.parent.toRealPath() != output) return null
            val file = path.parent.toRealPath().resolve(path.fileName)
            val entry = item(file, session, session) ?: return null
            if (entry.attributes.isDirectory || entry.bytes > 16_777_216 ||
                Files.getOwner(file, NOFOLLOW_LINKS) != Files.getOwner(workspace)) return null
            synchronized(recent) {
                recent[entry.id] = entry
                while (recent.size > 512) recent.remove(recent.keys.first())
            }
            entry.row
        } catch (_: java.io.IOException) { null }
    }

    internal fun readChatImage(session: String, parts: List<String>): String {
        require(parts.size == 3 && parts.first() in setOf("image-thumb", "image-read"))
        val entry = synchronized(recent) { recent[parts[1]] } ?: error("Image expired")
        require(entry.grant == session && entry.session == session)
        if (parts.first() == "image-read" && !entry.checkedImage) {
            // Validate both the format and the pixel limit before exposing original bytes.
            content(entry, listOf("thumb", entry.id, "0"))
        }
        return content(entry, listOf(parts[0].removePrefix("image-"), entry.id, parts[2]))
    }

    private fun content(entry: Item, parts: List<String>): String {
        val path = entry.path
        require(path.toRealPath() == path && item(path, entry.grant, entry.session)?.id == entry.id)
        val offset = parts[2].toLong()
        val bytes = when (parts[0]) {
            "thumb" -> thumbnail(path)
            "read" -> {
                require(offset in 0 until entry.bytes)
                val buffer = ByteBuffer.allocate(minOf(entry.bytes - offset, 196608L).toInt())
                Files.newByteChannel(path, StandardOpenOption.READ, NOFOLLOW_LINKS).use { file ->
                    file.position(offset)
                    while (buffer.hasRemaining()) check(file.read(buffer) > 0)
                }
                buffer.array()
            }
            else -> error("Unknown operation")
        }
        require(path.toRealPath() == path && item(path, entry.grant, entry.session)?.id == entry.id)
        if (parts.first() == "thumb") entry.checkedImage = true
        return Base64.getEncoder().encodeToString(bytes)
    }

    private fun thumbnail(path: Path): ByteArray =
        Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
            MemoryCacheImageInputStream(input).use { stream ->
                val reader = ImageIO.getImageReaders(stream).next()
                try {
                    require(reader.formatName.lowercase() in listOf("png", "jpeg"))
                    reader.input = stream
                    val w = reader.getWidth(0)
                    val h = reader.getHeight(0)
                    require(w in 1..16384 && h in 1..16384 && w.toLong() * h <= 32000000)
                    val step = (maxOf(w, h) + 399) / 400
                    val image = reader.read(0, reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) })
                    val rgb = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
                    rgb.createGraphics().apply { try { drawImage(image, 0, 0, null) } finally { dispose() } }
                    val result = ByteArrayOutputStream()
                    MemoryCacheImageOutputStream(result).use { check(ImageIO.write(rgb, "jpeg", it)) }
                    result.toByteArray().also { require(it.size <= 196608) }
                } finally { reader.dispose() }
            }
        }
}
