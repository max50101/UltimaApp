package app.ultima.protocol

import kotlinx.serialization.Serializable

/** Portable rule settings only. Activation, overrides and executable paths never cross the wire. */
@Serializable
data class FocusProfile(
    val id: String,
    val ownerId: String,
    val sourceDeviceId: String,
    val deviceName: String,
    val match: String,
    val tasksEnabled: Boolean,
    val timeEnabled: Boolean,
    val taskIds: List<String>,
    val appIds: List<String>,
    val releaseTime: String,
    val zoneId: String,
    val revision: Long = 0,
)
