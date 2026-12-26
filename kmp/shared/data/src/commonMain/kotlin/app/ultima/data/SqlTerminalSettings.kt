package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.ProjectRequest
import app.ultima.domain.TERMINAL_FONT_MAX
import app.ultima.domain.TERMINAL_FONT_MIN
import app.ultima.domain.TerminalPreferences
import app.ultima.domain.TerminalSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Stored in the workspace's local database only; nothing here reaches the server. */
class SqlTerminalSettings(driver: SqlDriver, private val dispatcher: CoroutineDispatcher) :
    TerminalSettings {
    private val database = UltimaDatabase(driver)
    private val q = database.deviceSettingsQueries

    private fun startsAllowed(stored: Map<String, String>): Boolean =
        failures(stored) < LIMIT && "TERMINALS" !in database.featuresQueries.hidden().executeAsList()

    private fun failures(stored: Map<String, String>): Int =
        stored[START_FAILURES]?.let { it.toIntOrNull()?.takeIf { n -> n in 0..LIMIT } ?: LIMIT } ?: 0

    internal suspend fun disarm() = withContext(dispatcher) {
        q.transaction { disableStarts() }
    }

    private fun disableStarts() {
        q.put(START_NEW, "false")
        q.put(BOOT_GRANT, "")
    }

    internal suspend fun failedStarts(): Int =
        withContext(dispatcher) { failures(q.all().executeAsList().associate { it.name to it.value_ }) }

    internal suspend fun recordFailures(count: Int) =
        withContext(dispatcher) {
            q.transaction {
                q.put(START_FAILURES, count.toString())
                if (count >= LIMIT) disableStarts()
            }
        }

    override suspend fun load(): TerminalPreferences =
        withContext(dispatcher) {
            val stored = q.all().executeAsList().associate { it.name to it.value_ }
            val defaults = TerminalPreferences()
            val requested = stored[START_NEW] == "true"
            val password = stored[START_PASSWORD]?.toBooleanStrictOrNull()
            val start = requested && stored[SHARE_NEW] == "true" && stored[TYPE_NEW] == "true" &&
                password != null && startsAllowed(stored)
            // A hidden feature or invalid policy cannot silently re-arm on a later restart.
            if (requested && !start) q.transaction { disableStarts() }
            TerminalPreferences(
                detached = stored[DETACHED] == "true",
                shareNew = stored[SHARE_NEW] == "true",
                typeNew = stored[TYPE_NEW] == "true",
                startNew = start,
                startPassword = password == true,
                fontSize =
                    stored[FONT_SIZE]?.toIntOrNull()?.coerceIn(TERMINAL_FONT_MIN, TERMINAL_FONT_MAX)
                        ?: defaults.fontSize,
            )
        }

    override suspend fun save(preferences: TerminalPreferences) =
        withContext(dispatcher) {
            q.transaction {
                q.put(SHARE_NEW, preferences.shareNew.toString())
                q.put(TYPE_NEW, preferences.typeNew.toString())
                q.put(DETACHED, preferences.detached.toString())
                q.put(FONT_SIZE, preferences.fontSize.toString())
                val start = preferences.startNew && preferences.shareNew && preferences.typeNew &&
                    startsAllowed(q.all().executeAsList().associate { it.name to it.value_ })
                q.put(START_NEW, start.toString())
                q.put(START_PASSWORD, preferences.startPassword.toString())
                if (!start || !preferences.startPassword) q.put(BOOT_GRANT, "")
            }
        }

    override suspend fun loadProjectPins() = loadPins(PROJECT_PINS)
    override suspend fun saveProjectPins(pins: Set<Pair<String?, String>>) = savePins(PROJECT_PINS, pins)
    override suspend fun loadChatPins() = loadPins(CHAT_PINS)
    override suspend fun saveChatPins(pins: Set<Pair<String?, String>>) = savePins(CHAT_PINS, pins)

    private suspend fun loadPins(key: String): Set<Pair<String?, String>> = withContext(dispatcher) {
        val value = q.all().executeAsList().firstOrNull { it.name == key }?.value_.orEmpty()
        value.lineSequence().mapNotNull { line ->
            val device = line.substringBefore(':')
            val project = line.substringAfter(':', "")
            if (ProjectRequest.uuid.matches(device) && ProjectRequest.uuid.matches(project) && project != ProjectRequest.ROOT)
                device.takeUnless { it == ProjectRequest.ROOT } to project
            else null
        }.toSet()
    }

    private suspend fun savePins(key: String, pins: Set<Pair<String?, String>>) = withContext(dispatcher) {
        val value = pins.joinToString("\n") { (device, project) ->
            require(device == null || (ProjectRequest.uuid.matches(device) && device != ProjectRequest.ROOT))
            require(ProjectRequest.uuid.matches(project) && project != ProjectRequest.ROOT)
            "${device ?: ProjectRequest.ROOT}:$project"
        }
        q.put(key, value)
        Unit
    }

    internal companion object {
        private const val CHAT_PINS = "terminal.chat_pins"
        private const val PROJECT_PINS = "terminal.project_pins"
        const val BOOT_GRANT = "terminal.boot_grant"
        const val LIMIT = 5
        private const val START_FAILURES = "terminal.start_failures"
        private const val START_NEW = "terminal.start_new"
        private const val START_PASSWORD = "terminal.start_password"
        private const val SHARE_NEW = "terminal.share_new"
        private const val TYPE_NEW = "terminal.type_new"
        private const val DETACHED = "terminal.detached"
        private const val FONT_SIZE = "terminal.font_size"
    }
}
