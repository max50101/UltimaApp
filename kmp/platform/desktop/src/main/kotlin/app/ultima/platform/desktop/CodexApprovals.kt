package app.ultima.platform.desktop

import app.ultima.domain.SyncFailure
import java.util.UUID
import kotlinx.serialization.json.*

internal enum class CodexDecision { ONCE, TURN, SESSION, DECLINE }
internal enum class CodexApprovalKind { COMMAND, FILE_CHANGE, PERMISSIONS }

/** The token is local to this exact request. Never expose a reusable RPC id to the UI. */
internal data class CodexApproval(
    val token: String,
    val kind: CodexApprovalKind,
    val turnId: String,
    val itemId: String,
    val reason: String?,
    val details: String,
    val choices: Set<CodexDecision>,
)

/** Owned by one connection. A stale UI action cannot answer a reused request id. */
internal class CodexApprovals {
    private data class Pending(val prompt: CodexApproval, val rpcId: JsonPrimitive, val permissions: JsonObject?)
    private val pending = mutableMapOf<String, Pending>()
    private val changes = mutableMapOf<String, JsonArray>()
    val prompts get() = pending.values.map { it.prompt }

    fun fileChange(item: JsonObject) {
        val id = item.string("id") ?: return
        val files = item["changes"] as? JsonArray ?: return
        if (changes.size < 16 && files.toString().length <= 128 * 1024) changes[id] = files
    }

    fun resolved(id: JsonElement?) {
        pending.entries.removeIf { it.value.rpcId == id }
    }

    fun clear() {
        pending.clear()
        changes.clear()
    }

    fun receive(server: CodexAppServer, request: JsonObject, thread: String, turn: String?) {
        val id = request["id"] as? JsonPrimitive ?: CodexAppServer.invalidReply()
        if (!id.isString && id.longOrNull == null) CodexAppServer.invalidReply()
        val params = request["params"] as? JsonObject ?: return server.answer(id, null)
        val item = params.string("itemId") ?: return server.answer(id, null)
        if (params.string("threadId") != thread || turn == null || params.string("turnId") != turn ||
            pending.size >= 16 || pending.values.any { it.rpcId == id }) {
            resolved(id)
            return server.answer(id, null)
        }
        val choices = mutableSetOf(CodexDecision.DECLINE, CodexDecision.SESSION)
        val kind: CodexApprovalKind
        var permissions: JsonObject? = null
        val details = when (request.string("method")) {
            "item/commandExecution/requestApproval" -> {
                kind = CodexApprovalKind.COMMAND
                choices += CodexDecision.ONCE
                when (params.string("kind")) {
                    "humanCommand" -> choices -= CodexDecision.SESSION
                    "command", "writeStdin", null -> Unit
                    else -> return server.answer(id, null)
                }
                if (params.string("command").isNullOrBlank() && params["networkApprovalContext"] !is JsonObject)
                    return server.answer(id, null)
                params
            }
            "item/fileChange/requestApproval" -> {
                kind = CodexApprovalKind.FILE_CHANGE
                val files = changes[item]
                if (params.string("grantRoot") == null) {
                    if (files.isNullOrEmpty()) return server.answer(id, null)
                    choices += CodexDecision.ONCE
                }
                buildJsonObject {
                    params.string("grantRoot")?.let { put("grantRoot", it) }
                    files?.let { put("changes", it) }
                }
            }
            "item/permissions/requestApproval" -> {
                kind = CodexApprovalKind.PERMISSIONS
                permissions = params["permissions"] as? JsonObject ?: return server.answer(id, null)
                if (permissions.keys.any { it != "network" && it != "fileSystem" }) return server.answer(id, null)
                choices += CodexDecision.TURN
                params
            }
            else -> return server.answer(id, null)
        }
        val text = details.toString()
        if (text.length > 160 * 1024) return server.answer(id, null)
        val token = UUID.randomUUID().toString()
        val prompt = CodexApproval(token, kind, turn, item, params.string("reason"), text, choices.toSet())
        pending[token] = Pending(prompt, id, permissions)
    }

    fun decide(server: CodexAppServer, token: String, decision: CodexDecision, turn: String?) {
        val entry = pending[token] ?: throw SyncFailure("This request is no longer active.")
        if (entry.prompt.turnId != turn || decision !in entry.prompt.choices)
            throw SyncFailure("Decision unavailable for this request.")
        val result = buildJsonObject {
            if (entry.permissions != null) {
                put("permissions", if (decision == CodexDecision.DECLINE) buildJsonObject {} else entry.permissions)
                put("scope", if (decision == CodexDecision.SESSION) "session" else "turn")
            } else {
                put("decision", when (decision) {
                    CodexDecision.ONCE -> "accept"
                    CodexDecision.SESSION -> "acceptForSession"
                    CodexDecision.DECLINE -> "decline"
                    CodexDecision.TURN -> error("Invalid permission scope")
                })
            }
        }
        pending.remove(token)
        server.answer(entry.rpcId, result)
    }
}
