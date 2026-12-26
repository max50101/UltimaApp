package app.ultima.platform.desktop

import app.ultima.domain.*
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

class CodexChatsTest {
    private val id = UUID.randomUUID().toString()

    private fun fixture(block: suspend (Path, DesktopProjects, String) -> Unit) = runBlocking {
        val work = Files.createTempDirectory("ultima-codex-").toRealPath()
        val projects = DesktopProjects(work, work, CodexChats(work.toString(), work.resolve("profile")))
        try {
            val project = projects.page(ProjectRequest(ProjectOp.CREATE, argument = "App"), false).rows.single()
            block(work, projects, project.id)
        } finally {
            projects.close()
            work.toFile().deleteRecursively()
        }
    }

    private fun cli(work: Path, code: String): Path {
        val exe = Files.writeString(work.resolve("codex"), "#!/usr/bin/python3 -I\n" + code.trimIndent())
        check(exe.toFile().setExecutable(true))
        return exe
    }

    private fun mock(work: Path, mode: String = "valid") = cli(work, """
        import json, sys, pathlib, os
        root = pathlib.Path(__file__).parent
        with (root/'starts').open('a') as log: print(os.getpid(), file=log)
        run = len((root/'starts').read_text().splitlines())
        if '$mode' == 'broken': sys.exit(0)
        thread = dict(id='$id', cwd=str(root/'Projects/App'), status=dict(type='active', activeFlags=['waitingOnApproval']))
        if '$mode'.startswith('live'): thread['status'] = dict(type='notLoaded')
        def event(method, **params):
            print(json.dumps(dict(method=method, params=params)), flush=True)
        for line in sys.stdin:
            msg = json.loads(line)
            method, params = msg['method'], msg['params']
            if method == 'initialized': continue
            if method == 'initialize':
                result = {}
            elif method == 'thread/list':
                assert params['includedThreadIds'] == ['$id'] and not params['archived']
                assert params['cwd'] == thread['cwd']
                result = dict(data=[] if '$mode' == 'archived' else [thread])
            elif method == 'thread/read':
                assert params == dict(threadId='$id', includeTurns=False)
                if '$mode' == 'foreign' or ('$mode' == 'liveMoved' and run > 1): thread['cwd'] = '/other'
                if '$mode' == 'readDrop' and run == 1: sys.exit(0)
                if '$mode' == 'wrong': thread['id'] = 'another'
                result = dict(thread=thread)
            elif method == 'thread/resume':
                assert '$mode'.startswith('live') and params == dict(threadId='$id', excludeTurns=True,
                    approvalPolicy='on-request', approvalsReviewer='user')
                with (root/'resumes').open('a') as log: print(run, file=log)
                thread['status'] = dict(type='idle')
                result = dict(thread=thread)
            elif method == 'thread/turns/list':
                (root/'requested').touch()
                assert params['threadId'] == '$id' and params['limit'] == (10 if '$mode'.startswith('live') else 2)
                assert params['itemsView'] == 'summary' and params['sortDirection'] == 'desc'
                print(json.dumps(dict(id=msg['id'], method='notification')), flush=True)
                if '$mode' == 'malformed': print('{"private":', flush=True); break
                if '$mode' == 'large': print('x' * 8400000, flush=True); break
                if params.get('cursor') == 'older':
                    result = dict(data=[dict(id='first', items=[])], nextCursor=None)
                else:
                    user = dict(type='userMessage', content=[dict(type='text', text='Тест'),
                        dict(type='localImage', path='private'), dict(type='image', url='private')])
                    agent = dict(type='agentMessage', text='ok')
                    private = [dict(type=k, text='private') for k in ('reasoning','commandExecution','fileChange')]
                    result = dict(data=[dict(id='last', items=private+[agent]), dict(id='middle', items=[user])],
                                  nextCursor='older')
            else:
                raise AssertionError(method)
            live = '$mode'.startswith('live') and method == 'thread/turns/list'
            if live and run > 1:
                event('thread/status/changed', threadId='$id', status=dict(type='active', activeFlags=['waitingOnUserInput']))
            print(json.dumps(dict(id=msg['id'], result=result)), flush=True)
            if live:
                if run == 1 and '$mode' != 'liveIdle': sys.exit(0)
                event('item/agentMessage/delta', threadId='other', delta='private')
                event('item/agentMessage/delta', threadId='$id', turnId='t', itemId='i', delta='ответ')
                event('turn/completed', threadId='$id')
    """)

    @Test
    fun projectHistoryIsPagedChronologicalAndDisplayOnly() = fixture { work, projects, project ->
        mock(work)
        val page = projects.chatHistory(project, id, limit = 2)
        assertEquals(CodexChatState.WAITING_FOR_APPROVAL, page.state)
        assertEquals(listOf(
            CodexTurn("middle", listOf(CodexMessage(CodexRole.USER, "Тест", 2))),
            CodexTurn("last", listOf(CodexMessage(CodexRole.ASSISTANT, "ok", 0))),
        ), page.turns)
        assertEquals("older", page.olderCursor)
        val older = projects.chatHistory(project, id, page.olderCursor, 2)
        assertNull(older.olderCursor)
        assertEquals("first", older.turns.single().id)
    }

    @Test
    fun rejectsForeignOrUnlistedThreadsBeforeRequestingMessages() = fixture { work, projects, project ->
        for (mode in listOf("archived", "foreign", "wrong")) {
            mock(work, mode)
            assertFailsWith<SyncFailure> { projects.chatHistory(project, id) }
        }
        assertFailsWith<SyncFailure> { projects.chatHistory(id, id) }
        assertFailsWith<IllegalArgumentException> { projects.chatHistory(project, "../other") }
        assertFailsWith<IllegalArgumentException> { projects.chatHistory(project, id, limit = 21) }
        assertFalse(Files.exists(work.resolve("requested")))
    }

    @Test
    fun rejectsOversizeOrBrokenFramesWithoutExposingContent() = fixture { work, projects, project ->
        for (mode in listOf("malformed", "large")) {
            mock(work, mode)
            val error = assertFailsWith<SyncFailure> { projects.chatHistory(project, id, limit = 2) }
            assertFalse("private" in error.message.orEmpty())
        }
    }

    @Test
    fun cancellingHungServerReleasesReader() = fixture { work, projects, project ->
        cli(work, """
            import time, pathlib
            (pathlib.Path(__file__).parent/'started').touch()
            time.sleep(20)
        """)
        coroutineScope {
            val reader = launch { projects.chatHistory(project, id) }
            withTimeout(3000) {
                while (!Files.exists(work.resolve("started"))) delay(20)
                reader.cancelAndJoin()
            }
        }
    }

    @Test
    fun concurrentReadsReuseOneProcessAndHostShutdownReleasesIt() = fixture { work, projects, project ->
        mock(work)
        val pages = coroutineScope {
            List(6) { async { projects.chatHistory(project, id, limit = 2) } }.awaitAll()
        }
        assertEquals(1, pages.distinct().size)
        val pid = Files.readAllLines(work.resolve("starts")).single().toLong()
        val child = ProcessHandle.of(pid).orElseThrow()
        assertTrue(child.isAlive)
        PtyTerminalHost(projects = projects).closeAll()
        assertFalse(child.isAlive)
        assertFailsWith<SyncFailure> { projects.chatHistory(project, id) }
        assertFailsWith<SyncFailure> { projects.resumeNativeChat(project, id).first() }
    }

    @Test
    fun droppedReadReconnectsAndRevalidatesTheThread() = fixture { work, projects, project ->
        mock(work, "readDrop")
        val page = projects.chatHistory(project, id, limit = 2)
        assertEquals("older", page.olderCursor)
        assertEquals(2, Files.readAllLines(work.resolve("starts")).size)
        assertFalse(Files.exists(work.resolve("resumes")))
    }

    @Test
    fun nativeReconnectReplacesSnapshotAndResubscribesToOnlyThisChat() = fixture { work, projects, project ->
        mock(work, "live")
        val events = withTimeout(5000) { projects.resumeNativeChat(project, id).take(6).toList() }
        val snapshot = assertIs<CodexChatEvent.Snapshot>(events[0])
        assertEquals(CodexChatState.IDLE, snapshot.page.state)
        assertEquals(CodexChatEvent.Reconnecting, events[1])
        assertEquals(snapshot, events[2])
        assertEquals(CodexChatEvent.Status(CodexChatState.WAITING_FOR_INPUT), events[3])
        assertEquals(CodexChatEvent.Text("t", "i", "ответ"), events[4])
        assertEquals(CodexChatEvent.TurnEnded, events[5])
        assertEquals(listOf("1", "2"), Files.readAllLines(work.resolve("resumes")))
    }

    @Test
    fun changedProjectStopsReconnectBeforeResume() = fixture { work, projects, project ->
        mock(work, "liveMoved")
        withTimeout(5000) {
            assertFailsWith<SyncFailure> { projects.resumeNativeChat(project, id).collect() }
        }
        assertEquals(listOf("1"), Files.readAllLines(work.resolve("resumes")))
        assertEquals(2, Files.readAllLines(work.resolve("starts")).size)
    }

    @Test
    fun historyCursorIsIssuedByTheServerAndNeverAcceptsUserSuppliedCodexCursors() = fixture { work, projects, project ->
        mock(work, "liveIdle")
        val chat = projects.openNativeChat(project, id)
        suspend fun request(query: String) = projects.exchange(chat.key, "viewer", query) { true }
        val state = Json.parseToJsonElement(request("state")).jsonObject
        val cursor = assertNotNull(state.string("history"))
        assertTrue(ProjectRequest.uuid.matches(cursor))
        assertFails { request("history older") }
        val older = Json.parseToJsonElement(request("history $cursor")).jsonObject
        assertEquals(false, older.getValue("earlier").jsonPrimitive.boolean)
        assertTrue(older.getValue("messages").jsonArray.isEmpty())
        chat.close()
    }

    @Test
    fun liveSessionHasOneOwnerAndClosesWithWorkspace() = fixture { work, projects, project ->
        mock(work, "liveIdle")
        withTimeout(5000) {
            val ready = CompletableDeferred<Unit>()
            val collector = launch {
                projects.resumeNativeChat(project, id).collect { ready.complete(Unit) }
            }
            ready.await()
            assertFailsWith<SyncFailure> { projects.resumeNativeChat(project, id).first() }
            projects.close()
            collector.join()
        }
        val pid = Files.readAllLines(work.resolve("starts")).single().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
    }

    @Test
    fun brokenServerHasBoundedRetries() = fixture { work, projects, project ->
        mock(work, "broken")
        withTimeout(5000) {
            assertFailsWith<SyncFailure> { projects.resumeNativeChat(project, id).collect() }
        }
        assertEquals(4, Files.readAllLines(work.resolve("starts")).size)
    }

    private fun isolatedCli(work: Path, port: Int = 1): Path {
        val profile = Files.createDirectory(work.resolve("profile"))
        Files.writeString(profile.resolve("config.toml"), """
            model_provider = "fixture"
            model = "local"
            [model_providers.fixture]
            name = "fixture"
            base_url = "http://127.0.0.1:$port/v1"
            wire_api = "responses"
            request_max_retries = 0
            stream_max_retries = 0
        """.trimIndent())
        return cli(work, """
            import os, sys, pathlib
            root = pathlib.Path(__file__).parent
            binary = ${JsonPrimitive(CodexChats().executable())}
            os.chdir(root/'Projects/App')
            (root/'last-launch').write_text(str(os.getpid()))
            os.execve(binary, [binary] + sys.argv[1:], dict(HOME=str(root), CODEX_HOME=str(root/'profile'),
                      PATH=${JsonPrimitive(System.getenv("PATH"))}))
        """)
    }

    @Test
    fun isolatedCodexForwardsAnImageToTheLocalProvider() {
        org.junit.Assume.assumeTrue(java.lang.Boolean.getBoolean("ultima.codexCheck"))
        fixture { work, projects, project ->
            val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val received = CompletableDeferred<Boolean>()
            val file = work.resolve("shot.png")
            val image = java.awt.image.BufferedImage(64, 32, java.awt.image.BufferedImage.TYPE_INT_RGB)
            javax.imageio.ImageIO.write(image, "png", file.toFile())
            val png = java.util.Base64.getEncoder().encodeToString(ChatImages.fromFile(file))
            provider.createContext("/v1/responses") { exchange ->
                val request = exchange.requestBody.use { it.readBytes().decodeToString() }
                received.complete("input_image" in request && "data:image/png;base64,$png" in request)
                val data = listOf(
                    """{"type":"response.created","response":{"id":"r"}}""",
                    """{"type":"response.completed","response":{"id":"r","status":"completed"}}""",
                ).joinToString("") { "data: $it\n\n" }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            }
            provider.start()
            try {
                isolatedCli(work, provider.address.port)
                withTimeout(15000) {
                    val chat = projects.openNativeChat(project)
                    chat.send("", images = listOf(png))
                    assertTrue(received.await(), "Expected an image in the Codex provider request")
                    chat.close()
                }
            } finally { provider.stop(0) }
        }
    }

    /** Exercise Codex's own approval protocol. The local model fixture only asks for pwd.
     * The test declines and checks that Codex reports the denial to the fixture. */
    @Test
    fun isolatedCodexForwardsAndDeclinesAnActualCommandRequest() {
        org.junit.Assume.assumeTrue(java.lang.Boolean.getBoolean("ultima.codexCheck"))
        fixture { work, projects, project ->
            val provider = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val calls = AtomicInteger()
            val denied = CompletableDeferred<Boolean>()
            provider.createContext("/v1/responses") { exchange ->
                val request = exchange.requestBody.use { it.readBytes().decodeToString() }
                val seq = calls.incrementAndGet()
                val item = if (seq == 1) buildJsonObject {
                    put("type", "function_call")
                    put("call_id", "test-call")
                    put("name", "exec_command")
                    put("arguments", buildJsonObject {
                        put("cmd", "pwd")
                        put("sandbox_permissions", "require_escalated")
                        put("justification", "Verify that a test request can be declined.")
                    }.toString())
                } else {
                    val output = Json.parseToJsonElement(request).jsonObject["input"]?.jsonArray
                        ?.map { it.jsonObject }
                        ?.firstOrNull { it.string("call_id") == "test-call" && it.string("type") == "function_call_output" }
                        ?.get("output").toString().lowercase()
                    denied.complete("reject" in output || "denied" in output || "declin" in output)
                    buildJsonObject {
                        put("id", "msg-test")
                        put("type", "message")
                        put("role", "assistant")
                        putJsonArray("content") { addJsonObject { put("type", "output_text"); put("text", "Done") } }
                    }
                }
                val data = listOf(
                    """{"type":"response.created","response":{"id":"r$seq"}}""",
                    """{"type":"response.output_item.done","item":$item}""",
                    """{"type":"response.completed","response":{"id":"r$seq","status":"completed"}}""",
                ).joinToString("") { "data: $it\n\n" }.toByteArray()
                exchange.responseHeaders.add("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, data.size.toLong())
                exchange.responseBody.use { it.write(data) }
            }
            provider.start()
            try {
                isolatedCli(work, provider.address.port)
                withTimeout(15000) {
                    val row = projects.page(ProjectRequest(ProjectOp.CODEX, project), remote = true).rows.single()
                    val chat = projects.activeNativeChats(project).single()
                    assertEquals(chat.key, row.id)
                    assertEquals("ok", projects.exchange(row.id, "test", """{"op":"send","text":"Local test"}""") { true })
                    val view = chat.state.first { it.approvals.isNotEmpty() || it.outcome != null || it.error != null }
                    assertTrue(view.approvals.isNotEmpty(), "Unexpected turn outcome ${view.outcome}, ${calls.get()} calls")
                    val prompt = view.approvals.single()
                    assertEquals(CodexApprovalKind.COMMAND, prompt.kind)
                    assertTrue("pwd" in prompt.details)
                    val decision = buildJsonObject {
                        put("op", "decide")
                        put("token", prompt.token)
                        put("decision", "DECLINE")
                    }
                    assertEquals("ok", projects.exchange(row.id, "test", decision.toString()) { true })
                    chat.state.first { it.outcome == "completed" }
                    assertTrue(denied.await())
                    chat.close()
                }
            } finally {
                provider.stop(0)
            }
        }
    }

    /** Opt in with -PcodexCheck=true. Never use the developer's credentials, chats or model provider. */
    @Test
    fun isolatedCodexReaderAndResumeAfterWriterExit() {
        org.junit.Assume.assumeTrue(java.lang.Boolean.getBoolean("ultima.codexCheck"))
        fixture { work, projects, project ->
            val folder = projects.resolve(project)
            val exe = isolatedCli(work)
            fun server() = ProcessBuilder(exe.toString(), "app-server")
            val empty = buildJsonObject {}
            val threadId = CodexAppServer.connect(server()) {
                val started = call("thread/start", buildJsonObject {
                    put("cwd", folder.toString())
                    put("approvalPolicy", "never")
                    put("sandbox", "read-only")
                })
                val thread = started.getValue("thread").jsonObject.getValue("id").jsonPrimitive.content
                call("turn/start", buildJsonObject {
                    put("threadId", thread)
                    putJsonArray("input") { addJsonObject { put("type", "text"); put("text", "Local test") } }
                })
                assertTrue(JsonPrimitive(thread) in call("thread/loaded/list", empty).getValue("data").jsonArray)
                withTimeout(3000) {
                    while (projects.page(ProjectRequest(ProjectOp.CHATS, project), false).rows.none { it.id == thread })
                        delay(50)
                }
                val page = projects.chatHistory(project, thread)
                assertEquals(CodexChatState.OPEN_ELSEWHERE, page.state)
                assertFailsWith<SyncFailure> { projects.resumeNativeChat(project, thread).first() }
                assertEquals("Local test", page.turns.single().messages.single().text)
                CodexAppServer.connect(server()) {
                    assertFalse(JsonPrimitive(thread) in call("thread/loaded/list", empty).getValue("data").jsonArray)
                    assertFailsWith<SyncFailure> { call("thread/resume", resume(thread)) }
                }
                thread
            }
            val saved = projects.chatHistory(project, threadId)
            assertEquals(CodexChatState.NOT_LOADED, saved.state)
            assertEquals("Local test", saved.turns.single().messages.single().text)
            var interrupted = false
            var reconnecting = false
            withTimeout(10000) {
                projects.resumeNativeChat(project, threadId).first { event ->
                    if (event == CodexChatEvent.Reconnecting) reconnecting = true
                    if (event !is CodexChatEvent.Snapshot) return@first false
                    assertEquals(CodexChatState.IDLE, event.page.state)
                    assertEquals(saved.turns, event.page.turns)
                    if (interrupted) return@first true

                    // Terminate only this test's direct child, never a daemon or a real session.
                    val pid = Files.readString(work.resolve("last-launch")).toLong()
                    val child = ProcessHandle.current().children().use { children ->
                        children.filter { it.pid() == pid }.findFirst().orElseThrow()
                    }
                    assertTrue(child.destroy())
                    interrupted = true
                    false
                }
            }
            assertTrue(reconnecting)
        }
    }

    private fun resume(thread: String) = buildJsonObject {
        put("threadId", thread)
        put("excludeTurns", true)
    }
}
