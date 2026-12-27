package app.ultima.platform.desktop

import app.ultima.domain.SyncFailure
import app.ultima.platform.desktop.CodexAppServer.Companion.invalidReply
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.*

internal data class CodexModel(val id: String, val name: String, val efforts: List<String>, val defaultEffort: String?)
internal const val QUEUE_LIMIT = 5
internal data class QueuedMessage(val id: String, val text: String, val images: Int)
internal data class CodexConversationState(
    val threadId: String? = null,
    val connected: Boolean = false,
    val status: CodexChatState = CodexChatState.UNKNOWN,
    val turns: List<CodexTurn> = emptyList(),
    val olderCursor: String? = null,
    val activeTurn: String? = null,
    val outcome: String? = null,
    val reply: String? = null,
    val approvals: List<CodexApproval> = emptyList(),
    val error: String? = null,
    val activity: String? = null,
    val approvalPolicy: String? = null,
    val sandbox: String? = null,
    val tokens: Long? = null,
    val contextWindow: Long? = null,
    val model: String? = null,
    val effort: String? = null,
    val queued: List<QueuedMessage> = emptyList(),
)

/** A workspace owns the job. Collecting or dropping the view has no effect on a running turn. */
internal class CodexConversation(val projectId: String, thread: String?, val output: java.nio.file.Path? = null) {
    val key = java.util.UUID.randomUUID().toString()
    val exchange = NativeChatExchange(this)
    private val current = MutableStateFlow(CodexConversationState(threadId = thread))
    val state = current.asStateFlow()
    internal val ready = CompletableDeferred<Unit>()
    internal lateinit var job: Job
    private val approvals = CodexApprovals()
    private val responses = linkedMapOf<String, String>()
    private var inputs = emptyList<CodexMessage>()
    private var started: Long? = null
    private val edits = mutableMapOf<String, List<CodexEdit>>()

    private class Action(val apply: suspend CodexAppServer.() -> Unit) {
        val done = CompletableDeferred<Unit>()
    }

    @Volatile private var actions: Channel<Action>? = null

    suspend fun close() = job.cancelAndJoin()

    private suspend fun act(block: suspend CodexAppServer.() -> Unit) {
        val queue = actions ?: throw SyncFailure("Codex is not connected.")
        val action = Action(block)
        try {
            queue.send(action)
            action.done.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw SyncFailure("Codex disconnected. Check the conversation before retrying.")
        } finally {
            action.done.cancel()
        }
    }

    suspend fun send(text: String, model: CodexModel? = null, effort: String? = null,
                     images: List<String> = emptyList(), access: String? = null) {
        require(effort == null || model != null && effort in model.efforts)
        input(text, null, model?.id, effort, images, access)
    }

    suspend fun steer(turnId: String, text: String, images: List<String> = emptyList()) =
        input(text, turnId, null, null, images)

    private suspend fun input(text: String, expected: String?, model: String?, effort: String?, images: List<String>,
                              access: String? = null) {
        require(access == null || access in setOf("readOnly", "workspaceWrite", "dangerFullAccess"))
        val urls = validateInput(text, images)
        act { submit(text, urls, expected, model, effort, access) }
    }

    private fun validateInput(text: String, images: List<String>): List<String> {
        require((text.isNotBlank() || images.isNotEmpty()) && text.length <= 64 * 1024)
        require(images.size <= ChatImages.LIMIT)
        return images.map(ChatImages::dataUrl)
    }

    // Only the conversation actor touches waiting. Keep attachments and the grant out of snapshots.
    private class Pending(val row: QueuedMessage, val text: String, val urls: List<String>, val allowed: suspend () -> Boolean)
    private val waiting = ArrayDeque<Pending>()

    private fun refreshQueue() {
        current.value = current.value.copy(queued = waiting.map { it.row })
    }

    suspend fun enqueue(turnId: String, text: String, images: List<String>,
        queuedAllowed: (suspend () -> Boolean)? = null, allowed: suspend () -> Boolean) {
        val urls = validateInput(text, images)
        act {
            if (current.value.activeTurn != turnId) throw SyncFailure("The active turn changed.")
            if (waiting.size >= QUEUE_LIMIT) throw SyncFailure("The queue is full.")
            if (!allowed()) throw SyncFailure("Access changed.")
            val preview = text.trim().lineSequence().first().take(100).dropLastWhile { it.isHighSurrogate() }
            val row = QueuedMessage(java.util.UUID.randomUUID().toString(), preview, urls.size)
            waiting.addLast(Pending(row, text, urls, queuedAllowed ?: allowed))
            refreshQueue()
        }
    }

    suspend fun unqueue(id: String) = act {
        if (!waiting.removeAll { it.row.id == id }) throw SyncFailure("This message is no longer queued.")
        refreshQueue()
    }

    private suspend fun CodexAppServer.advanceQueue(validate: () -> Unit) {
        val next = waiting.firstOrNull() ?: return
        try {
            validate()
            if (!next.allowed()) throw SyncFailure("Access changed.")
            submit(next.text, next.urls)
            waiting.removeFirst()
            refreshQueue()
        } catch (_: SyncFailure) {
            // A missing acknowledgement must never cause an automatic retry.
            waiting.clear()
            current.value = current.value.copy(queued = emptyList(),
                error = "Queue stopped. Check the conversation before sending again.")
        }
    }

    private suspend fun CodexAppServer.submit(
        text: String, urls: List<String>, expected: String? = null, model: String? = null,
        effort: String? = null, access: String? = null,
    ) {
        val policy = if (access == "dangerFullAccess") "never" else "on-request"
        val view = current.value
        if (view.activeTurn != expected || (expected == null && view.status != CodexChatState.IDLE))
            throw SyncFailure("The active turn changed.")
        val method = if (expected == null) "turn/start" else "turn/steer"
        val result = call(method, buildJsonObject {
            put("threadId", view.threadId)
            expected?.let { put("expectedTurnId", it) }
            model?.let { put("model", it) }
            effort?.let { put("effort", it) }
            if (access != null) {
                put("approvalPolicy", policy)
                putJsonObject("sandboxPolicy") {
                    put("type", access)
                    if (access != "dangerFullAccess") put("networkAccess", false)
                    if (access == "workspaceWrite") {
                        putJsonArray("writableRoots") { output?.let { add(it.toString()) } }
                        put("excludeTmpdirEnvVar", false)
                        put("excludeSlashTmp", false)
                    }
                }
            }
            putJsonArray("input") {
                for (url in urls) addJsonObject { put("type", "image"); put("url", url) }
                if (text.isNotBlank()) addJsonObject { put("type", "text"); put("text", text) }
            }
        })
        if (expected == null) {
            val turn = result["turn"] as? JsonObject ?: invalidReply()
            start(turn.string("id") ?: invalidReply(), turn.string("startedAt")?.toLongOrNull())
            if (access != null) current.value = current.value.copy(sandbox = access, approvalPolicy = policy)
            if (model != null) current.value = current.value.copy(model = model, effort = effort)
        } else if (result.string("turnId") != expected) invalidReply()
        inputs = inputs + CodexMessage(CodexRole.USER, text, urls.size, urls)
        if (urls.isNotEmpty()) trimPhotos()
        render()
    }

    suspend fun interrupt(turnId: String) = act {
        val view = current.value
        if (view.activeTurn != turnId) throw SyncFailure("The active turn changed.")
        waiting.clear()
        refreshQueue()
        call("turn/interrupt", buildJsonObject {
            put("threadId", view.threadId)
            put("turnId", turnId)
        })
    }

    suspend fun decide(token: String, decision: CodexDecision) = act {
        approvals.decide(this, token, decision, current.value.activeTurn)
        refreshApprovals()
    }

    private fun refreshApprovals() {
        current.value = current.value.copy(approvals = approvals.prompts)
    }

    private fun start(id: String, time: Long?) {
        if (current.value.activeTurn == id) return
        started = time ?: System.currentTimeMillis() / 1000
        edits.clear()
        inputs = emptyList()
        responses.clear()
        approvals.clear()
        current.value = current.value.copy(
            activity = null, activeTurn = id, status = CodexChatState.RUNNING, outcome = null, approvals = emptyList(), error = null,
        )
    }

    // Bound data URLs independently of the viewer cache. Keep the text and the
    // attachment count even after the preview has aged out of a long-running chat.
    private fun trimPhotos() {
        var budget = 8 * 1024 * 1024
        fun trim(messages: List<CodexMessage>) = messages.asReversed().map { message ->
            budget -= message.photos.sumOf { it.length }
            if (budget < 0 && message.photos.isNotEmpty()) message.copy(photos = emptyList()) else message
        }.asReversed()
        inputs = trim(inputs)
        val view = current.value
        current.value = view.copy(turns = view.turns.asReversed().map { turn ->
            if (turn.id == view.activeTurn || turn.messages.none { it.photos.isNotEmpty() }) turn
            else turn.copy(messages = trim(turn.messages))
        }.asReversed())
    }

    private fun render() {
        val view = current.value
        val id = view.activeTurn ?: return
        val messages = inputs + responses.values.map { CodexMessage(CodexRole.ASSISTANT, it, 0) }
        val previous = view.turns.dropLastWhile { it.id == id }
        current.value = view.copy(turns = previous + CodexTurn(id, messages, started, edits = edits.values.flatten()))
    }

    private fun disconnected() {
        // A graceful close leaves rendezvous senders suspended. Never replay them on reconnect.
        actions?.cancel()
        actions = null
        approvals.clear()
        responses.clear()
        inputs = emptyList()
        waiting.clear()
        current.value = current.value.copy(
            queued = emptyList(), connected = false, activeTurn = null, approvals = emptyList(), status = CodexChatState.UNKNOWN,
        )
    }

    internal fun ended(error: String?) {
        disconnected()
        current.value = current.value.copy(error = error)
        ready.completeExceptionally(SyncFailure(error ?: "Chat closed."))
    }

    internal suspend fun serve(
        server: CodexAppServer, id: String, snapshot: CodexHistoryPage,
        validate: () -> Unit, status: (JsonObject?) -> CodexChatState,
        model: String? = null, effort: String? = null,
        approvalPolicy: String? = null, sandbox: String? = null, emit: suspend (CodexChatEvent) -> Unit,
    ) {
        val queue = Channel<Action>()
        actions = queue
        current.value = CodexConversationState(id, true, snapshot.state, snapshot.turns, snapshot.olderCursor,
            approvalPolicy = approvalPolicy, sandbox = sandbox, model = model, effort = effort)
        ready.complete(Unit)
        try {
            emit(CodexChatEvent.Snapshot(snapshot))
            while (currentCoroutineContext().isActive) {
                val event = server.queued() ?: select<JsonObject?> {
                    server.incoming.onReceive { it }
                    queue.onReceive { action ->
                        if (action.done.isActive) {
                            try {
                                validate()
                                action.apply(server)
                                action.done.complete(Unit)
                            } catch (error: Exception) {
                                action.done.completeExceptionally(error)
                                if (error !is SyncFailure) throw error
                            }
                        }
                        null
                    }
                } ?: continue
                if ("id" in event && "method" in event) {
                    approvals.receive(server, event, id, current.value.activeTurn)
                    refreshApprovals()
                    continue
                }
                val params = event["params"] as? JsonObject ?: continue
                if (params.string("threadId") != id) continue
                val turn = params["turn"] as? JsonObject
                when (event.string("method")) {
                    "thread/tokenUsage/updated" -> {
                        val usage = params["tokenUsage"] as? JsonObject ?: continue
                        val last = usage["last"] as? JsonObject ?: continue
                        val count = last.string("totalTokens")?.toLongOrNull()?.takeIf { it >= 0 } ?: continue
                        current.value = current.value.copy(tokens = count,
                            contextWindow = usage.string("modelContextWindow")?.toLongOrNull()?.takeIf { it > 0 })
                    }
                    "thread/closed" -> return
                    "thread/status/changed" -> {
                        val value = status(params["status"] as? JsonObject)
                        current.value = current.value.copy(status = value)
                        emit(CodexChatEvent.Status(value))
                    }
                    "turn/started" -> start(turn?.string("id") ?: invalidReply(), turn.string("startedAt")?.toLongOrNull())
                    "serverRequest/resolved" -> {
                        approvals.resolved(params["requestId"])
                        refreshApprovals()
                    }
                    "item/started", "item/completed" -> {
                        val item = params["item"] as? JsonObject ?: continue
                        if (current.value.activeTurn == null || params.string("turnId") != current.value.activeTurn) continue
                        val activity = if (event.string("method") == "item/started") when (item.string("type")) {
                            "commandExecution" -> "Running a command"
                            "fileChange" -> "Editing files"
                            "agentMessage" -> "Writing a response"
                            "reasoning" -> "Thinking"
                            "webSearch" -> "Searching the web"
                            "mcpToolCall", "dynamicToolCall" -> "Using a tool"
                            "imageGeneration" -> "Generating an image"
                            else -> null
                        } else null
                        current.value = current.value.copy(activity = activity)
                        when (item.string("type")) {
                            "fileChange" -> {
                                approvals.fileChange(item)
                                if (event.string("method") == "item/completed") {
                                    val changes = item.completedEdits()
                                    if (changes.isNotEmpty()) {
                                        edits[item.string("id") ?: continue] = changes
                                        render()
                                    }
                                }
                            }
                            "agentMessage" -> if (event.string("method") == "item/completed") {
                                responses[item.string("id") ?: invalidReply()] = item.string("text") ?: invalidReply()
                                render()
                            }
                        }
                    }
                    "item/agentMessage/delta" -> {
                        val text = CodexChatEvent.Text(params.string("turnId") ?: invalidReply(),
                            params.string("itemId") ?: invalidReply(), params.string("delta") ?: invalidReply())
                        if (text.turnId == current.value.activeTurn) {
                            current.value = current.value.copy(activity = "Writing a response")
                            responses[text.itemId] = responses[text.itemId].orEmpty() + text.delta
                            render()
                        }
                        emit(text)
                    }
                    "turn/completed" -> {
                        if (turn != null && turn.string("id") != current.value.activeTurn) continue
                        approvals.clear()
                        val view = current.value
                        val completed = turn?.string("completedAt")?.toLongOrNull() ?: System.currentTimeMillis() / 1000
                        val answered = turn?.string("status") == "completed" &&
                            view.turns.lastOrNull()?.let { last ->
                                last.id == view.activeTurn && last.messages.any { it.role == CodexRole.ASSISTANT && it.text.isNotBlank() }
                            } == true
                        val turns = view.turns.map { if (it.id == view.activeTurn) it.copy(completed = completed) else it }
                        current.value = view.copy(turns = turns, activeTurn = null, activity = null, status = CodexChatState.IDLE,
                            outcome = turn?.string("status"), approvals = emptyList(),
                            reply = if (answered) java.util.UUID.randomUUID().toString() else view.reply,
                            error = if (turn?.string("status") == "failed") "Codex could not complete this turn." else null)
                        emit(CodexChatEvent.TurnEnded)
                        if (waiting.isNotEmpty()) {
                            if (turn?.string("status") == "completed" && view.approvals.isEmpty()) {
                                server.advanceQueue(validate)
                            } else {
                                waiting.clear()
                                refreshQueue()
                            }
                        }
                    }
                }
            }
        } finally {
            disconnected()
        }
    }
}
