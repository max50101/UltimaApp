package app.ultima.platform.desktop

import app.ultima.domain.SyncFailure
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*

private class CodexDisconnected : IOException("Codex disconnected.")

/** Sequential stdio RPC. Only the owner of the connection may consume its frames. */
internal class CodexAppServer private constructor(private val process: Process) : AutoCloseable {
    private val input = process.inputStream.bufferedReader(Charsets.UTF_8)
    private val output = process.outputStream.bufferedWriter(Charsets.UTF_8)
    private var counter = 0

    // A summary may still contain inline image data. Bound each frame before parsing it.
    private val buffer = CharArray(8192)
    private var offset = 0
    private var end = 0

    // A single bounded queue preserves event order, including notifications after a reply.
    private val frames = Channel<JsonObject>(1)
    private val reader = CoroutineScope(Dispatchers.IO).launch {
        try {
            while (isActive) frames.send(readFrame())
        } catch (_: IOException) {
            frames.close(CodexDisconnected())
        } catch (error: Exception) {
            frames.close(error)
        } finally {
            frames.close()
        }
    }

    private fun readFrame(): JsonObject {
        val line = StringBuilder()
        while (true) {
            if (offset == end) {
                end = input.read(buffer)
                if (end < 0) throw CodexDisconnected()
                offset = 0
            }
            val start = offset
            while (offset < end && buffer[offset] != '\n') offset++
            if (line.length + offset - start > 8 * 1024 * 1024) throw SyncFailure("Codex response too large.")
            line.appendRange(buffer, start, offset)
            if (offset < end) {
                offset++
                return try {
                    Json.parseToJsonElement(line.toString()) as? JsonObject ?: invalidReply()
                } catch (_: SerializationException) {
                    invalidReply()
                }
            }
        }
    }

    private fun send(method: String, params: JsonObject, id: Int? = null) {
        val request = buildJsonObject {
            if (id != null) put("id", id)
            put("method", method)
            put("params", params)
        }
        write(request)
    }

    private fun write(request: JsonObject) {
        output.write("$request\n")
        output.flush()
    }

    fun answer(id: JsonPrimitive, result: JsonObject?) = write(buildJsonObject {
        put("id", id)
        if (result != null) put("result", result)
        else putJsonObject("error") {
            put("code", -32601)
            put("message", "Request unavailable in this session.")
        }
    })

    suspend fun call(method: String, params: JsonObject): JsonObject {
        if (method == "thread/resume" || method == "thread/start") subscribed = true
        val id = ++counter
        send(method, params, id)
        return withTimeoutOrNull(6000) { response(method, id) }
            ?: throw SyncFailure("Codex did not answer in time.")
    }

    // A server request can arrive before the reply to turn/start, even with the same id.
    // Only the session loop drains these frames, in wire order, before accepting more input.
    private val pending = ArrayDeque<JsonObject>()
    private var subscribed = false
    private var pendingChars = 0

    private suspend fun response(method: String, id: Int): JsonObject {
        while (true) {
            val reply = frames.receive()
            if ("method" in reply) {
                if (subscribed && ("id" in reply || (reply["method"] as? JsonPrimitive)?.content in displayEvents)) {
                    // The conversation records its own input after acknowledgement. An
                    // echoed user item can include several full-size data URLs.
                    if ("id" !in reply && reply["method"]?.jsonPrimitive?.content in setOf("item/started", "item/completed")) {
                        val item = (reply["params"] as? JsonObject)?.get("item") as? JsonObject
                        if (item?.get("type")?.jsonPrimitive?.content == "userMessage") continue
                    }
                    pendingChars += reply.toString().length
                    if (pending.size >= 128 || pendingChars > 256 * 1024) invalidReply()
                    pending.addLast(reply)
                }
                continue
            }
            if ((reply["id"] as? JsonPrimitive)?.intOrNull != id) continue
            if ("error" in reply) throw SyncFailure("Codex could not complete $method.")
            return reply["result"] as? JsonObject ?: invalidReply()
        }
    }

    val incoming: ReceiveChannel<JsonObject> get() = frames

    fun queued(): JsonObject? {
        val next = pending.removeFirstOrNull()
        if (pending.isEmpty()) pendingChars = 0
        return next
    }

    override fun close() {
        reader.cancel()
        process.descendants().use { children -> children.forEach { it.destroy() } }
        process.destroy()
        if (!process.waitFor(250, TimeUnit.MILLISECONDS)) process.destroyForcibly()
        process.inputStream.close()
        process.outputStream.close()
    }

    companion object {
        private val displayEvents = setOf(
            "thread/status/changed", "thread/tokenUsage/updated", "item/agentMessage/delta", "turn/started", "turn/completed",
            "thread/closed", "serverRequest/resolved", "item/started", "item/completed",
        )

        fun invalidReply(): Nothing = throw SyncFailure("Unexpected Codex response. Check the CLI version.")

        suspend fun open(builder: ProcessBuilder): CodexAppServer {
            val server = CodexAppServer(builder.redirectError(ProcessBuilder.Redirect.DISCARD).start())
            try {
                server.call("initialize", buildJsonObject {
                    putJsonObject("clientInfo") { put("name", "ultima"); put("version", "1.0") }
                })
                server.send("initialized", buildJsonObject {})
                return server
            } catch (error: Exception) {
                server.close()
                throw error
            }
        }

        suspend fun <T> connect(builder: ProcessBuilder, block: suspend CodexAppServer.() -> T): T =
            withContext(Dispatchers.IO) { open(builder).use { it.block() } }
    }
}

/** Workspace reader. Never retry a mutation here, including Resume or turn/start. */
internal class CodexReader(private val builder: () -> ProcessBuilder) {
    private val mutex = Mutex()
    private var server: CodexAppServer? = null
    private var idle: Job? = null
    private var closed = false

    suspend fun <T : Any> read(block: suspend CodexAppServer.() -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (closed) throw SyncFailure("Workspace closed.")
            idle?.cancel()
            withTimeoutOrNull(6000) {
                for (attempt in 0..1) {
                    try {
                        val client = server ?: CodexAppServer.open(builder()).also { server = it }
                        val result = client.block()
                        idle = CoroutineScope(Dispatchers.IO).launch {
                            delay(60_000)
                            mutex.withLock {
                                ensureActive()
                                disconnect()
                            }
                        }
                        return@withTimeoutOrNull result
                    } catch (error: Exception) {
                        disconnect()
                        ensureActive()
                        if (error !is IOException) throw error
                        if (attempt == 1) throw SyncFailure("Codex disconnected. Check the CLI version.")
                    }
                }
                null
            } ?: throw SyncFailure("Codex did not answer in time.")
        }
    }

    private fun disconnect() {
        val previous = server
        server = null
        previous?.close()
    }

    suspend fun close() = withContext(Dispatchers.IO + NonCancellable) {
        mutex.withLock {
            closed = true
            idle?.cancel()
            disconnect()
        }
    }
}
