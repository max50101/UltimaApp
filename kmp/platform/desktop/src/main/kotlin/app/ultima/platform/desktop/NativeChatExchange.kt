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
    private val pretty = Json { prettyPrint = true }
    private var snapshot: CodexConversationState? = null
    private var revision = ""
    private var models: List<CodexModel>? = null
    private data class Upload(val id: String, val buffer: StringBuilder = StringBuilder())
    private val uploads = linkedMapOf<String, Upload>()

    suspend fun request(projects: DesktopProjects, grant: String, query: String, allowed: suspend () -> Boolean): String {
        if (!allowed()) throw SyncFailure("Access changed.")
        if (query.startsWith("image-")) return projects.results.readChatImage(chat.key, query.split(' '))
        if (isGalleryQuery(query)) {
            val folder = checkNotNull(chat.output)
            return projects.results.read(chat.projectId, folder.fileName.toString(), query)
        }
        return gate.withLock {
            if (!allowed()) throw SyncFailure("Access changed.")
            when (query.substringBefore(' ')) {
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
                    when (field("op")) {
                        "send" -> {
                            val model = action["model"]?.let { id ->
                                checkNotNull(models).single { it.id == id.jsonPrimitive.content }
                            }
                            chat.send(field("text"), model, action["effort"]?.jsonPrimitive?.content)
                        }
                        "steer" -> chat.steer(field("turn"), field("text"))
                        "interrupt" -> chat.interrupt(field("turn"))
                        "decide" -> chat.decide(field("token"), CodexDecision.valueOf(field("decision")))
                        "close" -> chat.close()
                        else -> throw SyncFailure("Unknown chat action.")
                    }
                    "ok"
                }
            }
        }
    }

    // Only the final fragment can execute an action. Discard its buffer before calling Codex.
    private fun assemble(grant: String, query: String): String? {
        val (kind, id, offset, part) = query.split(' ', limit = 4)
        require(ProjectRequest.uuid.matches(id) && part.length in 1..880)
        if (offset == "0") {
            if (uploads.size >= 8) uploads.remove(uploads.keys.first())
            uploads[grant] = Upload(id)
        }
        val upload = checkNotNull(uploads[grant])
        require(upload.id == id && upload.buffer.length == offset.toInt() && upload.buffer.length + part.length <= 384 * 1024)
        upload.buffer.append(part)
        if (kind == "part") return null
        uploads.remove(grant)
        return Base64.getDecoder().decode(upload.buffer.toString()).decodeToString(throwOnInvalidSequence = true)
    }

    private val imageLink = Regex("""!\[[^\]\n]{0,256}]\((sandbox:/[^()\p{Cntrl}]{1,1024})\)""")

    private fun render(view: CodexConversationState, results: DesktopResults): String {
        val header = buildJsonObject {
            put("revision", revision)
            put("connected", view.connected)
            put("status", view.status.name)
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
        var earlier = view.olderCursor != null
        var remaining = 20
        loop@ for (turn in view.turns.asReversed()) {
            for (message in turn.messages.asReversed()) {
                val row = buildJsonObject {
                    put("role", message.role.name)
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
                    earlier = true
                    break@loop
                }
                messages.add(row)
            }
        }
        return buildJsonObject {
            header.forEach { (key, value) -> put(key, value) }
            put("earlier", earlier)
            put("messages", JsonArray(messages.asReversed()))
        }.toString()
    }
}
