package app.ultima.platform.desktop

import app.ultima.domain.*
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Same-user, exact-executable voluntary intervention (ADR-027): while a rule blocks, the selected
 * application is asked to exit and is forced after a bounded wait. No root or process groups.
 */
class LinuxFocusEnforcer
internal constructor(
    private val journal: FocusProcessJournal,
    private val catalog: FocusApplicationCatalog,
    private val sessionType: String,
    private val signals: ProcessSignals,
    private val sandboxed: Boolean,
    private val now: () -> Long = System::nanoTime,
    private val processes: FocusProcessAccess = LinuxProcesses(),
) : FocusEnforcer {
    constructor(
        directory: Path
    ) : this(
        FocusProcessJournal(directory.resolve("focus-processes")),
        NativeSteamCatalog(),
        System.getenv("XDG_SESSION_TYPE").orEmpty(),
        LinuxProcessSignals(),
        System.getenv("FLATPAK_ID") != null || System.getenv("SNAP") != null,
    )

    internal constructor(
        journal: FocusProcessJournal,
        applications: Map<String, Path>,
        sessionType: String,
        signals: ProcessSignals,
        sandboxed: Boolean,
    ) : this(
        journal,
        FocusApplicationCatalog { applications.mapValues { setOf(it.value) } },
        sessionType,
        signals,
        sandboxed,
    )

    private var applications: Map<String, Set<Path>> = emptyMap()
    private var supported = false
    private var lastProbe: Long? = null

    /** Processes already asked to exit, with the time of the request. */
    private val closing = mutableMapOf<ProcessIdentity, Long>()

    /**
     * True from the first exit request until no launcher is left. Steam replaces its launcher
     * process while starting, so one close can span several processes and is reported once, when
     * the application is gone.
     */
    private var closeInProgress = false

    override suspend fun refreshCapability(): FocusCapability {
        lastProbe = null
        return capability()
    }

    override suspend fun capability(): FocusCapability =
        withContext(Dispatchers.IO) {
            val timestamp = now()
            val previous = lastProbe
            if (
                previous == null || timestamp < previous || timestamp - previous >= 5_000_000_000L
            ) {
                applications = catalog.applications()
                supported =
                    sessionType == "x11" &&
                        !sandboxed &&
                        processes.available() &&
                        signals.available()
                lastProbe = timestamp
            }
            val ready = supported
            FocusCapability(
                ready && applications.isNotEmpty(),
                listOf(
                    FocusApplication(
                        "steam",
                        "Steam (native / Flatpak)",
                        ready && "steam" in applications,
                        "Exact native or Flatpak Steam client only; Snap is not covered.",
                    )
                ),
                if (ready && applications.isNotEmpty())
                    "Ultima closes Steam while the rule is unfinished (X11); Ultima must remain open."
                else
                    "Steam protection unavailable: requires X11, readable /proc, Python pidfd support and a supported native or Flatpak Steam launcher.",
            )
        }

    override suspend fun apply(appIds: Set<String>): FocusEnforcement =
        withContext(Dispatchers.IO) {
            val capability = capability()
            if (!capability.available || appIds.any { it !in applications }) {
                release()
                return@withContext FocusEnforcement(false, 0, capability.message)
            }
            val allowed = appIds.flatMap { applications.getValue(it) }.toSet()
            if (wrapperRunning(appIds)) {
                // Owner decision 2026-11-21: never close Steam under a running game.
                closing.clear()
                closeInProgress = false
                return@withContext FocusEnforcement(
                    true,
                    0,
                    "A game started from Steam is running. Steam is closed when the game ends.",
                    held = true,
                )
            }
            val observed = processes.matching(allowed).map { it.identity }
            closing.keys.retainAll(observed.toSet())
            val timestamp = now()
            for (identity in observed) {
                val since = closing[identity]
                // Ask first; force only a process that ignored the request for the bounded wait.
                val signal =
                    when {
                        since == null -> FocusSignal.TERM
                        timestamp - since >= FORCE_AFTER_NANOS -> FocusSignal.KILL
                        else -> continue
                    }
                when (signals.send(identity, signal)) {
                    SignalResult.SENT -> {
                        if (since == null) closing[identity] = timestamp
                        closeInProgress = true
                    }
                    SignalResult.GONE -> closing.remove(identity)
                    SignalResult.DENIED -> {
                        closing.clear()
                        closeInProgress = false
                        return@withContext FocusEnforcement(
                            false,
                            0,
                            "Protection unavailable: closing Steam was denied.",
                        )
                    }
                }
            }
            val running = closing.keys.map { it.executable }.toSet()
            val keptClosed = appIds.count { id -> applications.getValue(id).none { it in running } }
            val closed = closeInProgress && running.isEmpty()
            if (closed) closeInProgress = false
            FocusEnforcement(
                true,
                keptClosed,
                if (running.isEmpty())
                    "Steam is not running. Ultima closes it again if it is started while the rule is unfinished."
                else "Closing Steam because the focus rule is unfinished.",
                closedNow = closed,
            )
        }

    override suspend fun gameRunning(appIds: Set<String>): Boolean =
        withContext(Dispatchers.IO) {
            capability().available && wrapperRunning(appIds)
        }

    /** Steam starts every game through its "reaper" wrapper next to the launcher binary. */
    private fun wrapperRunning(appIds: Set<String>): Boolean {
        val wrappers =
            appIds.flatMap { applications[it].orEmpty() }.map { it.resolveSibling("reaper") }.toSet()
        return wrappers.isNotEmpty() && processes.matching(wrappers).isNotEmpty()
    }

    override suspend fun release(): Unit =
        withContext(Dispatchers.IO) {
            closing.clear()
            closeInProgress = false
            // Legacy recovery: resume processes an older build paused. Nothing new is journaled.
            val existing = journal.read()
            if (existing.isEmpty()) return@withContext
            val remaining = mutableListOf<ProcessIdentity>()
            for (identity in existing) {
                if (signals.send(identity, FocusSignal.CONT) == SignalResult.DENIED)
                    remaining.add(identity)
            }
            journal.write(remaining)
            if (remaining.isNotEmpty())
                throw FocusFailure(
                    "Could not resume every process paused by an older version. Reopen this workspace to retry recovery."
                )
        }

    private companion object {
        /** Steam exited about 3 s after the request in the 2026-11-21 live test. */
        const val FORCE_AFTER_NANOS = 10_000_000_000L
    }
}
