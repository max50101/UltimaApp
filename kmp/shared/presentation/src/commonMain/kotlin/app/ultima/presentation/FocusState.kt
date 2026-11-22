package app.ultima.presentation

import app.ultima.domain.*

data class FocusState(
    val policy: FocusPolicy = FocusPolicy(),
    val tasks: List<Task> = emptyList(),
    val day: FocusDay? = null,
    val capability: FocusCapability =
        FocusCapability(false, emptyList(), "Checking Linux focus capability…"),
    val decision: FocusDecision = FocusDecision(false, false, false, "Focus is off."),
    val enforcement: FocusEnforcement = FocusEnforcement(false, 0, "Focus is off."),
    /** Local HH:mm of the last close in this session; not persisted. */
    val lastClosed: String? = null,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val error: String? = null,
    val sharing: FocusSharingState = FocusSharingState(),
)

sealed interface FocusIntent {
    data class Save(val policy: FocusPolicy) : FocusIntent

    data object Activate : FocusIntent

    data object OverrideToday : FocusIntent

    data object Disable : FocusIntent

    data class RemoveTask(val id: String) : FocusIntent

    data class Publish(val localRevision: Long) : FocusIntent

    data class Import(val id: String, val sharedRevision: Long, val localRevision: Long) :
        FocusIntent

    data object RetryHistory : FocusIntent

    data object Reload : FocusIntent
}
