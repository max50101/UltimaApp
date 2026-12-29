package app.ultima.desktop

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.asSkiaBitmap
import app.ultima.domain.ProjectRow
import app.ultima.domain.ProjectPage
import app.ultima.domain.PairedDevice
import app.ultima.domain.SyncFailure
import app.ultima.domain.TerminalSharingStatus
import app.ultima.platform.desktop.WorkspaceSelection
import app.ultima.platform.desktop.pasteTransferImage
import app.ultima.platform.desktop.DesktopWorkspaces
import app.ultima.ui.Appearance
import app.ultima.ui.ThemeMode
import app.ultima.ui.DesktopWorkspaceScreen
import app.ultima.ui.WorkspaceTheme
import java.awt.datatransfer.*
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import app.ultima.presentation.*
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

class DesktopControllerTest {
    @get:org.junit.Rule val preferencesFolder = org.junit.rules.TemporaryFolder()

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun appearancePersistsAcrossWorkspacesAndKeepsTerminalIndependent() =
        runDesktopComposeUiTest(width = 1320, height = 910) {
            val root = preferencesFolder.root.toPath()
            fun open() = DesktopWorkspaces(root.resolve("selected-workspace"), root)
            val store = open()
            val initial = store.appearanceSettings()
            assertEquals(Appearance(ThemeMode.LIGHT, ThemeMode.DARK), initial)
            assertFalse(initial.workspace.dark(true))
            assertTrue(initial.terminal.dark(false))
            assertTrue(ThemeMode.SYSTEM.dark(true))
            assertFalse(ThemeMode.SYSTEM.dark(false))
            setContent {
                DesktopAppearance(store, initial) {
                    DesktopWorkspaceScreen(TaskBoardState(loading = false),
                        ActivityState(loading = false, destination = WorkspaceDestination.SETTINGS), {}, {})
                }
            }
            onNodeWithTag("settings-APPEARANCE").performClick()
            onNodeWithTag("appearance-Workspace-Light").assertIsSelected()
            onNodeWithTag("appearance-Terminal-Dark").assertIsSelected()
            fun capture(name: String) {
                java.io.File("build/reports/appearance-$name.png").apply {
                    parentFile.mkdirs()
                    writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
                }
            }
            capture("light")
            onNodeWithTag("appearance-Workspace-Dark").performClick()
            onNodeWithTag("appearance-Terminal-Light").performClick()
            onNodeWithTag("appearance-Workspace-Dark").assertIsSelected()
            onNodeWithTag("appearance-Terminal-Light").assertIsSelected()
            capture("dark")
            waitUntil(timeoutMillis = 3000) { open().appearanceSettings() == Appearance(ThemeMode.DARK, ThemeMode.LIGHT) }
            assertTrue(store.select(root.resolve("other")))
            onNodeWithTag("appearance-Workspace-System").performClick()
            waitUntil(timeoutMillis = 3000) { open().appearanceSettings() == Appearance(ThemeMode.SYSTEM, ThemeMode.LIGHT) }
            assertEquals(root.resolve("other"), open().initial())
            assertTrue(store.saveAppearance("UNKNOWN", "BAD"))
            assertEquals(Appearance(), open().appearanceSettings())
        }


    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun remoteAndroidActionsSurviveFailedDetectionAndRefreshWithTheCatalog() =
        runDesktopComposeUiTest(width = 1330, height = 850) {
            val project = ProjectRow("photo", "AiPhoto", "Folder")
            val state = mutableStateOf(TerminalsState(projectsOpen = true, projectSource = "pc",
                projects = mapOf("pc" to ProjectPage(listOf(project))),
                sharing = TerminalSharingStatus(linked = true, relay = app.ultima.domain.RelayState.ONLINE,
                    starters = listOf(app.ultima.domain.RemoteStarter("pc", "PC", false)))))
            var checks = 0
            val client = AndroidClient({ host, scope, query ->
                assertEquals("pc", host)
                assertEquals("D:photo", scope)
                assertEquals("detect", query)
                when (++checks) {
                    1 -> throw SyncFailure("Timeout")
                    2 -> throw SyncFailure("Catalog expired", accessDenied = true)
                    3 -> "yes"
                    else -> "no"
                }
            }, { error("Detection must not start an emulator") })
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    androidx.compose.runtime.CompositionLocalProvider(
                        LocalAndroidClient provides client,
                        app.ultima.ui.LocalAndroidProject provides { current, device, row, send ->
                            rememberAndroidLauncher(current, device, row, send)
                        },
                        app.ultima.ui.LocalCodex provides { _, _, _ -> },
                    ) {
                        DesktopWorkspaceScreen(TaskBoardState(loading = false),
                            ActivityState(loading = false, destination = WorkspaceDestination.TERMINALS), {}, {},
                            terminals = state.value, onTerminals = events::add)
                    }
                }
            }
            onNodeWithTag("project-photo").performClick()
            mainClock.advanceTimeBy(4000)
            runOnIdle { assertEquals(2, checks) }
            onNodeWithContentDescription("Project actions").performClick()
            onNodeWithText("Android Actions").assertIsDisplayed()
            state.value = state.value.copy(projectCatalogRevision = 1)
            onNodeWithText("Run & test").assertIsDisplayed()
            state.value = state.value.copy(projectCatalogRevision = 2)
            onNodeWithText("Run & test").assertDoesNotExist()
            onNodeWithText("Android Actions").assertDoesNotExist()
            assertTrue(events.filterIsInstance<TerminalsIntent.Project>().none {
                it.request.op == app.ultima.domain.ProjectOp.ANDROID
            })
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun androidPanelTargetsOnlyThisComputerAndAttachesWithoutSending() =
        runDesktopComposeUiTest(width = 1380, height = 870) {
            val target = NativeChatTarget(null, "app", "C:test", "1")
            val state = TerminalsState(nativeChat = target,
                projects = mapOf(null to ProjectPage(listOf(ProjectRow("app", "AiMusic", "main")))),
                pane = EmulatorPaneState(screens = listOf(app.ultima.domain.DeviceScreen("emulator-5554", "Pixel_9", 1080, 2400, true)),
                    remote = listOf(app.ultima.domain.RemoteScreen("mac", "Other", "emulator-5554", "Pixel_9", 1080, 2400, true))))
            assertEquals("remote:mac:emulator-5554", androidScreens(state, "mac").single().key)
            assertTrue(androidScreens(state, "elsewhere").isEmpty())
            val image = checkNotNull(javaClass.getResourceAsStream("/ultima.png")).use { it.readBytes() }
            val requests = mutableListOf<String>()
            val events = mutableListOf<TerminalsIntent>()
            val client = AndroidClient({ host, scope, query ->
                assertNull(host)
                assertEquals("D:app", scope)
                requests.add(query)
                when (query) {
                    "detect" -> "yes"
                    "info" -> """[":app"]"""
                    "profiles" -> "Pixel_8"
                    "status" -> """{"module":":app","avd":"Pixel_9","busy":false,"failed":false,"step":"App launched on Pixel_9"}"""
                    "attach :app Pixel_9 emulator-5554" -> java.util.Base64.getEncoder().encodeToString(image)
                    "run :app Pixel_9 emulator-5554", "save :app Pixel_9 emulator-5554" -> "ok"
                    else -> error(query)
                }
            }, { key ->
                assertEquals("emulator-5554", key)
                EmulatorSource(kotlinx.coroutines.flow.flow { awaitCancellation() }, kotlinx.coroutines.flow.emptyFlow()) {}
            })
            setContent {
                WorkspaceTheme {
                    androidx.compose.runtime.CompositionLocalProvider(LocalAndroidClient provides client) {
                        NativeChatScreen(state, target, { events.add(it) }) { _, query ->
                            when (query) {
                                "state" -> """{"status":"IDLE","revision":"r","connected":true,"imageInput":true,
                                    "earlier":false,"approvals":[],"messages":[{"role":"ASSISTANT","text":"Ready to test."}]}"""
                                "state r" -> "same"
                                "models" -> "[]"
                                "list" -> ""
                                else -> error("Unexpected automatic action")
                            }
                        }
                    }
                }
            }
            onNodeWithText("Android").performClick()
            onNodeWithText("Run App", substring = true).performClick()
            assertTrue("run :app Pixel_9 emulator-5554" in requests)
            onNodeWithText("Home").performClick()
            assertTrue(events.filterIsInstance<TerminalsIntent.ScreenEvent>().any { it.key == "emulator-5554" })
            onNodeWithText("Save to Results").performClick()
            onNodeWithText("Screenshot saved in project Results").assertIsDisplayed()
            onNodeWithText("Attach screen").performClick()
            waitUntil(timeoutMillis = 5000) {
                onAllNodesWithContentDescription("Attached image 1").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("Couldn't read this image", substring = true).assertDoesNotExist()
            java.io.File("build/reports/android-chat.png").apply {
                parentFile.mkdirs()
                writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
            }
            onNodeWithText("Hide device").performClick()
            onNodeWithContentDescription("Attached image 1").assertIsDisplayed()
            assertTrue(events.contains(TerminalsIntent.AndroidPanel(false)))
        }

    @Test
    fun syntaxHighlightingPreservesLongStringLiteralsAndComments() {
        val code = "val data = \"" + "x".repeat(50000) + "\" // test"
        for (dark in listOf(false, true)) {
            val result = highlightedCode(code, dark)
            assertEquals(code, result.text)
            assertEquals(3, result.spanStyles.size)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatLoadsHistoryAndSendsSelectedPermissionsOnlyOnSubmit() =
        runDesktopComposeUiTest(width = 1080, height = 780) {
            val submitted = java.util.concurrent.ConcurrentLinkedQueue<String>()
            setContent {
                WorkspaceTheme {
                    NativeChatScreen(TerminalsState(), NativeChatTarget(null, "app", "C:test", "1"), {}) { _, query ->
                        when (query) {
                            "models" -> "[]"
                            "list" -> ""
                            "state" -> """{"status":"IDLE","revision":"r","connected":true,
                                "earlier":true,"history":"page","accessPicker":true,"approvals":[],
                                "tokens":500,"contextWindow":2000,"messages":[{"id":"2","role":"USER","text":"Latest"}]}"""
                            "state r" -> "same"
                            "history page" -> """{"earlier":false,"messages":[{"id":"1","role":"USER","text":"Previous"}]}"""
                            "limits" -> """[{"minutes":300,"used":42}]"""
                            else -> { submitted.add(query); "ok" }
                        }
                    }
                }
            }
            onNodeWithText("Load earlier messages").performClick()
            onNodeWithText("Previous").assertIsDisplayed()
            onAllNodesWithText("Latest").onLast().assertIsDisplayed()
            onNodeWithText("Load earlier messages").assertDoesNotExist()
            onNodeWithText("Context 25%").performClick()
            onNodeWithText("5 h · 42% used").assertIsDisplayed()
            onNodeWithText("Done").performClick()
            onNodeWithText("Permissions ·", substring = true).performClick()
            onNodeWithText("Read only").performClick()
            onNodeWithText("Next message · Read only").assertIsDisplayed()
            assertTrue(submitted.isEmpty())
            onNode(hasSetTextAction()).performTextInput("Review")
            onNodeWithContentDescription("Send").performClick()
            waitUntil(timeoutMillis = 5000) { submitted.isNotEmpty() }
            assertTrue(submitted.single().contains(""""access":"readOnly""""))
        }

    private fun assistantMessage(text: String) = buildJsonObject {
        put("role", "ASSISTANT")
        put("text", text)
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun chatOptionsFetchHostLimitsOnDemandAndRecoverAfterRefreshFailure() =
        runDesktopComposeUiTest(width = 1080, height = 780) {
            var requests = 0
            val target = NativeChatTarget("pc", "app", "C:test", "1")
            setContent {
                WorkspaceTheme {
                    NativeChatScreen(TerminalsState(), target, {}) { scope, query ->
                        when (query) {
                            "models" -> "[]"
                            "state" -> """{"status":"IDLE","revision":"r","connected":true,
                                "approvals":[],"messages":[{"role":"USER","text":"Hello"}]}"""
                            "state r" -> "same"
                            "limits" -> {
                                assertEquals("C:test", scope)
                                when (++requests) {
                                    1 -> """[{"minutes":300,"used":42,"reset":1900000000},{"minutes":10080,"used":100}]"""
                                    2 -> throw SyncFailure("Offline")
                                    else -> "[]"
                                }
                            }
                            else -> ""
                        }
                    }
                }
            }
            onNodeWithText("Usage").assertIsDisplayed()
            runOnIdle { assertEquals(0, requests) }
            onNodeWithContentDescription("Chat options").performClick()
            onNodeWithText("5 h").assertIsDisplayed()
            onNodeWithText("58% left").assertIsDisplayed()
            onNodeWithText("7 days").assertIsDisplayed()
            onNodeWithText("0% left").assertIsDisplayed()
            onNodeWithText("Resets ", substring = true).assertIsDisplayed()
            onNodeWithText("Refresh").performClick()
            onNodeWithText("Couldn’t load limits. Try refreshing.").assertIsDisplayed()
            onNodeWithText("Refresh").performClick()
            onNodeWithText("Usage limits unavailable for this account.").assertIsDisplayed()
            onNodeWithText("End session").assertIsEnabled()
            runOnIdle { assertEquals(3, requests) }
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatShowsReadOnlyMarkdownTasksAndPreservesOrdinaryListsAndCode() =
        runDesktopComposeUiTest(width = 575, height = 515) {
            val text = """
                ### Монетизация

                - [ ] Реальное получение статуса подписки.
                - [x] Получение **цен** в рублях.
                * [X] Интеграция CloudPayments.
                  + [ ] Восстановление покупок.
                - [ ] Серверная проверка запрета покупки токенов без действующей подписки.

                - Обычный пункт
                - [ссылка](docs/test.md)

                ```md
                - [x] пример
                ```
            """.trimIndent()
            setContent {
                WorkspaceTheme {
                    androidx.compose.material3.Surface {
                        ChatMessage(assistantMessage(text), { error("Unexpected fetch") }, {})
                    }
                }
            }
            onNodeWithText("Реальное получение статуса подписки.").assertIsOff().assertHasNoClickAction()
            onNodeWithText("Получение цен в рублях.").assertIsOn().assertHasNoClickAction()
            onNodeWithText("Интеграция CloudPayments.").assertIsOn()
            val nested = onNodeWithText("Восстановление покупок.").assertIsOff().fetchSemanticsNode().boundsInRoot
            val wrapped = onNodeWithText("Серверная проверка", substring = true).assertIsOff().fetchSemanticsNode().boundsInRoot
            assertTrue(nested.left > wrapped.left && wrapped.height > nested.height)
            onNodeWithText("• Обычный пункт", substring = true).assertIsDisplayed()
            onNodeWithText("• ссылка", substring = true).assertIsDisplayed()
            onNodeWithText("- [x] пример").assertIsDisplayed()
            java.io.File("build/reports/chat-tasks.png").apply {
                parentFile.mkdirs()
                writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatLaysOutRussianTablesWithSharedColumnWidths() = runDesktopComposeUiTest(width = 790, height = 750) {
        val text = """
            ## 1. Что проверено на реальном бэкенде

            | Функция | Статус |
            |---|---|
            | Авторизация и восстановление аккаунта | ✅ |
            | Генерация песни по описанию | ✅ |
            | Создание кавера с готовым голосом | ✅ |
            | Visual Clip | ✅ |
            | Воспроизведение и скачивание | ✅ |
            | Списание кредитов | ✅ |

            ## 2. Что ещё не проверено на реальном бэкенде

            | Функция | Причина |
            |:---|:---|
            | 🔴 Клонирование голоса | Нужен **разрешённый** образец голоса |
            | 🔴 Кавер с клонированным голосом | Для проверки сначала нужно завершить клонирование и получить идентификатор голоса. |

            Осталось проверить два сценария.
        """.trimIndent()
        val message = assistantMessage(text)
        setContent {
            WorkspaceTheme {
                androidx.compose.material3.Surface {
                    ChatMessage(message, { error("Tables must not access the host") }, {})
                }
            }
        }
        onAllNodesWithText("Функция").assertCountEquals(2)
        onNodeWithText("|---|---|", substring = true).assertDoesNotExist()
        onNodeWithText("Нужен разрешённый образец голоса").assertIsDisplayed()
        val status = onNodeWithText("Статус").fetchSemanticsNode().boundsInRoot
        val checks = onAllNodesWithText("✅").fetchSemanticsNodes()
        assertEquals(6, checks.size)
        assertTrue(checks.all { it.boundsInRoot.left == status.left && it.boundsInRoot.right == status.right })
        assertEquals(status.left, onNodeWithText("Visual Clip").fetchSemanticsNode().boundsInRoot.right)
        onNodeWithText("Осталось проверить два сценария.").assertIsDisplayed()
        java.io.File("build/reports/chat-tables.png").apply {
            parentFile.mkdirs()
            writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        }
    }

    @Test
    fun checklistBelowTableKeepsSectionsAndInlineExamplesSeparate() {
        val content = "A|B\n---|---\n1|2\n\n### Status\n- [ ] One\nDone\n- [X] Two\n`- [x]`"
        val blocks = answerBlocks(content)
        assertIs<AnswerBlock.Table>(blocks.first())
        assertEquals(AnswerBlock.Paragraph("\n### Status"), blocks[1])
        assertFalse(assertIs<AnswerBlock.Checklist>(blocks[2]).entries.single().checked)
        assertEquals(AnswerBlock.Paragraph("Done"), blocks[3])
        assertTrue(assertIs<AnswerBlock.Checklist>(blocks[4]).entries.single().checked)
        assertEquals(AnswerBlock.Paragraph("`- [x]`"), blocks.last())
    }

    @Test
    fun tableBlocksPreserveSurroundingTextCodeEscapesAndIncompleteRows() {
        val blocks = answerBlocks("Before\nName | Example | Count\n:--|:--:|--:\na\\|b | `x|y` | 4\nnext | partial")
        val table = assertIs<AnswerBlock.Table>(blocks[1])
        assertEquals(AnswerBlock.Paragraph("Before"), blocks.first())
        assertEquals(listOf("a|b", "`x|y`", "4"), table.rows[1])
        assertEquals(listOf(TextAlign.Start, TextAlign.Center, TextAlign.End), table.alignment)
        assertEquals(AnswerBlock.Paragraph("next | partial"), blocks.last())
        for (text in listOf("A | B\n---", "This | is\nnot | a table", "A | B\n---|---|---", "Text\n---")) {
            assertEquals(listOf(AnswerBlock.Paragraph(text)), answerBlocks(text))
        }
        val emptyCell = assertIs<AnswerBlock.Table>(answerBlocks("|A|B|\r\n|---|---|\r\n|a||").single())
        assertEquals(listOf("a", ""), emptyCell.rows.last())
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatScrollsWideTablesAndLeavesFencedExamplesLiteral() =
        runDesktopComposeUiTest(width = 370, height = 530) {
            val text = "```md\n| literal | example |\n|---|---|\n```\n\nA|B|C|D|E|F\n---|---|---|---|---|---\n1|2|3|4|5|6"
            val message = assistantMessage(text)
            setContent {
                androidx.compose.material3.MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    androidx.compose.material3.Surface { ChatMessage(message, { error("Unexpected fetch") }, {}) }
                }
            }
            onNodeWithText("| literal | example |\n|---|---|").assertIsDisplayed()
            onNodeWithContentDescription("Scroll table").assertIsDisplayed()
            onNodeWithText("F").performScrollTo().assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun scrollingToTheTopFetchesOnePageAndKeepsThePreviousMessageVisible() =
        runDesktopComposeUiTest(width = 740, height = 650) {
            fun page(start: Int): String {
                val rows = (start..start + 19).joinToString(",") { """{"id":"$it","role":"USER","text":"Row $it"}""" }
                return """{"status":"IDLE","connected":true,"revision":"r","history":"$start",
                           "earlier":true,"approvals":[],"messages":[$rows]}"""
            }
            val requests = mutableListOf<String>()
            setContent {
                WorkspaceTheme {
                    NativeChatScreen(TerminalsState(), NativeChatTarget(null, "app", "C:test", "1"), {}) { _, query ->
                        when (query) {
                            "models" -> "[]"
                            "state" -> page(21)
                            "state r" -> "same"
                            "list" -> ""
                            else -> { requests.add(query); page(1) }
                        }
                    }
                }
            }
            onNodeWithText("Row 40").assertIsDisplayed()
            assertTrue(requests.isEmpty())
            onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            onNodeWithText("Row 22").assertIsDisplayed()
            assertEquals(listOf("history 21"), requests)
            onNodeWithContentDescription("Scroll to bottom").performClick()
            onNodeWithText("Row 40").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatScrollsToTheLastLineAndPreservesReadingPosition() =
        runDesktopComposeUiTest(width = 710, height = 560) {
            val shown = mutableStateOf(true)
            val messages = (1..18).joinToString(",") { """{"role":"USER","text":"Message $it"}""" }
            val updates = kotlinx.coroutines.channels.Channel<String>(1)
            fun state(last: String) = """{"status":"IDLE","revision":"$last","connected":true,
                "earlier":true,"approvals":[],"messages":[$messages,{"role":"ASSISTANT","text":"$last"}]}"""
            setContent {
                WorkspaceTheme {
                    val target = NativeChatTarget(null, "app", "C:test", "1")
                    val draft = rememberChatDraft(target.takeIf { shown.value })
                    if (shown.value) NativeChatScreen(TerminalsState(), target, {}, draft) { _, query ->
                        when (query) {
                            "models" -> "[]"
                            "state" -> state("Latest")
                            "list" -> ""
                            else -> updates.receive()
                        }
                    }
                }
            }
            onNodeWithContentDescription("Chat scrollbar").assertIsDisplayed()
            onNodeWithText("Latest").assertIsDisplayed()
            onNodeWithContentDescription("Scroll to bottom").assertDoesNotExist()
            onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            onNodeWithText("Message 2").assertIsDisplayed()
            onNodeWithContentDescription("Scroll to bottom").assertIsDisplayed()
            shown.value = false
            waitForIdle()
            shown.value = true
            onNodeWithText("Message 2").assertIsDisplayed()
            updates.trySend(state("Updated"))
            mainClock.advanceTimeBy(2200)
            onNodeWithText("Message 2").assertIsDisplayed()
            onNodeWithContentDescription("Scroll to bottom").performClick()
            onNodeWithText("Updated").assertIsDisplayed()
            onNodeWithContentDescription("Scroll to bottom").assertDoesNotExist()
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatShowsPastPublicationsAndRefreshesTheOpenPanel() = runDesktopComposeUiTest(width = 1230, height = 750) {
        val target = NativeChatTarget(null, "app", "C:new-chat", "1")
        val previous = "00000000-0000-0000-0000-000000000001"
        val current = "00000000-0000-0000-0000-000000000002"
        var published = "$previous\t10\t1\t$previous\tPrevious.pdf"
        setContent {
            WorkspaceTheme {
                NativeChatScreen(TerminalsState(projectResults = null to "P:previous"), target, {}) { scope, query ->
                    when (query) {
                        "list" -> if (scope == "P:app") published else ""
                        "models" -> "[]"
                        "state" -> """{"status":"IDLE","revision":"rev","connected":true,"approvals":[],"messages":[]}"""
                        else -> "same"
                    }
                }
            }
        }
        onNodeWithText("What should we work on?").assertIsDisplayed()
        onAllNodesWithText("Results").onLast().performClick()
        onNodeWithText("Project results").assertIsDisplayed()
        onNodeWithText("Previous.pdf").assertIsDisplayed()
        published += "\n$current\t10\t2\t$current\tLatest.md"
        mainClock.advanceTimeBy(4700)
        onNodeWithText("Latest.md").assertIsDisplayed()
        onNodeWithText("Previous.pdf").assertIsDisplayed()
        onNodeWithText("2").assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun fullscreenRemoteChatKeepsDraftAcrossSettingsAndRecoversAfterRefreshFailure() =
        runDesktopComposeUiTest(width = 1396, height = 888) {
            val activity = mutableStateOf(ActivityState(loading = false, destination = WorkspaceDestination.TERMINALS))
            val target = NativeChatTarget("pc", "app", "C:test", "1")
            lateinit var draft: ChatDraft
            val confirm = CompletableDeferred<Unit>()
            val sends = java.util.concurrent.atomic.AtomicInteger()
            var failed = false
            setContent {
                draft = rememberChatDraft()
                androidx.compose.runtime.CompositionLocalProvider(app.ultima.ui.LocalCodex provides { state, chat, send ->
                    NativeChatScreen(state, chat, send, draft) { _, query ->
                        when {
                            query == "models" -> "[]"
                            query.startsWith("last ") -> { sends.incrementAndGet(); confirm.await(); "ok" }
                            query == "state" -> """{"status":"IDLE","revision":"r","connected":true,"approvals":[],"messages":[]}"""
                            query == "state r" && sends.get() == 0 -> "same"
                            query == "state r" && !failed -> { failed = true; throw SyncFailure("Temporary outage") }
                            query == "state r" -> """{"status":"IDLE","revision":"next","connected":true,"approvals":[],
                                "messages":[{"role":"USER","text":"Check this"}]}"""
                            else -> "same"
                        }
                    }
                }) {
                    DesktopWorkspaceScreen(TaskBoardState(loading = false), activity.value, {}, {
                        if (it is ActivityIntent.Navigate) activity.value = activity.value.copy(destination = it.destination)
                    }, terminals = TerminalsState(projectsOpen = true, nativeChat = target), terminalFullscreen = true)
                }
            }
            onNode(hasSetTextAction()).performTextInput("Check this")
            onNodeWithTag("navigation-SETTINGS").performClick()
            onNodeWithTag("settings-screen").assertIsDisplayed()
            onNodeWithTag("navigation-PROJECTS").performClick()
            onNode(hasSetTextAction()).assertTextContains("Check this")
            onNodeWithContentDescription("Send").performClick()
            waitUntil(timeoutMillis = 3000) { sends.get() == 1 }
            onNodeWithTag("navigation-SETTINGS").performClick()
            onNodeWithTag("settings-screen").assertIsDisplayed()
            confirm.complete(Unit)
            waitUntil(timeoutMillis = 3000) { draft.text.value.isEmpty() }
            onNodeWithTag("navigation-PROJECTS").performClick()
            mainClock.advanceTimeBy(5000)
            // The first user message is also used as the chat title.
            onAllNodesWithText("Check this").onLast().assertIsDisplayed()
            java.io.File("build/reports/fullscreen-chat.png").apply {
                parentFile.mkdirs()
                writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
            }
            onNodeWithText("Reconnect").assertDoesNotExist()
            assertTrue(failed)
            assertEquals("", draft.text.value)
            assertEquals(1, sends.get())
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun remoteChatRecoversAfterLongLossAndKeepsTranscriptAcrossNavigation() =
        runDesktopComposeUiTest(width = 1320, height = 800) {
            val chat = NativeChatTarget("pc", "app", "C:active", "thread")
            val online = TerminalSharingStatus(linked = true, relay = app.ultima.domain.RelayState.ONLINE,
                streamRoute = "LAN", chatPing = app.ultima.domain.ChatPing("pc", 12))
            val sharing = mutableStateOf(online)
            val shown = mutableStateOf(true)
            var offline = false
            var answer = "Before loss"
            val reads = mutableListOf<String>()
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                val draft = rememberChatDraft(chat)
                if (shown.value) WorkspaceTheme {
                    NativeChatScreen(TerminalsState(nativeChat = chat, sharing = sharing.value), chat, events::add, draft) { _, query ->
                        when {
                            query == "models" -> "[]"
                            query.startsWith("state") -> {
                                reads += query
                                if (offline) throw SyncFailure("Timeout")
                                """{"revision":"r","status":"IDLE","connected":true,"approvals":[],
                                    "messages":[{"role":"ASSISTANT","text":"$answer"}]}"""
                            }
                            else -> error("Unexpected action")
                        }
                    }
                }
            }
            onNodeWithText("LAN · 12 ms · Good").assertIsDisplayed()
            onNode(hasSetTextAction()).performTextInput("Keep draft")
            offline = true
            mainClock.advanceTimeBy(6000)
            onNodeWithText("Connection lost. Retrying automatically…").assertIsDisplayed()
            onNodeWithText("Before loss").assertIsDisplayed()
            onNodeWithContentDescription("Send").assertIsNotEnabled()
            offline = false
            answer = "Recovered"
            mainClock.advanceTimeBy(5000)
            onNodeWithText("Recovered").assertIsDisplayed()
            onNodeWithText("Reconnect").assertDoesNotExist()
            sharing.value = online.copy(relay = app.ultima.domain.RelayState.OFFLINE)
            waitForIdle()
            shown.value = false
            waitForIdle()
            shown.value = true
            onNodeWithText("Recovered").assertIsDisplayed()
            onNodeWithText("LAN · 12 ms · Good").assertDoesNotExist()
            val before = reads.size
            mainClock.advanceTimeBy(30000)
            assertEquals(before, reads.size)
            sharing.value = online.copy(streamRoute = "VPN", chatPing = app.ultima.domain.ChatPing("pc", 230))
            onNodeWithText("VPN · 230 ms · Fair").assertIsDisplayed()
            assertEquals("state", reads.last())
            onNode(hasSetTextAction()).assertTextContains("Keep draft")
            onNodeWithContentDescription("Send").assertIsEnabled()
            sharing.value = online.copy(chatPing = app.ultima.domain.ChatPing("another", 1000))
            onNodeWithText("1000 ms", substring = true).assertDoesNotExist()
            assertTrue(events.isEmpty())
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun switchingRemoteTabsValidatesKnownRevisionBeforeAllowingInput() =
        runDesktopComposeUiTest(width = 1250, height = 750) {
            val a = NativeChatTarget("pc", "a", "C:a", "one")
            val b = NativeChatTarget("pc", "b", "C:b", "two")
            val selected = mutableStateOf(a)
            val reads = mutableListOf<String>()
            val events = mutableListOf<TerminalsIntent>()
            val confirm = CompletableDeferred<Unit>()
            val android = AndroidClient({ _, scope, op ->
                reads += "$scope $op"
                "yes"
            }, { error("Unexpected emulator") })
            setContent {
                val chat = selected.value
                val draft = rememberChatDraft(chat)
                val page = ProjectPage(listOf(ProjectRow(chat.thread, "Conversation", "")))
                val state = TerminalsState(nativeChat = chat, chats = mapOf((chat.device to chat.project) to page))
                WorkspaceTheme {
                    androidx.compose.runtime.CompositionLocalProvider(LocalAndroidClient provides android) {
                        NativeChatScreen(state, chat, events::add, draft) { scope, query ->
                            reads += "$scope $query"
                            when (query) {
                                "models" -> "[]"
                                "state" -> """{"status":"IDLE","revision":"rev","connected":true,
                                    "approvals":[],"messages":[{"role":"ASSISTANT","text":"Message $scope"}]}"""
                                "state rev" -> { confirm.await(); "same" }
                                else -> error("Unexpected request")
                            }
                        }
                    }
                }
            }
            onNodeWithText("Message C:a").assertIsDisplayed()
            onNode(hasSetTextAction()).performTextInput("Keep this")
            assertEquals("C:a state", reads.first())
            selected.value = b
            onNodeWithText("Message C:b").assertIsDisplayed()
            val before = reads.size
            selected.value = a.copy(scope = null)
            onNodeWithText("Message C:a").assertIsDisplayed()
            onNodeWithText("Message C:b").assertDoesNotExist()
            onNodeWithText("Updating chat…").assertIsDisplayed()
            onNodeWithContentDescription("Send").assertIsNotEnabled()
            assertEquals(before, reads.size)
            selected.value = a
            onNodeWithText("Message C:a").assertIsDisplayed()
            onNodeWithText("Message C:b").assertDoesNotExist()
            onNodeWithContentDescription("Send").assertIsNotEnabled()
            confirm.complete(Unit)
            waitForIdle()
            onNodeWithContentDescription("Send").assertIsEnabled()
            assertEquals(listOf("C:a state rev"), reads.drop(before))
            onNodeWithText("Projects").performClick()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.CloseChat), events)
            selected.value = a.copy(scope = "C:new")
            onNodeWithText("Message C:new").assertIsDisplayed()
            assertTrue("C:new state" in reads)
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun remoteChatStopsAutomaticReadsWhenHostDeniesAccess() =
        runDesktopComposeUiTest(width = 1170, height = 750) {
            val chat = NativeChatTarget("pc", "app", "C:old", "thread")
            val queries = mutableListOf<String>()
            setContent {
                WorkspaceTheme {
                    NativeChatScreen(TerminalsState(nativeChat = chat), chat, {}) { _, query ->
                        queries += query
                        throw SyncFailure("Denied", accessDenied = true)
                    }
                }
            }
            mainClock.advanceTimeBy(60000)
            onNodeWithText("Reconnect").assertIsEnabled()
            assertEquals(listOf("state"), queries)
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun reconnectWaitsForTheHostAndReopensOnlyTheSameThreadWithItsDraft() =
        runDesktopComposeUiTest(width = 1170, height = 750) {
            val original = NativeChatTarget("pc", "app", "C:expired", "thread")
            val starter = app.ultima.domain.RemoteStarter("pc", "Office", password = true)
            val state = mutableStateOf(TerminalsState(nativeChat = original))
            val events = mutableListOf<TerminalsIntent>()
            var first = true
            val reads = mutableListOf<String>()
            lateinit var draft: ChatDraft
            setContent {
                val chat = checkNotNull(state.value.nativeChat)
                draft = rememberChatDraft(chat)
                WorkspaceTheme {
                    NativeChatScreen(state.value, chat, events::add, draft) { scope, query ->
                        when {
                            query == "models" -> "[]"
                            query.startsWith("state") -> {
                                reads.add(scope)
                                if (scope == original.scope && !first) throw SyncFailure("Expired")
                                first = false
                                """{"status":"IDLE","revision":"r","connected":true,"imageInput":true,"approvals":[],"messages":[]}"""
                            }
                            else -> error("Unexpected action")
                        }
                    }
                }
            }
            onNode(hasSetTextAction()).performTextInput("Keep my draft")
            runOnIdle { draft.pictures.add(DraftPicture(byteArrayOf(), androidx.compose.ui.graphics.ImageBitmap(8, 8), "")) }
            mainClock.advanceTimeBy(6000)
            onNodeWithContentDescription("Send").assertIsNotEnabled()
            onNodeWithText("Reconnect").performClick()
            onNodeWithText("Waiting for the computer…").assertIsDisplayed()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.Reconnect), events)
            state.value = state.value.copy(sharing = TerminalSharingStatus(
                relay = app.ultima.domain.RelayState.ONLINE, starters = listOf(starter)))
            onNodeWithTag("start-password").performTextInput("fixture")
            onNodeWithText("Reconnect to chat").performClick()
            waitForIdle()
            val request = assertIs<TerminalsIntent.Project>(events.last())
            assertEquals(original.device, request.device)
            assertEquals(original, request.forChat)
            assertEquals(app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.CODEX, "app", "thread"), request.request)
            assertEquals("fixture", request.password)
            state.value = state.value.copy(nativeChat = original.copy(scope = "C:new"))
            onNode(hasSetTextAction()).assertTextContains("Keep my draft")
            onNodeWithContentDescription("Attached image 1").assertIsDisplayed()
            onNodeWithText("Reconnect").assertDoesNotExist()
            onNodeWithContentDescription("Send").assertIsEnabled()
            assertEquals("C:new", reads.last())
            assertEquals(2, events.size)
            state.value = state.value.copy(nativeChat = original.copy(scope = "C:other", thread = "other"))
            onNodeWithText("Keep my draft").assertDoesNotExist()
            onNodeWithContentDescription("Attached image 1").assertDoesNotExist()
            onNodeWithText("Ask Codex…").assertIsDisplayed()
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun reconnectCanBeCancelledAndReusesAnUnlockedHostOnlyOnRequest() =
        runDesktopComposeUiTest(width = 1170, height = 750) {
            val chat = NativeChatTarget("pc", "app", "C:expired", "thread")
            val state = mutableStateOf(TerminalsState(nativeChat = chat))
            val events = mutableListOf<TerminalsIntent>()
            setContent {
                WorkspaceTheme {
                    NativeChatScreen(state.value, chat, events::add) { _, _ -> throw SyncFailure("Expired") }
                }
            }
            mainClock.advanceTimeBy(3000)
            onNodeWithText("Reconnect").performClick()
            onNodeWithText("Cancel").performClick()
            onNodeWithText("Reconnect").assertIsEnabled()
            val pc = app.ultima.domain.RemoteStarter("pc", "Office", password = true, remembered = true)
            state.value = state.value.copy(sharing = TerminalSharingStatus(
                relay = app.ultima.domain.RelayState.ONLINE, starters = listOf(pc)))
            waitForIdle()
            assertEquals(listOf<TerminalsIntent>(TerminalsIntent.Reconnect), events)
            onNodeWithText("Reconnect").performClick()
            waitForIdle()
            onNodeWithTag("start-password").assertDoesNotExist()
            val request = assertIs<TerminalsIntent.Project>(events.last())
            assertEquals(chat, request.forChat)
            assertEquals("", request.password)
            assertEquals("thread", request.request.argument)
            assertEquals(2, events.size)
            state.value = state.value.copy(error = "Remote starts disabled")
            onNodeWithText("Remote starts disabled").assertIsDisplayed()
            onNodeWithText("Reconnect").assertIsEnabled()
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun remoteChatRequestsProjectAccessOnlyOnOpen() = runDesktopComposeUiTest(width = 1230, height = 750) {
        val target = NativeChatTarget("mac", "project", "C:chat", "thread")
        val state = mutableStateOf(TerminalsState(nativeChat = target))
        val id = "00000000-0000-0000-0000-000000000001"
        val requests = mutableListOf<TerminalsIntent>()
        setContent {
            WorkspaceTheme {
                NativeChatScreen(state.value, target, { requests.add(it) }) { scope, query ->
                    when (query) {
                        "list" -> {
                            assertEquals("P:grant", scope)
                            "$id\t10\t1\t$id\tRemote.pdf"
                        }
                        "models" -> "[]"
                        "state" -> """{"status":"IDLE","revision":"rev","connected":true,"approvals":[],"messages":[]}"""
                        else -> "same"
                    }
                }
            }
        }
        onNodeWithText("What should we work on?").assertIsDisplayed()
        assertTrue(requests.isEmpty())
        onAllNodesWithText("Results").onLast().performClick()
        val request = assertIs<TerminalsIntent.Project>(requests.single())
        assertEquals(target, request.forChat)
        assertEquals(app.ultima.domain.ProjectRequest(app.ultima.domain.ProjectOp.RESULTS, target.project), request.request)
        state.value = state.value.copy(chatResultsScope = "P:grant")
        onNodeWithText("Remote.pdf").assertIsDisplayed()
        mainClock.advanceTimeBy(4900)
        assertEquals(1, requests.size)
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatShowsRealPermissionsActivityAndFormattedMessages() = runDesktopComposeUiTest(width = 1440, height = 890) {
        val target = NativeChatTarget(null, "app", "C:test", "1")
        val now = java.time.Instant.now().epochSecond
        val yesterday = java.time.ZonedDateTime.now().minusDays(1).toEpochSecond()
        val actions = mutableListOf<TerminalsIntent>()
        val state = TerminalsState(
            chatPins = setOf(null to "1", null to "3"),
            projects = mapOf(null to ProjectPage(listOf(ProjectRow("app", "AiMusic", "main")))),
            chats = mapOf((null to "app") to ProjectPage(listOf(ProjectRow("1", "Home screen", ""),
                ProjectRow("2", "Build for Pixel 9", now.toString()), ProjectRow("3", "Album covers", ""),
                ProjectRow("4", "Import playlists", now.toString()), ProjectRow("5", "Sync library", yesterday.toString()))))
        )
        val id = "00000000-0000-0000-0000-000000000001"
        fun preview(name: String): String {
            val file = Path.of("../../../docs/design/$name.png")
            val bytes = if (Files.isRegularFile(file)) Files.readAllBytes(file) else
                checkNotNull(DesktopControllerTest::class.java.getResourceAsStream("/ultima.png")).use { it.readBytes() }
            return java.util.Base64.getEncoder().encodeToString(bytes)
        }
        val picture = "$id\\t100\\t1\\t$id\\tHome.png"
        val other = id.dropLast(1) + "2"
        val second = "$other\\t100\\t1\\t$other\\tDark.png"
        val response = """{"model":"gpt-5.4","effort":"medium","status":"RUNNING","active":"turn","revision":"rev","connected":true,
            "approvalPolicy":"on-request","sandbox":"workspaceWrite","activity":"Running a command",
            "approvals":[],"messages":[{"role":"USER","at":$now,"text":"Show the latest Home screen in both themes on Pixel 9."},
            {"role":"ASSISTANT","at":$now,"text":"**Home screen** captured on `Pixel 9`.",
             "edits":[{"file":"Player.kt","added":20,"removed":10},{"file":"Home.kt","added":8,"removed":2}],
             "pictures":["$picture","$second"]}]}"""
        val root = preferencesFolder.root.toPath()
        val preferences = DesktopWorkspaces(root.resolve("selected-workspace"), root)
        setContent {
            DesktopAppearance(preferences, Appearance()) {
                NativeChatScreen(state, target, { actions.add(it) }) { scope, query ->
                    assertEquals(if (query == "list") "P:app" else target.scope, scope)
                    when (query) {
                        "list" -> (picture + "\n" + second).replace("\\t", "\t")
                        "models" -> """[{"id":"gpt-5.4","name":"GPT-5.4","efforts":["medium"]}]"""
                        "state" -> response
                        "image-thumb $id 0" -> preview("apple-mobile")
                        "image-thumb $other 0" -> preview("terminals-mobile")
                        else -> awaitCancellation()
                    }
                }
            }
        }
        onNodeWithText("Permissions · On request · Workspace write").assertIsDisplayed()
        onNodeWithText("Codex · Running a command").assertIsDisplayed()
        onNodeWithText("Home screen captured on Pixel 9.", substring = true).assertExists()
        onNodeWithText("2 images").assertIsDisplayed()
        onNodeWithText("GPT-5.4").assertIsDisplayed()
        onNodeWithText("Medium").assertIsDisplayed()
        onNodeWithText("Pinned").assertIsDisplayed()
        onNodeWithText("Yesterday").assertIsDisplayed()
        waitUntil(timeoutMillis = 3000) {
            listOf("Home.png", "Dark.png").all { onAllNodesWithContentDescription(it).fetchSemanticsNodes().isNotEmpty() }
        }
        val home = onNodeWithContentDescription("Home.png").fetchSemanticsNode().boundsInRoot
        val dark = onNodeWithContentDescription("Dark.png").fetchSemanticsNode().boundsInRoot
        assertTrue(home.right < dark.left && home.top == dark.top)
        onNodeWithText("Dark theme").assertExists()
        java.io.File("build/reports/native-chat.png").apply {
            parentFile.mkdirs()
            writeBytes(org.jetbrains.skia.Image.makeFromBitmap(onRoot().captureToImage().asSkiaBitmap()).encodeToData()!!.bytes)
        }
        onNodeWithText("+28", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithContentDescription("Pin Import playlists").performClick()
        assertEquals(TerminalsIntent.PinChat(null, "app", "4", true), actions.single())
        onNodeWithText("Changed 2 files").performClick()
        onNodeWithText("Player.kt").assertIsDisplayed()
        onNodeWithText("Dark theme").performClick()
        onNodeWithText("Light theme").assertExists()
        waitUntil(timeoutMillis = 3000) { preferences.appearanceSettings().workspace == ThemeMode.DARK }
    }

    @Test
    fun publishingPromptOnlyAcceptsTheLiveSessionAndAnUltimaHelper() {
        val id = java.util.UUID.randomUUID().toString()
        assertContains(publishInstructions("ultima-apps-123 $id", id), "/tmp/ultima-apps-123/ultima publish-session $id")
        assertFails { publishInstructions("ultima-apps-123 other", id) }
        assertFails { publishInstructions("ultima-apps-123/other $id", id) }
        assertFails { publishInstructions("ultima-apps-123\nrun $id", id) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun switchingFourTabsKeepsEachResultsCountUntilItsOwnRefreshCompletes() =
        runDesktopComposeUiTest(width = 360, height = 100) {
            val tab = mutableStateOf(1)
            val counts = androidx.compose.runtime.mutableStateMapOf<Int, Int>()
            val refresh = CompletableDeferred<String>()
            setContent {
                val id = tab.value
                WorkspaceTheme {
                    androidx.compose.runtime.key(id) {
                        ResultsButton(null, null, null, sessionId = "tab-$id", lastCount = counts[id],
                            onCount = { count -> if (count != null) counts[id] = count }) {
                            if (id == 1 && counts.containsKey(id)) refresh.await()
                            else (1..id).joinToString("\n") { index ->
                                val token = "00000000-0000-0000-0000-" + index.toString().padStart(12, '0')
                                "$token\t1\t1\t$token\tfile-$index.pdf"
                            }
                        }
                    }
                }
            }
            for (id in 1..4) {
                tab.value = id
                onNodeWithText("Results · $id").assertIsDisplayed()
            }
            tab.value = 1
            onNodeWithText("Results · 1").assertIsDisplayed()
            refresh.complete("")
            waitUntil(timeoutMillis = 3000) { counts[1] == 0 }
            onNodeWithText("Results").assertIsDisplayed()
            assertEquals(4, counts[4])
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun remoteShortMessageIsConfirmedAfterReconnectWithoutSendingTwice() =
        runDesktopComposeUiTest(width = 1170, height = 750) {
            val original = NativeChatTarget("pc", "app", "C:old", "thread")
            val target = mutableStateOf(original)
            val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
            val checks = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
            lateinit var draft: ChatDraft
            setContent {
                val chat = target.value
                draft = rememberChatDraft(chat)
                WorkspaceTheme {
                    NativeChatScreen(TerminalsState(nativeChat = chat), chat, {}, draft) { grant, query ->
                        when {
                            query == "models" -> "[]"
                            query.startsWith("state") -> {
                                if (sent.isNotEmpty() && grant == original.scope) throw SyncFailure("Offline")
                                """{"status":"IDLE","revision":"r","connected":true,"approvals":[],"messages":[]}"""
                            }
                            query.startsWith("receipt ") -> {
                                checks += grant to query.substringAfter(' ')
                                if (grant == original.scope) throw SyncFailure("Reply lost")
                                "ok"
                            }
                            else -> {
                                sent += query
                                throw SyncFailure("Reply lost")
                            }
                        }
                    }
                }
            }
            onNode(hasSetTextAction()).performTextInput("Check this")
            onNodeWithContentDescription("Send").performClick()
            waitUntil(timeoutMillis = 3000) { sent.isNotEmpty() && !draft.busy.value }
            mainClock.advanceTimeBy(6000)
            onNodeWithText("Reconnect").assertExists()
            assertEquals("Check this", draft.text.value)
            target.value = original.copy(scope = "C:new")
            waitForIdle()
            assertEquals("", draft.text.value)
            val parts = sent.single().split(' ')
            assertEquals("last", parts.first())
            assertEquals("0", parts[2])
            assertEquals("C:new" to parts[1], checks.last())
            onNodeWithText("Dismiss").assertDoesNotExist()
        }

    @Test
    fun screenshotRetriesOnlyStagingAndChecksReceiptAfterLostConfirmation() = runBlocking {
        val action = buildJsonObject {
            put("op", "send")
            put("images", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("A".repeat(10000)))))
        }
        val queries = mutableListOf<String>()
        sendChatAction(action) { query ->
            queries += query
            when (query.substringBefore(' ')) {
                "part" -> if (queries.size == 1) throw SyncFailure("Busy") else "next"
                "last" -> throw SyncFailure("Reply lost")
                "receipt" -> "ok"
                else -> error("Unexpected query")
            }
        }
        assertEquals(listOf("part", "part", "last", "receipt"), queries.map { it.substringBefore(' ') })
        assertEquals(queries[0], queries[1])
        assertTrue(queries[2].length <= 960)
        assertEquals("receipt " + queries[2].split(' ')[1], queries[3])

        queries.clear()
        assertFailsWith<SyncFailure> {
            sendChatAction(action) { query ->
                queries += query
                when (query.substringBefore(' ')) {
                    "part" -> "next"
                    "last" -> throw SyncFailure("Reply lost")
                    "receipt" -> "unknown"
                    else -> error("Unexpected query")
                }
            }
        }
        assertEquals(listOf("part", "last", "receipt"), queries.map { it.substringBefore(' ') })
    }

    @Test
    fun chatImageFragmentsReassembleWithUtf8AndOnlyOneFinalAction() = runBlocking {
        val action = buildJsonObject {
            put("op", "send")
            put("text", "Проверь скриншоты")
            put("images", kotlinx.serialization.json.JsonArray(List(4) {
                kotlinx.serialization.json.JsonPrimitive("A".repeat(512 * 1024))
            }))
        }
        val payload = StringBuilder()
        var id: String? = null
        var done = false
        sendChatAction(action) { query ->
            assertFalse(done)
            val (kind, token, offset, part) = query.split(' ')
            if (id == null) id = token
            assertEquals(id, token)
            assertEquals(payload.length, offset.toInt())
            assertTrue(part.length in 1..240_000)
            payload.append(part)
            done = kind == "last"
            if (done) "ok" else "next"
        }
        assertTrue(done)
        assertTrue(payload.length <= 4 * 1024 * 1024)
        assertEquals(action.toString(), java.util.Base64.getDecoder().decode(payload.toString()).decodeToString())
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun queuedMessageFinishesInOriginalChatAfterSwitchingProjects() =
        runDesktopComposeUiTest(width = 1120, height = 800) {
            val first = NativeChatTarget(null, "music", "C:first", "one")
            val second = NativeChatTarget(null, "video", "C:second", "two")
            val selected = mutableStateOf<NativeChatTarget?>(first)
            val started = CompletableDeferred<String>()
            val release = CompletableDeferred<Unit>()
            val deliveries = java.util.concurrent.ConcurrentLinkedQueue<String>()
            lateinit var draft: ChatDraft
            setContent {
                val chat = selected.value
                draft = rememberChatDraft(chat)
                if (chat != null) WorkspaceTheme {
                    NativeChatScreen(TerminalsState(nativeChat = chat), chat, {}, draft) { scope, query ->
                        when {
                            query == "models" -> "[]"
                            query == "list" -> ""
                            query.startsWith("state") -> """{"revision":"r","status":"RUNNING","active":"t","queueLimit":5,
                                "connected":true,"approvals":[],"messages":[]}"""
                            else -> {
                                started.complete(query)
                                release.await()
                                deliveries.add(scope)
                                "ok"
                            }
                        }
                    }
                }
            }
            onNode(hasSetTextAction()).performTextInput("Later")
            onNodeWithText("Queue · Tab").performClick()
            waitUntil(timeoutMillis = 5000) { started.isCompleted }
            assertTrue(runBlocking { started.await() }.contains("\"queue\""))
            val original = runOnIdle { draft }
            runOnIdle { selected.value = null }
            waitForIdle()
            runOnIdle { selected.value = second }
            onNode(hasSetTextAction()).performTextInput("Other draft")
            release.complete(Unit)
            waitUntil(timeoutMillis = 5000) { !original.busy.value }
            runOnIdle {
                assertEquals(listOf(first.scope), deliveries.toList())
                assertEquals("Other draft", draft.text.value)
                selected.value = first
            }
            runOnIdle {
                assertTrue(draft === original)
                assertEquals("", draft.text.value)
                assertEquals(null, draft.failure.value)
            }
        }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun busyChatQueuesOnTabAndSteersOnEnter() = runDesktopComposeUiTest(width = 650, height = 330) {
        val sent = mutableListOf<String>()
        setContent {
            WorkspaceTheme {
                Composer(emptyList(), null, null, "active", true, { message, done ->
                    assertEquals("active", message["turn"]!!.jsonPrimitive.content)
                    sent.add(message["op"]!!.jsonPrimitive.content + ":" + message["text"]!!.jsonPrimitive.content)
                    done()
                }, imagesSupported = true, queueLimit = 5)
            }
        }
        val field = onNode(hasSetTextAction())
        field.performClick()
        field.performTextInput("Later")
        field.performKeyInput { pressKey(Key.Tab) }
        field.performTextInput("Now")
        field.performKeyInput { pressKey(Key.Enter) }
        field.performTextInput("After")
        onNodeWithText("Queue · Tab").performClick()
        runOnIdle { assertEquals(listOf("queue:Later", "steer:Now", "queue:After"), sent) }
    }

    @OptIn(ExperimentalTestApi::class)
    @org.junit.Test(timeout = 30000)
    fun nativeChatAttachesFilesAndClipboardSnapshotsAndClearsOnlyOnConfirmation() =
        runDesktopComposeUiTest(width = 650, height = 330) {
            val clipboard = Clipboard("chat")
            val image = BufferedImage(126, 91, BufferedImage.TYPE_INT_ARGB)
            image.setRGB(1, 1, 0xff3399aa.toInt())
            clipboard.setContents(object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
                override fun getTransferData(flavor: DataFlavor) = image
            }, null)
            val file = Files.createTempFile("chat-shot", ".png")
            try {
                ImageIO.write(image, "png", file.toFile())
                var sent: kotlinx.serialization.json.JsonObject? = null
                var confirm: (() -> Unit)? = null
                setContent {
                    WorkspaceTheme {
                        Composer(emptyList(), null, null, null, true, { message, done ->
                            sent = message
                            confirm = done
                        }, true, clipboard) { file }
                    }
                }
                fun attached(count: Int) = waitUntil(timeoutMillis = 5000) {
                    onAllNodesWithContentDescription("Attached image $count").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithText("Ask Codex…").performClick()
                for (key in listOf(Key.CtrlLeft, Key.MetaLeft)) {
                    onNode(hasSetTextAction()).assertIsFocused()
                    onRoot().performKeyInput {
                        keyDown(key)
                        pressKey(Key.V)
                        keyUp(key)
                    }
                    attached(1)
                    onNodeWithContentDescription("Send").assertIsEnabled()
                    onNodeWithContentDescription("Remove image 1").performClick()
                    onNodeWithContentDescription("Send").assertIsNotEnabled()
                }
                onNodeWithContentDescription("Add attachment or text").performClick()
                onNodeWithText("Attach image…").performClick()
                attached(1)
                onNodeWithContentDescription("Add attachment or text").performClick()
                onNodeWithText("Paste image").performClick()
                attached(2)
                clipboard.setContents(StringSelection("no image"), null)
                image.setRGB(1, 1, 0)
                onNode(hasSetTextAction()).performTextInput("Check")
                onNodeWithContentDescription("Send").performClick()
                onNodeWithContentDescription("Attached image 2").assertIsDisplayed()
                val action = assertNotNull(sent)
                assertEquals("Check", action["text"]?.jsonPrimitive?.content)
                val images = action.getValue("images").jsonArray
                assertEquals(2, images.size)
                for (item in images) {
                    val bytes = java.util.Base64.getDecoder().decode(item.jsonPrimitive.content)
                    assertEquals(0xff3399aa.toInt(), ImageIO.read(bytes.inputStream()).getRGB(1, 1))
                }
                runOnIdle { assertNotNull(confirm).invoke() }
                onNodeWithContentDescription("Attached image 1").assertDoesNotExist()
                onNodeWithContentDescription("Send").assertIsNotEnabled()
            } finally { Files.deleteIfExists(file) }
        }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun filesPasteConfirmsTheSnapshotAndRechecksTheRecipient() = runDesktopComposeUiTest(width = 1120, height = 800) {
        val clipboard = Clipboard("test")
        val image = BufferedImage(32, 12, BufferedImage.TYPE_INT_ARGB)
        val pixel = 0x7f3399aa
        image.setRGB(1, 1, pixel)
        clipboard.setContents(object : Transferable {
            override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor
            override fun getTransferData(flavor: DataFlavor) = image
        }, null)
        val peers = listOf(PairedDevice("mac", "Mac", false), PairedDevice("pc", "PC", false))
        val status = TerminalSharingStatus(devices = peers, filePeers = setOf("mac", "pc"))
        val sharing = mutableStateOf(status)
        val locations = FileLocations().apply { visit(FileLocation("mac", "Mac")) }
        val queued = CompletableDeferred<Pair<FileIntent.Queue, Int>>()
        val finished = CompletableDeferred<Unit>()
        val base = Session(Path.of("workspace"), mutableListOf())
        base.terminalState.value = TerminalsState(sharing = status)
        val session = object : WorkspaceSession by base {
            override suspend fun handleFiles(intent: FileIntent) {
                val job = assertIs<FileIntent.Queue>(intent)
                queued.complete(job to ImageIO.read(Path.of(job.source).toFile()).getRGB(1, 1))
            }
        }
        setContent {
            WorkspaceTheme {
                FilesWorkspace(session, locations, sharing.value, base.serverState.value.status,
                    { finished.complete(Unit) }, null) { pasteTransferImage(clipboard) }
            }
        }
        fun awaitImage() = waitUntil(timeoutMillis = 5000) { onAllNodesWithText("Send image").fetchSemanticsNodes().isNotEmpty() }
        onRoot().performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.V)
            keyUp(Key.CtrlLeft)
        }
        awaitImage()
        onNodeWithText("Send image").assertIsEnabled()
        onNodeWithText("Cancel").performClick()
        assertFalse(queued.isCompleted)
        onRoot().performKeyInput {
            keyDown(Key.MetaLeft)
            pressKey(Key.V)
            keyUp(Key.MetaLeft)
        }
        awaitImage()
        onNodeWithText("Cancel").performClick()
        assertFalse(queued.isCompleted)
        onNodeWithText("Paste image", substring = true).performClick()
        awaitImage()
        sharing.value = status.copy(filePeers = setOf("pc"))
        onNodeWithText("Send image").assertIsNotEnabled()
        onNodeWithText("PC · pc").performClick()
        clipboard.setContents(StringSelection("no image"), null)
        image.setRGB(1, 1, 0)
        onNodeWithText("Send image").performClick()
        waitUntil(timeoutMillis = 5000) { finished.isCompleted }
        val (job, received) = runBlocking { queued.await() }
        assertEquals("pc", job.recipient)
        assertEquals(pixel, received)
        assertTrue(job.source.endsWith(".png"))
        assertFalse(Files.exists(Path.of(job.source).parent))
        runBlocking { assertFailsWith<SyncFailure> { pasteTransferImage(clipboard) } }
    }

    @Test
    fun failedTransferDoesNotLeaveAPastedFile() = runBlocking {
        lateinit var temp: Path
        assertFailsWith<SyncFailure> {
            withTransferSource("test.png", { Files.write(it.resolve("test.png"), byteArrayOf(1)) }) {
                temp = it
                throw SyncFailure("Disconnected")
            }
        }
        assertFalse(Files.exists(temp.parent))
    }

    @Test
    fun resultFiltersSeparateMarkdownFromTextAndKeepUnpreviewableImages() {
        val files = listOf("capture.PNG", "figure.webp", "log.txt", "trace.LOG", "report.Md", "notes.markdown",
            "report.PdF", "image.png.zip", "README").map { PublishedFile(it, 1, 0, "", it) }
        fun names(filter: ResultFilter) = files.filter(filter::matches).map { it.name }
        assertEquals(files.map { it.name }, names(ResultFilter.ALL))
        assertEquals(listOf("capture.PNG", "figure.webp"), names(ResultFilter.IMAGES))
        assertTrue(files.first().image)
        assertFalse(files[1].image)
        assertEquals(listOf("log.txt", "trace.LOG"), names(ResultFilter.TEXT))
        assertEquals(listOf("report.Md", "notes.markdown"), names(ResultFilter.MARKDOWN))
        assertEquals(listOf("report.PdF"), names(ResultFilter.PDF))
        assertEquals(listOf("image.png.zip", "README"), names(ResultFilter.OTHERS))
    }

    @Test
    fun localMirrorReadsTheCurrentScreenAndDoesNotCompeteWithTheViewer() = runBlocking {
        var resized = false
        var typed = ""
        val io = object : app.ultima.domain.TerminalIo {
            override val output = kotlinx.coroutines.flow.flowOf("old grid".encodeToByteArray())
            override fun screenThenOutput(maxBytes: Int) = kotlinx.coroutines.flow.flowOf("163 x 51".encodeToByteArray())
            override fun input(bytes: ByteArray) { typed = bytes.decodeToString() }
            override fun resize(cols: Int, rows: Int) { resized = true }
        }
        val mirror = LocalTerminalView(io, true)
        assertEquals("163 x 51", mirror.output.first().decodeToString())
        mirror.resize(120, 30)
        assertFalse(resized)
        mirror.input("echo".encodeToByteArray())
        assertEquals("echo", typed)
        LocalTerminalView(io, false).resize(120, 30)
        assertTrue(resized)
    }

    @Test
    fun pdfPreviewHandsTheViewerOnlyACompletedPrivateCopy() = runBlocking {
        val content = "%PDF-1.7\n".encodeToByteArray() + ByteArray(196608)
        val file = PublishedFile("test", content.size, 0, "", "Мой отчёт.PDF")
        val fetch: suspend (String) -> String = { query ->
            val start = query.substringAfterLast(' ').toInt()
            java.util.Base64.getEncoder().encodeToString(content.copyOfRange(start, minOf(start + 196608, content.size)))
        }
        var opened: Path? = null
        var message = ""
        val progress = mutableListOf<Float>()
        previewPdf(file, fetch, { message = it }, progress::add) { opened = it }
        val copy = assertNotNull(opened)
        try {
            assertEquals(file.name, copy.fileName.toString())
            assertTrue(copy.parent.fileName.toString().startsWith("ultima-preview-"))
            assertContentEquals(content, Files.readAllBytes(copy))
            assertEquals(2, progress.size)
            assertEquals(1f, progress.last())
            assertContains(message, "temporary copy")
        } finally {
            Files.deleteIfExists(copy)
            Files.deleteIfExists(copy.parent)
        }
        previewPdf(file, fetch, { message = it }, {}) { opened = it; error("No handler") }
        assertContains(message, "default PDF viewer")
        assertFalse(Files.exists(assertNotNull(opened).parent))
    }

    @Test
    fun pdfPreviewRejectsDisguisedFilesAndHonorsCancellation() = runBlocking {
        val file = PublishedFile("test", 5, 0, "", "notes.pdf")
        val valid = java.util.Base64.getEncoder().encodeToString("%PDF-".encodeToByteArray())
        var opened = false
        for (invalid in listOf(file.copy(name = "notes.pdf.sh"), file.copy(name = "../notes.pdf"), file.copy(size = -1))) {
            previewPdf(invalid, { valid }, {}, {}) { opened = true }
        }
        previewPdf(file, { "SGVsbG8=" }, {}, {}) { opened = true }
        previewPdf(file.copy(size = 6), { valid }, {}, {}) { opened = true }
        val cancelled = launch {
            previewPdf(file, { valid }, {}, { cancel() }) { opened = true }
        }
        cancelled.join()
        assertTrue(cancelled.isCancelled)
        assertFalse(opened)
    }

    @Test
    fun resultDownloadsValidateNamesChunksAndKeepBothCopies() = runBlocking {
        val folder = Files.createTempDirectory("results-test")
        try {
            val id = java.util.UUID.randomUUID().toString()
            val row = "$id\t4\t1234\t$id\t"
            for (bad in listOf("../private", ".secret", "/outside", "a\\b", "a\tb"))
                assertFails { PublishedFile.parse(row + bad) }
            val file = PublishedFile.parse(row + "test.png").single()
            assertFails { file.save(folder) { "AQ==" } }
            assertFalse(Files.exists(folder.resolve(file.name)))
            repeat(2) { file.save(folder) { "AQIDBA==" } }
            assertContentEquals(byteArrayOf(1, 2, 3, 4), Files.readAllBytes(folder.resolve("1-test.png")))
            val large = file.copy(name = "large.png", size = 196609)
            val chunks = mutableListOf<Int>()
            val fetch: suspend (String) -> String = { query ->
                java.util.Base64.getEncoder().encodeToString(ByteArray(if (query.endsWith(" 0")) 196608 else 1))
            }
            val download = launch {
                large.save(folder, fetch) { bytes ->
                    chunks.add(bytes)
                    cancel()
                }
            }
            download.join()
            assertTrue(download.isCancelled)
            assertEquals(listOf(196608), chunks)
            assertEquals(2L, Files.list(folder).use { it.count() })
            chunks.clear()
            large.save(folder, fetch) { chunks.add(it) }
            assertEquals(listOf(196608, 1), chunks)
            assertEquals(196609L, Files.size(folder.resolve("large.png")))
        } finally { folder.toFile().deleteRecursively() }
    }

    private class Selection(private val directory: Path) : WorkspaceSelection {
        val selected = mutableListOf<Path>()

        override fun initial() = directory

        override fun select(directory: Path): Boolean {
            selected.add(directory)
            return true
        }
    }

    private class Session(
        override val directory: Path,
        private val events: MutableList<String>,
        override val initiallyLocked: Boolean = false,
        private val fail: Boolean = false,
        private val failRelease: Boolean = false,
    ) : WorkspaceSession {
        override val boardState = MutableStateFlow(TaskBoardState())
        override val activityState = MutableStateFlow(ActivityState())
        override val serverState = MutableStateFlow(ServerState())
        override val fileState = MutableStateFlow(FileTransferView())
        override val inboxState = MutableStateFlow(InboxState())
        override val focusState = MutableStateFlow(FocusState())
        override val terminalState = MutableStateFlow(TerminalsState())
        val started = CompletableDeferred<Unit>()
        val intentStarted = CompletableDeferred<Unit>()
        val fileHandled = CompletableDeferred<Unit>()
        val closed = CompletableDeferred<Unit>()
        private val name
            get() = directory.fileName.toString()

        override suspend fun run(onUnlocked: () -> Unit) {
            events += "$name:start"
            started.complete(Unit)
            try {
                if (fail) error("simulated service failure")
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    yield()
                    events += "$name:worker-stop"
                    if (failRelease) error("simulated release failure")
                }
            }
        }

        override suspend fun handleBoard(intent: BoardIntent) {
            intentStarted.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                events += "$name:intent-stop"
            }
        }

        override suspend fun handleActivity(intent: ActivityIntent) = Unit

        override suspend fun handleServer(intent: ServerIntent) = Unit

        override suspend fun handleFocus(intent: FocusIntent) = Unit

        override suspend fun handleTerminals(intent: TerminalsIntent) = Unit

        override fun terminalIo(id: String) = null

        override fun remoteTerminalIo(remote: app.ultima.domain.RemoteTerminal) =
            error("unused")

        override fun emulatorSource(id: String) =
            EmulatorSource(kotlinx.coroutines.flow.emptyFlow(), kotlinx.coroutines.flow.emptyFlow()) {}

        override suspend fun handleInbox(intent: InboxIntent) = Unit

        override suspend fun handleFiles(intent: FileIntent) {
            events += "$name:file"
            fileHandled.complete(Unit)
        }

        override suspend fun logout() {
            events += "$name:logout"
        }

        override fun close() {
            events += "$name:close"
            closed.complete(Unit)
        }
    }

    @Test
    fun remoteWorkContinuesWhenTheDesktopStopsDispatchingEvents() = runBlocking {
        val base = Session(Path.of("locked-desktop"), mutableListOf())
        val packet = CompletableDeferred<Unit>()
        val received = CountDownLatch(1)
        val session = object : WorkspaceSession by base {
            override suspend fun run(onUnlocked: () -> Unit) {
                base.started.complete(Unit)
                packet.await()
                received.countDown()
                awaitCancellation()
            }
        }
        val controller = DesktopController(Selection(base.directory), WorkspaceSessionFactory { session })
        val job = launch { controller.run() }
        try {
            withTimeout(5_000) { base.started.await() }
            packet.complete(Unit)
            // Block only the controller's event loop, as when a window server stops responding.
            assertTrue(received.await(2, TimeUnit.SECONDS), "Remote work waited for the UI thread")
        } finally {
            job.cancelAndJoin()
        }
        assertTrue(base.closed.isCompleted)
    }

    @Test
    fun switchJoinsWorkersAndInFlightIntentsBeforeOpeningNextDirectory() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val first = Session(Path.of("first"), events)
            val second = Session(Path.of("second"), events)
            val selection = Selection(first.directory)
            val controller =
                DesktopController(
                    selection,
                    WorkspaceSessionFactory {
                        events += "${it.fileName}:open"
                        if (it == first.directory) first else second
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                first.started.await()
                controller.sendBoard(BoardIntent.Reload)
                first.intentStarted.await()
                controller.request(WorkspaceAction.Open(second.directory))
                second.started.await()
                assertTrue(events.indexOf("first:worker-stop") < events.indexOf("first:close"))
                assertTrue(events.indexOf("first:intent-stop") < events.indexOf("first:close"))
                assertTrue(events.indexOf("first:close") < events.indexOf("second:open"))
                assertEquals(listOf(second.directory), selection.selected)
                controller.sendFiles(first.directory, FileIntent.Refresh)
                controller.sendFiles(second.directory, FileIntent.Refresh)
                second.fileHandled.await()
            } finally {
                job.cancelAndJoin()
            }
            assertTrue(second.closed.isCompleted)
            assertEquals(1, events.count { it == "second:file" })
        }
    }

    @Test
    fun logoutWaitsForWorkersThenReopensLockedWorkspace() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val first = Session(Path.of("account"), events)
            val locked = Session(first.directory, events, initiallyLocked = true)
            var opens = 0
            val controller =
                DesktopController(
                    Selection(first.directory),
                    WorkspaceSessionFactory {
                        if (opens++ == 0) first else locked
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                first.started.await()
                controller.request(WorkspaceAction.Logout)
                locked.started.await()
                val state = controller.state.first { it.session === locked }
                assertTrue(state.locked)
                assertTrue(events.indexOf("account:worker-stop") < events.indexOf("account:logout"))
                assertTrue(events.indexOf("account:logout") < events.indexOf("account:close"))
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun failedWorkerReleasesDirectoryBeforeWaitingForRetry() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val failed = Session(Path.of("failed"), events, fail = true)
            val recovered = Session(failed.directory, events)
            var opens = 0
            val controller =
                DesktopController(
                    Selection(failed.directory),
                    WorkspaceSessionFactory {
                        if (opens++ == 0) failed else recovered
                    },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            try {
                failed.closed.await()
                assertNull(controller.state.value.session)
                assertNotNull(controller.state.value.error)
                controller.request(WorkspaceAction.Retry)
                recovered.started.await()
                assertNull(controller.state.value.error)
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test
    fun gracefulShutdownWaitsForWorkerAndResourceRelease() = runBlocking {
        withTimeout(5000) {
            val events = mutableListOf<String>()
            val session = Session(Path.of("closing"), events)
            val controller =
                DesktopController(
                    Selection(session.directory),
                    WorkspaceSessionFactory { session },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            session.started.await()
            controller.shutdown()
            job.join()
            assertEquals(listOf("closing:start", "closing:worker-stop", "closing:close"), events)
            assertNull(controller.state.value.session)
        }
    }

    @Test
    fun cleanupFailureDoesNotLoseTheCloseAction() = runBlocking {
        withTimeout(5000) {
            val session = Session(Path.of("failed-close"), mutableListOf(), failRelease = true)
            val controller =
                DesktopController(
                    Selection(session.directory),
                    WorkspaceSessionFactory { session },
                    Dispatchers.Unconfined,
                )
            val job = launch { controller.run() }
            session.started.await()
            controller.shutdown()
            job.join()
            assertTrue(session.closed.isCompleted)
            assertNotNull(controller.state.value.error)
            Unit
        }
    }

    @Test
    fun graphicalLoginWaitsForTheBootHostToReleaseItsLock() = runBlocking {
        val directory = Files.createTempDirectory("ultima-handoff-")
        try {
            val boot = DesktopResources.open(directory)
            val desktop = async(start = CoroutineStart.UNDISPATCHED) {
                openAfterBootTerminal(directory, marker = directory)
            }
            try {
                assertFalse(desktop.isCompleted)
                assertFailsWith<WorkspaceAlreadyOpen> { openAfterBootTerminal(directory, marker = null) }
            } finally {
                boot.close()
            }
            withTimeout(3_000) { desktop.await() }.close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    @Test
    fun realSessionFactoryRejectsDuplicateOpenAndReleasesTheDirectory() = runBlocking {
        val directory = Files.createTempDirectory("ultima-session-test-")
        val factory = DesktopSessionFactory()
        try {
            val first = factory.open(directory)
            try {
                assertFailsWith<WorkspaceAlreadyOpen> { factory.open(directory) }
            } finally {
                first.close()
            }
            factory.open(directory).close()
        } finally {
            directory.toFile().deleteRecursively()
        }
    }
}
