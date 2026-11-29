package app.ultima.domain

enum class FocusMatch {
    ANY,
    ALL,
}

/** Closed catalog of distractions: applications that are closed and websites that are blocked. */
val focusTargetIds = setOf("steam", "twitch", "youtube")

private const val SITE_PREFIX = "site:"
private val siteDomain = Regex("([a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}")

/** The domain of a user-entered website target id (`site:example.com`), or null for other ids. */
fun focusSiteDomain(id: String): String? =
    id.takeIf { it.startsWith(SITE_PREFIX) }
        ?.removePrefix(SITE_PREFIX)
        ?.takeIf { it.length <= 253 && siteDomain.matches(it) }

/** Turns what a user typed (a domain or a pasted address) into a website target id, or null. */
fun focusSiteId(input: String): String? {
    val host =
        input
            .trim()
            .lowercase()
            .substringAfter("://")
            .substringBefore('/')
            .substringBefore(':')
            .removePrefix("www.")
    return (SITE_PREFIX + host).takeIf { focusSiteDomain(it) != null }
}

data class FocusPolicy(
    val revision: Long = 0,
    val enabled: Boolean = false,
    val match: FocusMatch = FocusMatch.ANY,
    val tasksEnabled: Boolean = true,
    val timeEnabled: Boolean = true,
    val taskIds: Set<String> = emptySet(),
    val appIds: Set<String> = setOf("steam"),
    val releaseTime: String = "20:00",
    val zoneId: String = "UTC",
    val overrideDay: String? = null,
) {
    fun validated(): FocusPolicy {
        if (!tasksEnabled && !timeEnabled)
            throw FocusFailure("Choose at least one release condition.")
        if (tasksEnabled && taskIds.isEmpty())
            throw FocusFailure("Select at least one task for the task condition.")
        if (appIds.isEmpty() || appIds.any { it !in focusTargetIds && focusSiteDomain(it) == null })
            throw FocusFailure("Choose a supported distraction app.")
        if (appIds.size > 50) throw FocusFailure("Choose at most 50 distractions.")
        if (!Regex("([01][0-9]|2[0-3]):[0-5][0-9]").matches(releaseTime))
            throw FocusFailure("Use a release time in HH:mm format.")
        return this
    }
}

data class FocusDay(
    val key: String,
    val releaseAt: Long,
    val releaseLabel: String,
    val notice: String? = null,
)

interface FocusCalendar {
    val defaultZone: String

    fun day(now: Long, time: String, zoneId: String): FocusDay

    /** Local HH:mm of [time] in the policy zone, for status text. */
    fun clock(time: Long, zoneId: String): String
}

data class FocusDecision(
    val block: Boolean,
    val tasksComplete: Boolean,
    val timeReached: Boolean,
    val reason: String,
)

fun evaluateFocus(policy: FocusPolicy, tasks: List<Task>, now: Long, day: FocusDay): FocusDecision {
    val complete = selectedTasksComplete(policy.taskIds, tasks)
    val reached = now >= day.releaseAt
    if (!policy.enabled) return FocusDecision(false, complete, reached, "Focus is off.")
    if (policy.overrideDay == day.key)
        return FocusDecision(false, complete, reached, "Overridden until the next local midnight.")
    policy.validated()
    val conditions = buildList {
        if (policy.tasksEnabled) add(complete)
        if (policy.timeEnabled) add(reached)
    }
    val released =
        if (policy.match == FocusMatch.ANY) conditions.any { it } else conditions.all { it }
    return FocusDecision(
        !released,
        complete,
        reached,
        if (released) "Release condition satisfied; selected apps are available."
        else "Release conditions are unfinished.",
    )
}

class FocusFailure(message: String) : Exception(message)

interface FocusRepository {
    suspend fun load(): FocusPolicy?

    suspend fun save(
        policy: FocusPolicy,
        expectedRevision: Long,
        action: String,
        now: Long,
    ): FocusPolicy

    /** Appends a history event without changing the policy or its revision. */
    suspend fun record(action: String, now: Long)
}

data class FocusApplication(
    val id: String,
    val name: String,
    val available: Boolean,
    val detail: String,
)

/**
 * [websites] is true when user-entered website targets can be blocked on this device.
 * [closesApplications] is false on a device that blocks websites only.
 */
data class FocusCapability(
    val available: Boolean,
    val applications: List<FocusApplication>,
    val message: String,
    val websites: Boolean = false,
    val closesApplications: Boolean = true,
)

/**
 * [keptClosed] counts selected applications that are not running now. [closedNow] is true only for
 * the call that found an application gone after closing it, so each close is recorded once.
 * [held] means a rule blocks but closing waits because a game started from the application runs.
 */
data class FocusEnforcement(
    val available: Boolean,
    val keptClosed: Int,
    val message: String,
    val closedNow: Boolean = false,
    val held: Boolean = false,
)

interface FocusEnforcer {
    suspend fun capability(): FocusCapability

    /** Explicit user retry bypasses a platform adapter's short-lived capability cache. */
    suspend fun refreshCapability(): FocusCapability = capability()

    /**
     * Ensures the selected applications are closed; call repeatedly while a rule blocks. While a
     * game started from a selected application runs, nothing is closed and the result is held.
     */
    suspend fun apply(appIds: Set<String>): FocusEnforcement

    /** True while a game started from one of the selected applications is running. */
    suspend fun gameRunning(appIds: Set<String>): Boolean

    /**
     * Stops closing. Nothing is reopened. Also resumes processes an older build left paused and
     * retains those leases for retry when resuming fails.
     */
    suspend fun release()
}
