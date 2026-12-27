package app.ultima.platform.desktop

import app.ultima.domain.ProjectRequest
import app.ultima.domain.SyncFailure
import app.ultima.domain.isGalleryQuery
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** One live conversation. The caller authenticates the viewer and resolves its grant to this instance. */
internal class NativeChatExchange(private val chat: CodexConversation) {
    private val gate = Mutex()
    @Volatile var lastUse = System.nanoTime()
        private set
    @Volatile private var lastPoll: Long? = null

    fun viewed() {
        lastUse = System.nanoTime()
        lastPoll = lastUse
    }

    // An open viewer polls at least every 2.5 seconds, even between turns. Keep a grace
    // period for network latency. Never wait behind a send, decision or file transfer.
    suspend fun releaseIfIdle(allowed: suspend () -> Boolean): Boolean {
        if (!gate.tryLock()) return false
        try {
            val view = chat.state.value
            if (!view.connected || view.status != CodexChatState.IDLE || view.activeTurn != null ||
                view.approvals.isNotEmpty() || view.queued.isNotEmpty() || chat.output == null ||
                lastPoll?.let { System.nanoTime() - it < 10_000_000_000L } == true) return false
            if (!allowed() || chat.state.value !== view) return false
            chat.close()
            return true
        } finally {
            gate.unlock()
        }
    }

    private val pretty = Json { prettyPrint = true }
    private var snapshot: CodexConversationState? = null
    private var revision = ""
    private var models: List<CodexModel>? = null
    private class Upload(val id: String, val buffer: StringBuilder = StringBuilder()) {
        var touched = System.nanoTime()
        var lastOffset = -1
    }
    private val uploads = linkedMapOf<String, Upload>()
    // Recent accepted IDs for this live chat only. A new grant for the same verified
    // viewer can check delivery, but cannot continue an upload from the old grant.
    private val receipts = linkedMapOf<String, String>()
    // Opaque cursors are local to this conversation. The viewer never supplies a Codex cursor.
    private data class History(val cursor: String?, val before: String?)
    private val pages = linkedMapOf<String, History>()
    private val sent = LinkedHashMap<String, String>(16, .75f, true)
    private var sentBytes = 0

    private fun photoRow(photo: String, key: String): String? {
        val token = UUID.nameUUIDFromBytes((chat.key + key).encodeToByteArray()).toString()
        val content = photo.substringAfter(',')
        if (content.isEmpty() || content.length % 4 != 0) return null
        val size = content.length / 4 * 3 - content.takeLast(2).count { it == '=' }
        val ext = if (photo.startsWith("data:image/png;")) "png" else "jpg"
        sentBytes += content.length - (sent.put(token, content)?.length ?: 0)
        while (sentBytes > 12 * 1024 * 1024 || sent.size > 128) sentBytes -= sent.remove(sent.keys.first())!!.length
        return "$token\t$size\t0\t" + chat.key + "\tImage.$ext"
    }

    suspend fun request(projects: DesktopProjects, grant: String, query: String, viewer: String,
        queuedAllowed: (suspend () -> Boolean)? = null, allowed: suspend () -> Boolean): String {
        if (!allowed()) throw SyncFailure("Access changed.")
        return gate.withLock {
            if (!allowed()) throw SyncFailure("Access changed.")
            if (!chat.job.isActive) throw SyncFailure("Chat closed. Reopen it from Projects.")
            viewed()
            if (query.startsWith("image-")) return@withLock projects.results.readChatImage(chat.key, query.split(' '))
            if (isGalleryQuery(query)) {
                val folder = checkNotNull(chat.output)
                return@withLock projects.results.read(chat.projectId, folder.fileName.toString(), query)
            }
            when (query.substringBefore(' ')) {
                "receipt" -> if (receipts[query.substringAfter(' ')] == viewer) "ok" else "unknown"
                "local-link" -> {
                    require(grant == "C:" + chat.key)
                    val root = projects.resolve(chat.projectId)
                    val name = query.substringAfter(' ').removePrefix("sandbox:")
                    val file = root.resolve(name).normalize()
                    require(file.startsWith(root) && file.toRealPath() == file && java.nio.file.Files.isRegularFile(file))
                    file.toString()
                }
                "photo-read" -> {
                    val (_, token, rawOffset) = query.split(' ')
                    val offset = rawOffset.toInt()
                    require(offset in 0..2_800_000 && offset % 196608 == 0)
                    val photo = checkNotNull(sent[token])
                    val start = offset / 3 * 4
                    require(start < photo.length)
                    photo.substring(start, minOf(photo.length, start + 262144))
                }
                "limits" -> projects.codexLimits()
                "history" -> {
                    val page = checkNotNull(pages[query.substringAfter(' ')])
                    val current = chat.state.value
                    val older = page.cursor?.let { projects.chatHistory(chat.projectId, checkNotNull(current.threadId), it) }
                    if (!allowed()) throw SyncFailure("Access changed.")
                    val view = current.copy(turns = older?.turns ?: current.turns,
                        olderCursor = if (older == null) current.olderCursor else older.olderCursor, approvals = emptyList())
                    render(view, projects.results, page)
                }
                "state" -> {
                    val view = chat.state.value
                    if (snapshot !== view) {
                        revision = UUID.randomUUID().toString()
                        snapshot = view
                    }
                    if (query == "state $revision") "same" else render(view, projects.results)
                }
                "models" -> {
                    val catalog = models ?: projects.codexModels().also { models = it }
                    buildJsonArray {
                        catalog.forEach { model ->
                            addJsonObject {
                                put("id", model.id)
                                put("name", model.name)
                                put("defaultEffort", model.defaultEffort)
                                putJsonArray("efforts") { model.efforts.forEach { add(it) } }
                            }
                        }
                    }.toString()
                }
                else -> {
                    val payload = if (query.startsWith("part ") || query.startsWith("last ")) {
                        assemble(grant, query) ?: return@withLock "next"
                    } else query
                    val action = Json.parseToJsonElement(payload).jsonObject
                    fun field(key: String) = action.getValue(key).jsonPrimitive.content
                    if (!allowed()) throw SyncFailure("Access changed.")
                    fun images(): List<String> {
                        val input = action["images"]?.jsonArray ?: return emptyList()
                        require(input.size in 1..ChatImages.LIMIT)
                        return input.map { it.jsonPrimitive.content }
                    }
                    when (field("op")) {
                        "send" -> {
                            val model = action["model"]?.let { id ->
                                checkNotNull(models).single { it.id == id.jsonPrimitive.content }
                            }
                            val access = action.string("access")
                            // Only the local UI can opt into an unrestricted turn.
                            if (access == "dangerFullAccess") require(grant == "C:" + chat.key)
                            chat.send(field("text"), model, action["effort"]?.jsonPrimitive?.content, images(), access)
                        }
                        "steer" -> chat.steer(field("turn"), field("text"), images())
                        "queue" -> chat.enqueue(field("turn"), field("text"), images(), queuedAllowed, allowed)
                        "unqueue" -> chat.unqueue(field("id"))
                        "interrupt" -> chat.interrupt(field("turn"))
                        "decide" -> chat.decide(field("token"), CodexDecision.valueOf(field("decision")))
                        "close" -> chat.close()
                        else -> throw SyncFailure("Unknown chat action.")
                    }
                    if (query.startsWith("last ")) {
                        receipts[query.substringAfter(' ').substringBefore(' ')] = viewer
                        if (receipts.size > 16) receipts.remove(receipts.keys.first())
                    }
                    "ok"
                }
            }
        }
    }

    // Only the final fragment can execute an action. Discard its buffer before calling Codex.
    private fun assemble(grant: String, query: String): String? {
        val (kind, id, offset, part) = query.split(' ', limit = 4)
        require(ProjectRequest.uuid.matches(id) && part.length in 1..240_000)
        val now = System.nanoTime()
        uploads.values.removeAll { now - it.touched > 60_000_000_000L }
        val start = offset.toInt()
        require(start >= 0 && id !in receipts)
        val current = uploads[grant]
        if (kind == "part" && current?.id == id && current.lastOffset == start) {
            require(current.buffer.length - start == part.length && current.buffer.endsWith(part))
            current.touched = now
            return null
        }
        if (start == 0) {
            require(current?.id != id)
            if (current == null && uploads.size >= 8) uploads.remove(uploads.keys.first())
            uploads[grant] = Upload(id)
        }
        val upload = checkNotNull(uploads[grant])
        require(upload.id == id && upload.buffer.length == start)
        // One budget for all viewers, including abandoned transfers.
        require(uploads.values.sumOf { it.buffer.length } + part.length <= 4 * 1024 * 1024)
        upload.touched = now
        upload.lastOffset = start
        upload.buffer.append(part)
        if (kind == "part") return null
        uploads.remove(grant)
        return Base64.getDecoder().decode(upload.buffer.toString()).decodeToString(throwOnInvalidSequence = true)
    }

    private val imageLink = Regex("""!\[[^\]\n]{0,256}]\((sandbox:/[^()\p{Cntrl}]{1,1024})\)""")

    private fun render(view: CodexConversationState, results: DesktopResults, page: History? = null): String {
        val header = buildJsonObject {
            put("revision", revision)
            put("imageInput", true)
            put("accessPicker", true)
            put("queueLimit", QUEUE_LIMIT)
            putJsonArray("queued") {
                view.queued.forEach { row ->
                    addJsonObject {
                        put("id", row.id)
                        put("text", row.text)
                        put("images", row.images)
                    }
                }
            }
            put("tokens", view.tokens)
            put("contextWindow", view.contextWindow)
            if (view.activeTurn == null && view.reply != null) put("reply", view.reply)
            put("connected", view.connected)
            put("status", view.status.name)
            put("model", view.model)
            put("effort", view.effort)
            put("approvalPolicy", view.approvalPolicy)
            put("sandbox", view.sandbox)
            put("activity", view.activity)
            put("active", view.activeTurn)
            put("error", view.error)
            put("outcome", view.outcome)
            putJsonArray("approvals") {
                view.approvals.forEach { approval ->
                    addJsonObject {
                        put("token", approval.token)
                        put("kind", approval.kind.name)
                        put("reason", approval.reason)
                        val details = Json.parseToJsonElement(approval.details)
                        val command = (details as? JsonObject)?.get("command")?.jsonPrimitive?.contentOrNull
                        val full = pretty.encodeToString(JsonElement.serializer(), details)
                        put("details", if (command == null) full else "$command\n\n$full")
                        putJsonArray("choices") { approval.choices.forEach { add(it.name) } }
                    }
                }
            }
        }
        // Never shorten a permission request. Leave room for JSON framing and encryption.
        var budget = 260_000 - header.toString().encodeToByteArray().size
        if (budget < 0) throw SyncFailure("Permission details exceed the viewer limit.")
        val messages = mutableListOf<JsonObject>()
        var next = view.olderCursor?.let { History(it, null) }
        var skipping = page?.before != null
        // Local indices distinguish equally named files without disclosing their parent folders.
        val fileIds = mutableMapOf<String, Int>()
        var remaining = 20
        loop@ for (turn in view.turns.asReversed()) {
            val lastAssistant = turn.messages.indexOfLast { it.role == CodexRole.ASSISTANT }
            for (index in turn.messages.indices.reversed()) {
                val messageId = turn.id + ":" + index
                if (skipping) {
                    if (messageId == page?.before) skipping = false
                    continue
                }
                val message = turn.messages[index]
                val row = buildJsonObject {
                    put("id", messageId)
                    put("role", message.role.name)
                    if (message.photos.isNotEmpty()) putJsonArray("photos") {
                        message.photos.forEachIndexed { i, photo -> photoRow(photo, "$messageId:$i")?.let { add(it) } }
                    }
                    val at = if (index == lastAssistant) turn.completed ?: turn.started else turn.started
                    if (at != null) put("at", at)
                    if (index == lastAssistant && turn.edits.isNotEmpty()) putJsonArray("edits") {
                        for (edit in turn.edits.take(64)) addJsonObject {
                            put("fileId", fileIds.getOrPut(edit.path) { fileIds.size })
                            put("file", edit.path.substringAfterLast('/').substringAfterLast('\\').take(180))
                            put("added", edit.added)
                            put("removed", edit.removed)
                        }
                    }
                    put("text", message.text)
                    put("images", message.imageCount)
                    if (message.role == CodexRole.ASSISTANT && remaining > 0) putJsonArray("pictures") {
                        for (match in imageLink.findAll(message.text).take(remaining)) {
                            remaining--
                            results.chatImage(match.groupValues[1], chat.key, chat.output)?.let { add(it) }
                        }
                    }
                }
                budget -= row.toString().encodeToByteArray().size + 1
                if (budget < 0) {
                    if (messages.isEmpty()) {
                        // Do not trap a reader on a single oversized message.
                        messages.add(buildJsonObject {
                            put("id", messageId)
                            put("role", message.role.name)
                            put("images", 0)
                            put("text", "Message exceeds the chat display limit. Open it in Terminal.")
                        })
                    }
                    next = History(page?.cursor, messages.last().string("id"))
                    break@loop
                }
                messages.add(row)
            }
        }
        return buildJsonObject {
            header.forEach { (key, value) -> put(key, value) }
            put("earlier", next != null)
            next?.let { cursor ->
                val token = pages.entries.firstOrNull { it.value == cursor }?.key ?: UUID.randomUUID().toString()
                pages[token] = cursor
                if (pages.size > 128) pages.remove(pages.keys.first())
                put("history", token)
            }
            put("messages", JsonArray(messages.asReversed()))
        }.toString()
    }
}
