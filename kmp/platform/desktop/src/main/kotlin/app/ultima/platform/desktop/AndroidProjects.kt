package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.*
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Local Gradle wrapper, project-scoped jobs and host-validated AVD targets. No command lines on the wire. */
internal class AndroidProjects(
    private val workspace: Path,
    private val adb: AdbScreenHost?,
    private val results: DesktopResults,
    private val resolve: (String) -> Path,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private class Build(val avd: String) {
        @Volatile var step = "Preparing…"
        @Volatile var failed = false
        lateinit var job: Job
    }
    private val builds = mutableMapOf<String, Build>()

    suspend fun close() = scope.coroutineContext.job.cancelAndJoin()

    private fun Path.regular() = Files.isRegularFile(this, NOFOLLOW_LINKS) && toRealPath() == this

    // Inspect bounded, conventional Gradle source trees. Never evaluate build logic to show a button.
    internal fun modules(root: Path): Map<String, Path> {
        if (!root.resolve("gradlew").regular()) return emptyMap()
        val found = linkedMapOf<String, Path>()
        var remaining = 128
        fun visit(folder: Path, task: String, depth: Int) {
            if (--remaining < 0 || found.size >= 24 || task.length > 110) return
            val script = listOf("build.gradle.kts", "build.gradle").map(folder::resolve).firstOrNull { it.regular() }
            if (script != null && folder.resolve("src/main/AndroidManifest.xml").regular()) {
                val text = Files.newInputStream(script, NOFOLLOW_LINKS).use { it.readNBytes(131072).decodeToString() }
                if (Regex("""\bapplicationId\b|android[.-]app(?:lication)?\b""").containsMatchIn(text))
                    found[task.ifEmpty { ":" }] = folder
            }
            if (depth == 3) return
            val children = Files.newDirectoryStream(folder).use { dirs ->
                dirs.asSequence().filter {
                    val part = it.fileName.toString()
                    part !in setOf("build", "src", "gradle", "node_modules", "out") &&
                        AVD_ID.matches(part) && Files.isDirectory(it, NOFOLLOW_LINKS)
                }.take(128).sortedBy { it.fileName.toString() }.toList()
            }
            for (child in children) {
                if (remaining <= 0) break
                visit(child, task + ":" + child.fileName, depth + 1)
            }
        }
        visit(root, "", 0)
        return found
    }

    private fun selection(id: String) = workspace.resolve(".android-$id")
    private fun save(id: String, module: String, avd: String) {
        val temp = Files.createTempFile(workspace, ".android-", ".tmp")
        try {
            Files.writeString(temp, "$module $avd")
            Files.move(temp, selection(id), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { Files.deleteIfExists(temp) }
    }

    suspend fun request(id: String, query: String, allowed: suspend (String?, String?) -> Boolean): String =
        withContext(Dispatchers.IO) {
            require(ProjectRequest.uuid.matches(id) && query.length <= 384 && allowed(null, null))
            val root = resolve(id)
            if (query == "info") return@withContext buildJsonArray { modules(root).keys.forEach { add(it) } }.toString()
            if (query == "status") return@withContext gate.withLock {
                val file = selection(id)
                val saved = if (Files.isRegularFile(file, NOFOLLOW_LINKS))
                    Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(320).decodeToString() } else ""
                val build = builds[id]
                buildJsonObject {
                    put("module", saved.substringBefore(' '))
                    put("avd", saved.substringAfter(' ', "-"))
                    put("busy", build?.job?.isCompleted == false)
                    put("failed", build?.failed == true)
                    put("step", build?.step.orEmpty())
                }.toString()
            }
            val host = adb ?: throw SyncFailure("Android tools are unavailable.")
            if (query == "profiles") {
                require(allowed(null, ""))
                return@withContext host.savedAvds().filter(AVD_ID::matches).take(100).joinToString("\n")
            }
            val fields = query.split(' ')
            require(fields.size == 4)
            val (action, module, avd, serial) = fields
            val folder = checkNotNull(modules(root)[module])
            require(avd == "-" || AVD_ID.matches(avd))
            require(serial == "-" || EMULATOR_SERIAL.matches(serial))
            if (action == "attach" || action == "save") {
                require(serial != "-" && avd != "-" && allowed(serial, avd))
                val png = host.projectDevice(serial, avd, "capture") { require(allowed(serial, avd)) }
                require(allowed(serial, avd))
                val image = ChatImages.prepare(png, 180 * 1024)
                if (action == "attach") return@withContext Base64.getEncoder().encodeToString(image)
                require(allowed(serial, avd) && resolve(id) == root)
                val session = UUID.randomUUID().toString()
                val output = results.create(id, session)
                val file = output.resolve("$avd-${System.currentTimeMillis()}.png")
                Files.write(file, png, StandardOpenOption.CREATE_NEW)
                return@withContext "ok"
            }
            val device = action in listOf("run", "start", "install")
            require(device || action in listOf("build", "release", "test", "select"))
            if (device) {
                require(avd != "-" && allowed(serial.takeUnless { it == "-" }, avd))
                require(action != "install" || serial != "-")
            }
            gate.withLock {
                if (builds[id]?.job?.isCompleted == false) return@withLock "busy"
                if (action == "select") {
                    save(id, module, avd)
                    return@withLock "ok"
                }
                if (device && builds.values.any { it.avd == avd && !it.job.isCompleted }) return@withLock "occupied"
                if (builds.values.count { !it.job.isCompleted } >= 3) return@withLock "busy"
                val build = Build(if (device) avd else "-")
                save(id, module, avd)
                builds[id] = build
                build.job = scope.launch {
                    try {
                        suspend fun checkAccess(target: String? = null, name: String? = null) {
                            ensureActive()
                            if (!allowed(target, name) || root != resolve(id))
                                throw SyncFailure("Project or emulator access changed. Reopen Android.")
                        }
                        var target = serial
                        if (device && serial == "-") {
                            build.step = "Starting $avd…"
                            checkAccess(null, avd)
                            host.startProjectAvd(avd, false) {
                                checkAccess(null, avd)
                                true
                            }
                            target = withTimeoutOrNull(60_000) {
                                var ready: String? = null
                                while (ready == null) {
                                    delay(1000)
                                    ready = host.projectTarget(avd)
                                }
                                ready
                            } ?: throw SyncFailure("$avd did not appear in adb.")
                        }
                        if (device) {
                            build.step = "Waiting for $avd…"
                            withTimeoutOrNull(90_000) {
                                while (host.projectDevice(target, avd, "boot") { checkAccess() }
                                        .decodeToString().trim() != "1") delay(1000)
                                true
                            } ?: throw SyncFailure("$avd did not finish booting.")
                        }
                        if (action !in listOf("start", "install")) {
                            checkAccess()
                            val task = when (action) {
                                "test" -> "testDebugUnitTest"
                                "release" -> "assembleRelease"
                                else -> "assembleDebug"
                            }
                            gradle(root, folder, task, build)
                        }
                        if (action == "run" || action == "install") {
                            val (apk, app) = apk(folder)
                            build.step = "Installing on $avd…"
                            val output = host.projectDevice(target, avd, "install", apk.toString()) {
                                checkAccess(target, avd)
                            }.decodeToString()
                            if (output.lineSequence().none { it.trim() == "Success" })
                                throw SyncFailure("Install failed. Check signatures and available storage.")
                            if (action == "run") {
                                build.step = "Opening $app…"
                                val response = host.projectDevice(target, avd, "launch", app) {
                                    checkAccess(target, avd)
                                }.decodeToString()
                                if ("Events injected: 1" !in response) throw SyncFailure("Installed, but no launcher opened.")
                            }
                        }
                        build.step = when (action) {
                            "run" -> "App launched on $avd"
                            "install" -> "Installed on $avd"
                            "start" -> "$avd is ready"
                            "test" -> "Debug tests passed"
                            "release" -> "Release build complete"
                            else -> "Debug build complete"
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        build.failed = true
                        build.step = if (e is SyncFailure) e.message ?: "Android action failed" else "Android action failed. Check SDK and Gradle."
                    }
                }
                "ok"
            }
        }

    // Resolve only the single debug APK named by AGP. Never guess a package from the namespace.
    internal fun apk(module: Path): Pair<Path, String> {
        val dir = module.resolve("build/outputs/apk/debug")
        val metadata = dir.resolve("output-metadata.json")
        if (!metadata.regular() || Files.size(metadata) > 262144)
            throw SyncFailure("No debug APK. Build Debug first. Flavored APKs need a specific variant.")
        val value = Json.parseToJsonElement(Files.readString(metadata)).jsonObject
        val app = value.getValue("applicationId").jsonPrimitive.content
        require(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+").matches(app))
        val row = value.getValue("elements").jsonArray.singleOrNull()
            ?: throw SyncFailure("Multiple APKs found. Select a single debug variant in Gradle.")
        val file = row.jsonObject.getValue("outputFile").jsonPrimitive.content
        require(file.endsWith(".apk") && file == Path.of(file).fileName.toString())
        val apk = dir.resolve(file)
        require(apk.regular())
        return apk to app
    }

    private suspend fun gradle(root: Path, module: Path, task: String, build: Build) = coroutineScope {
        build.step = "Gradle · $task"
        require(root.resolve("gradlew").regular())
        // The module directory can be remapped in settings.gradle. Let Gradle resolve its task path.
        require(module.startsWith(root) && module.toRealPath() == module)
        val args = mutableListOf("/bin/sh", "./gradlew", "--console=plain", "--project-dir", module.toString(), task)
        val properties = root.resolve("gradle.properties")
        if (properties.regular() && Files.newBufferedReader(properties).use { lines ->
                lines.lineSequence().take(500).any { it.trim() == "desktopOnly=true" }
            }) args.add("-PdesktopOnly=false")
        val process = ProcessBuilder(args).directory(root.toFile()).redirectErrorStream(true).start()
        process.outputStream.close()
        val progress = Regex("""^> Task (:[a-zA-Z0-9_:.-]{1,140})(?: .*|$)""")
        val read = launch(Dispatchers.IO) {
            // Fixed-size buffer: drain all output, publish task names only, never raw build logs.
            val line = StringBuilder()
            val buffer = CharArray(4096)
            process.inputStream.bufferedReader().use { reader ->
                while (isActive) {
                    val count = reader.read(buffer)
                    if (count < 0) break
                    for (i in 0 until count) {
                        val ch = buffer[i]
                        if (ch == '\n') {
                            progress.matchEntire(line.toString().trim())?.let { build.step = "Gradle · " + it.groupValues[1] }
                            line.setLength(0)
                        } else if (line.length < 200) line.append(ch)
                    }
                }
            }
        }
        try {
            withTimeoutOrNull(12 * 60_000L) {
                while (!process.waitFor(250, TimeUnit.MILLISECONDS)) ensureActive()
                read.join()
                true
            } ?: throw SyncFailure("Gradle timed out after 12 minutes.")
            if (process.exitValue() != 0) throw SyncFailure("Failed · " + build.step + ". Run $task in Terminal for details.")
        } finally {
            if (process.isAlive) {
                process.descendants().forEach { it.destroy() }
                process.destroyForcibly()
            }
            read.cancel()
        }
    }
}
