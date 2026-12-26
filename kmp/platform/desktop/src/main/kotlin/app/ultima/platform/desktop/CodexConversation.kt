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
internal data class CodexConversationState(
    val threadId: String? = null,
    val connected: Boolean = false,
    val status: CodexChatState = CodexChatState.UNKNOWN,
    val turns: List<CodexTurn> = emptyList(),
    val olderCursor: String? = null,
    val activeTurn: String? = null,
    val outcome: String? = null,
    val approvals: List<CodexApproval> = emptyList(),
    val error: String? = null,
    val activity: String? = null,
    val approvalPolicy: String? = null,
    val sandbox: String? = null,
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

    suspend fun send(text: String, model: CodexModel? = null, effort: String? = null) {
        require(effort == null || model != null && effort in model.efforts)
        input(text, null, model?.id, effort)
    }

    suspend fun steer(turnId: String, text: String) = input(text, turnId, null, null)

    private suspend fun input(text: String, expected: String?, model: String?, effort: String?) {
        require(text.isNotBlank() && text.length <= 64 * 1024)
        act {
            val view = current.value
            if (view.activeTurn != expected || (expected == null && view.status != CodexChatState.IDLE))
                throw SyncFailure("The active turn changed.")
            val method = if (expected == null) "turn/start" else "turn/steer"
            val result = call(method, buildJsonObject {
                put("threadId", view.threadId)
                expected?.let { put("expectedTurnId", it) }
                model?.let { put("model", it) }
                effort?.let { put("effort", it) }
                putJsonArray("input") { addJsonObject { put("type", "text"); put("text", text) } }
            })
            if (expected == null) {
                val turn = result["turn"] as? JsonObject ?: invalidReply()
                start(turn.string("id") ?: invalidReply())
            } else if (result.string("turnId") != expected) invalidReply()
            inputs = inputs + CodexMessage(CodexRole.USER, text, 0)
            render()
        }
    }

    suspend fun interrupt(turnId: String) = act {
        val view = current.value
        if (view.activeTurn != turnId) throw SyncFailure("The active turn changed.")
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

    private fun start(id: String) {
        if (current.value.activeTurn == id) return
        inputs = emptyList()
        responses.clear()
        approvals.clear()
        current.value = current.value.copy(
            activity = null, activeTurn = id, status = CodexChatState.RUNNING, outcome = null, approvals = emptyList(), error = null,
        )
    }

    private fun render() {
        val view = current.value
        val id = view.activeTurn ?: return
        val messages = inputs + responses.values.map { CodexMessage(CodexRole.ASSISTANT, it, 0) }
        val previous = view.turns.dropLastWhile { it.id == id }
        current.value = view.copy(turns = previous + CodexTurn(id, messages))
    }

    private fun disconnected() {
        // A graceful close leaves rendezvous senders suspended. Never replay them on reconnect.
        actions?.cancel()
        actions = null
        approvals.clear()
        responses.clear()
        inputs = emptyList()
        current.value = current.value.copy(
            connected = false, activeTurn = null, approvals = emptyList(), status = CodexChatState.UNKNOWN,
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
        approvalPolicy: String? = null, sandbox: String? = null, emit: suspend (CodexChatEvent) -> Unit,
    ) {
        val queue = Channel<Action>()
        actions = queue
        current.value = CodexConversationState(id, true, snapshot.state, snapshot.turns, snapshot.olderCursor,
            approvalPolicy = approvalPolicy, sandbox = sandbox)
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
                    "thread/closed" -> return
                    "thread/status/changed" -> {
                        val value = status(params["status"] as? JsonObject)
                        current.value = current.value.copy(status = value)
                        emit(CodexChatEvent.Status(value))
                    }
                    "turn/started" -> start(turn?.string("id") ?: invalidReply())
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
                            "fileChange" -> approvals.fileChange(item)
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
                        current.value = current.value.copy(activeTurn = null, activity = null, status = CodexChatState.IDLE,
                            outcome = turn?.string("status"), approvals = emptyList(),
                            error = if (turn?.string("status") == "failed") "Codex could not complete this turn." else null)
                        emit(CodexChatEvent.TurnEnded)
                    }
                }
            }
        } finally {
            disconnected()
        }
    }
}
