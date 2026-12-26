package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

class CodexConversationTest {
    private val thread = UUID.randomUUID().toString()

    private fun fixture(mode: String, test: suspend (DesktopProjects, String, Path) -> Unit) = runBlocking {
        val work = Files.createTempDirectory("ultima-conversation-").toRealPath()
        val projects = DesktopProjects(work, work, CodexChats(work.toString(), work.resolve("profile")))
        try {
            val cli = Files.writeString(work.resolve("codex"), """
                #!/usr/bin/python3 -I
                import json, sys, pathlib, os
                root = pathlib.Path(__file__).parent
                cwd = str(root/'Projects/App')
                mode = '$mode'
                tid = '$thread'
                thread = dict(id=tid, cwd=cwd, status=dict(type='idle'))
                def write(**data):
                    print(json.dumps(data), flush=True)
                def event(method, **params):
                    write(method=method, params=dict(threadId=tid, **params))
                def approval(id, category, **params):
                    write(id=id, method='item/'+category+'/requestApproval',
                          params=dict(threadId=tid, turnId='t', itemId='item', startedAtMs=1, **params))
                def finish(status='completed'):
                    event('turn/completed', turn=dict(id='t', status=status))
                for line in sys.stdin:
                    req = json.loads(line)
                    method, p, rid = req.get('method'), req.get('params'), req.get('id')
                    if method == 'initialized': continue
                    if method is None:
                        with (root/'answers').open('a') as log: print(line.strip(), file=log)
                        if mode == 'permissions' and rid == 'file':
                            approval(90, 'permissions', cwd=cwd, permissions=dict(network=dict(enabled=True)))
                        elif mode == 'permissions' and rid == 90:
                            approval('deny', 'permissions', cwd=cwd, permissions=dict(network=dict(enabled=True)))
                        elif mode == 'stale' and rid == 'new':
                            finish()
                        elif mode != 'stale':
                            finish()
                        continue
                    def reply(**result): write(id=rid, result=result)
                    if method == 'initialize':
                        reply()
                    elif method == 'thread/start':
                        if 'config' in p:
                            config = p.pop('config')
                            output = config['shell_environment_policy']['set']['ULTIMA_OUTPUT_DIR']
                            assert output == os.environ['ULTIMA_OUTPUT_DIR']
                            assert config['sandbox_workspace_write']['writable_roots'] == [output]
                            (pathlib.Path(output)/'hello.txt').write_text('published')
                        assert p == dict(cwd=cwd, approvalPolicy='on-request', sandbox='workspace-write', approvalsReviewer='user')
                        with (root/'created').open('a') as log: print('start', file=log)
                        if mode == 'lostStart': sys.exit(0)
                        reply(thread=thread)
                    elif method == 'model/list':
                        assert p['includeHidden'] == False
                        reply(data=[dict(model='fixture', displayName='Test', defaultReasoningEffort='low',
                              supportedReasoningEfforts=[dict(reasoningEffort='low')])])
                    elif method == 'turn/start':
                        assert p['threadId'] == tid and p['input'] == [dict(type='text', text='Hello')]
                        with (root/'sent').open('a') as log: print('sent', file=log)
                        if mode == 'lostSend': sys.exit(0)
                        if mode == 'hang': sys.stdin.read(); break
                        if mode == 'stream':
                            assert p['model'] == 'fixture' and p['effort'] == 'low'
                            event('item/agentMessage/delta', turnId='t', itemId='agent', delta='Ответ')
                        if mode == 'command':
                            approval(rid, 'commandExecution', command='pwd', cwd=cwd)
                        reply(turn=dict(id='t', status='inProgress'))
                        event('turn/started', turn=dict(id='t', status='inProgress'))
                        if mode == 'picture':
                            path = (root/'link').read_text()
                            event('item/agentMessage/delta',turnId='t',itemId='a',delta='![Home](sandbox:'+path+')')
                        if mode == 'permissions':
                            event('item/started',turnId='t',item=dict(type='fileChange', id='item',
                                  changes=[dict(path='notes.txt', diff='+hello', kind=dict(type='add'))]))
                            approval('file','fileChange',reason='Create notes')
                        if mode == 'stale':
                            approval('old','commandExecution', command='pwd')
                            event('serverRequest/resolved',requestId='old')
                            write(id=789,method='item/commandExecution/requestApproval',
                                  params=dict(threadId='other',turnId='t',itemId='x',command='hidden'))
                            approval('new','commandExecution', command='ls', kind='humanCommand')
                    elif method == 'turn/steer':
                        assert p == dict(threadId=tid, expectedTurnId='t', input=[dict(type='text', text='More')])
                        reply(turnId='t')
                        event('item/agentMessage/delta', turnId='t',itemId='agent',delta='!')
                    elif method == 'turn/interrupt':
                        assert p == dict(threadId=tid, turnId='t')
                        reply()
                        finish('interrupted')
                    elif method == 'thread/list':
                        reply(data=[])
                    else:
                        raise AssertionError(method)
            """.trimIndent())
            check(cli.toFile().setExecutable(true))
            val project = projects.page(ProjectRequest(ProjectOp.CREATE, argument = "App"), false).rows.single()
            withTimeout(7000) { test(projects, project.id, work) }
        } finally {
            projects.close()
            work.toFile().deleteRecursively()
        }
    }

    private fun answers(work: Path) = Files.readAllLines(work.resolve("answers")).map { Json.parseToJsonElement(it).jsonObject }

    @Test
    fun assistantImageLinkProvidesThumbnailAndVerifiedOriginal() = fixture("picture") { projects, project, work ->
        val row = projects.page(ProjectRequest(ProjectOp.CODEX, project), true).rows.single()
        val chat = projects.activeNativeChats(project).single()
        val path = checkNotNull(chat.output).resolve("Home.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(60, 80, 1), "png", path.toFile())
        Files.writeString(work.resolve("link"), path.toString())
        chat.send("Hello")
        chat.state.first { it.turns.lastOrNull()?.messages?.lastOrNull()?.role == CodexRole.ASSISTANT }
        suspend fun exchange(query: String) = projects.exchange(row.id, "viewer", query) { true }
        val state = Json.parseToJsonElement(exchange("state")).jsonObject
        val picture = state.getValue("messages").jsonArray.last().jsonObject.getValue("pictures").jsonArray.single()
        val token = picture.jsonPrimitive.content.substringBefore('\t')
        assertTrue(exchange("image-thumb $token 0").isNotEmpty())
        assertContentEquals(Files.readAllBytes(path), java.util.Base64.getDecoder().decode(exchange("image-read $token 0")))
        assertFails { exchange("image-read $path 0") }
    }

    @Test
    fun linkedScreenshotUsesScopedImageTokensAndRejectsChangedFiles() {
        val root = Files.createTempDirectory("chat-project")
        val path = Files.createTempFile(Path.of("/tmp"), "codex-image", ".png")
        val link = root.resolve("link.png")
        try {
            val files = DesktopResults(root)
            val key = UUID.randomUUID().toString()
            val image = java.awt.image.BufferedImage(40, 20, java.awt.image.BufferedImage.TYPE_INT_RGB)
            javax.imageio.ImageIO.write(image, "png", path.toFile())
            val row = checkNotNull(files.chatImage("sandbox:$path", key))
            val id = row.substringBefore('\t')
            val query = listOf("image-read", id, "0")
            assertContentEquals(Files.readAllBytes(path), java.util.Base64.getDecoder().decode(files.readChatImage(key, query)))
            assertFails { files.readChatImage("other", query) }
            assertNull(files.chatImage("sandbox:/tmp/../other.png", key))
            assertNull(files.chatImage("sandbox:$link", key))
            Files.writeString(path, "changed")
            assertFails { files.readChatImage(key, query) }
            Files.delete(path)
            Files.writeString(link, "private")
            Files.createSymbolicLink(path, link)
            assertNull(files.chatImage("sandbox:$path", key))
        } finally {
            Files.deleteIfExists(path)
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun projectViewerAttachesToOneSessionAndCannotReuseAClosedGrant() = fixture("command") { projects, project, _ ->
        val request = ProjectRequest(ProjectOp.CODEX, project)
        assertFalse(request.copy(argument = "../other").valid())
        assertFailsWith<SyncFailure> { projects.page(request, true) { false } }
        val row = projects.page(request, true).rows.single()
        assertEquals(thread, row.name)
        assertEquals(row, projects.page(request.copy(argument = thread), true).rows.single())
        suspend fun exchange(query: String, grant: String = "viewer") = projects.exchange(row.id, grant, query) { true }
        assertTrue("hello.txt" in exchange("list"))
        val revision = Json.parseToJsonElement(exchange("state")).jsonObject.getValue("revision").jsonPrimitive.content
        assertEquals("same", exchange("state $revision"))
        val padding = "ф".repeat(900)
        val json = """{"op":"send","text":"Hello","padding":"$padding"}"""
        val parts = java.util.Base64.getEncoder().encodeToString(json.encodeToByteArray()).chunked(880)
        val id = UUID.randomUUID()
        assertEquals("next", exchange("part $id 0 " + parts.first()))
        assertFails { exchange("part $id 880 " + parts[1], "other") }
        assertEquals("next", exchange("part $id 880 " + parts[1]))
        val last = "last $id 1760 " + parts.last()
        assertEquals("ok", exchange(last))
        assertFails { exchange(last) }
        val chat = projects.activeNativeChats(project).single()
        val token = chat.state.first { it.approvals.isNotEmpty() }.approvals.single().token
        assertTrue(token in exchange("state $revision"))
        val decline = """{"op":"decide","token":"$token","decision":"DECLINE"}"""
        assertFailsWith<SyncFailure> { projects.exchange(row.id, "viewer", decline) { false } }
        assertEquals("ok", exchange(decline))
        assertFails { exchange(decline) }
        assertEquals("ok", exchange("""{"op":"close"}"""))
        assertFailsWith<SyncFailure> { exchange("state") }
    }

    @Test
    fun workspaceKeepsStreamingWithoutAViewerAndActionsTargetOneTurn() = fixture("stream") { projects, project, _ ->
        val model = projects.codexModels().single()
        val chat = projects.openNativeChat(project)
        assertEquals(thread, chat.state.value.threadId)
        assertFailsWith<SyncFailure> { projects.openNativeChat(project, thread) }
        assertFailsWith<IllegalArgumentException> { chat.send("Hello", model, "invalid") }
        chat.send("Hello", model, "low")
        val active = projects.activeNativeChats(project).single()
        assertTrue(projects.activeNativeChats("other").isEmpty())
        val view = active.state.first { it.turns.lastOrNull()?.messages?.lastOrNull()?.text == "Ответ" }
        assertEquals("t", view.activeTurn)
        assertEquals("Writing a response", view.activity)
        assertEquals("workspaceWrite", view.sandbox)
        assertEquals("on-request", view.approvalPolicy)
        assertFailsWith<SyncFailure> { active.send("Hello") }
        assertFailsWith<SyncFailure> { active.interrupt("old") }
        assertFailsWith<SyncFailure> { active.steer("old", "More") }
        active.steer("t", "More")
        active.state.first { it.turns.single().messages.last().text == "Ответ!" }
        active.interrupt("t")
        val end = active.state.first { it.outcome == "interrupted" }
        assertNull(end.activeTurn)
        assertEquals(listOf("Hello", "More", "Ответ!"), end.turns.single().messages.map { it.text })
        active.close()
        assertTrue(projects.activeNativeChats(project).isEmpty())
    }

    @Test
    fun commandWithSameNumericIdAsClientRequestNeedsExplicitDecision() = fixture("command") { projects, project, work ->
        val chat = projects.openNativeChat(project)
        chat.send("Hello")
        val prompt = chat.state.first { it.approvals.isNotEmpty() }.approvals.single()
        assertTrue("pwd" in prompt.details)
        assertFalse(Files.exists(work.resolve("answers")))
        assertFailsWith<SyncFailure> { chat.decide(prompt.token, CodexDecision.TURN) }
        chat.decide(prompt.token, CodexDecision.SESSION)
        chat.state.first { it.outcome == "completed" }
        assertFailsWith<SyncFailure> { chat.decide(prompt.token, CodexDecision.ONCE) }
        val answer = answers(work).single()
        assertEquals(JsonPrimitive(3), answer["id"])
        assertEquals("acceptForSession", answer.getValue("result").jsonObject.string("decision"))
    }

    @Test
    fun fileAndNetworkRequestsUseTheirOwnScopeAndExactPermissions() = fixture("permissions") { projects, project, work ->
        val chat = projects.openNativeChat(project)
        chat.send("Hello")
        val file = chat.state.first { it.approvals.isNotEmpty() }.approvals.single()
        assertTrue("notes.txt" in file.details && "+hello" in file.details)
        chat.decide(file.token, CodexDecision.ONCE)
        val network = chat.state.first { it.approvals.isNotEmpty() }.approvals.single()
        assertFalse(CodexDecision.ONCE in network.choices)
        chat.decide(network.token, CodexDecision.TURN)
        val deny = chat.state.first { it.approvals.isNotEmpty() }.approvals.single()
        chat.decide(deny.token, CodexDecision.DECLINE)
        chat.state.first { it.outcome == "completed" }
        val replies = answers(work).map { it.getValue("result").jsonObject }
        assertEquals("accept", replies[0].string("decision"))
        assertEquals("turn", replies[1].string("scope"))
        assertEquals("""{"network":{"enabled":true}}""", replies[1]["permissions"].toString())
        assertEquals("{}", replies[2]["permissions"].toString())
    }

    @Test
    fun resolvedAndCrossThreadRequestsCannotBeAccepted() = fixture("stale") { projects, project, work ->
        val chat = projects.openNativeChat(project)
        chat.send("Hello")
        val prompt = chat.state.first { it.approvals.any { p -> "ls" in p.details } }.approvals.single()
        assertFalse(CodexDecision.SESSION in prompt.choices)
        chat.decide(prompt.token, CodexDecision.DECLINE)
        chat.state.first { it.outcome == "completed" }
        val replies = answers(work)
        assertEquals(JsonPrimitive(789), replies.first()["id"])
        assertTrue("error" in replies.first())
        assertEquals("decline", replies.last().getValue("result").jsonObject.string("decision"))
    }

    @Test
    fun neverReplaysCreationAfterMissingReply() = fixture("lostStart") { projects, project, work ->
        assertFailsWith<SyncFailure> { projects.openNativeChat(project) }
        assertEquals(1, Files.readAllLines(work.resolve("created")).size)
    }

    @Test
    fun neverReplaysAnUnacknowledgedMessage() = fixture("lostSend") { projects, project, work ->
        val chat = projects.openNativeChat(project)
        assertFails { chat.send("Hello") }
        chat.state.first { it.error != null }
        assertEquals(1, Files.readAllLines(work.resolve("sent")).size)
        assertEquals(1, Files.readAllLines(work.resolve("created")).size)
    }

    @Test
    fun closingCancelsBothPendingAndQueuedMessages() = fixture("hang") { projects, project, work ->
        val chat = projects.openNativeChat(project)
        coroutineScope {
            val first = async { assertFails { chat.send("Hello") } }
            while (!Files.exists(work.resolve("sent"))) delay(10)
            val queued = async(start = CoroutineStart.UNDISPATCHED) { assertFails { chat.send("Hello") } }
            withTimeout(2000) {
                chat.close()
                first.await()
                queued.await()
            }
        }
        assertEquals(1, Files.readAllLines(work.resolve("sent")).size)
    }

    /** Separate opt-in. Sends two short prompts using the local Codex login and quota. */
    @Test
    fun liveEphemeralConversation() {
        org.junit.Assume.assumeTrue(java.lang.Boolean.getBoolean("ultima.codexLiveCheck"))
        runBlocking {
            val folder = Files.createTempDirectory("ultima-live-check-").toRealPath()
            try {
                withTimeout(90000) {
                    val builder = ProcessBuilder(CodexChats().executable(), "app-server").directory(folder.toFile())
                    CodexAppServer.connect(builder) {
                        val server = this
                        val result = call("thread/start", buildJsonObject {
                            put("ephemeral", true)
                            put("cwd", folder.toString())
                            put("sandbox", "read-only")
                            put("approvalPolicy", "on-request")
                            put("approvalsReviewer", "user")
                        })
                        val info = result.getValue("thread").jsonObject
                        val id = checkNotNull(info.string("id"))
                        assertEquals(folder.toString(), info.string("cwd"))
                        assertEquals(true, info.getValue("ephemeral").jsonPrimitive.boolean)
                        val chat = CodexConversation("temporary", id)
                        var deltas = 0
                        val session = launch {
                            chat.serve(server, id, CodexHistoryPage(CodexChatState.IDLE, emptyList(), null),
                                {}, { CodexChatState.IDLE }) { if (it is CodexChatEvent.Text) deltas++ }
                        }
                        try {
                            chat.ready.await()
                            for ((question, expected) in listOf(
                                "Do not use tools. Reply with exactly the word PEAR." to "PEAR",
                                "Do not use tools. Reply with the previous word followed by 2, no space." to "PEAR2",
                            )) {
                                chat.send(question)
                                val done = chat.state.first { it.outcome != null || it.approvals.isNotEmpty() }
                                assertEquals("completed", done.outcome)
                                assertTrue(done.turns.last().messages.last().text.trim() == expected)
                            }
                            assertTrue(deltas >= 2)
                        } finally {
                            session.cancelAndJoin()
                        }
                    }
                }
            } finally {
                folder.toFile().deleteRecursively()
            }
        }
    }
}
