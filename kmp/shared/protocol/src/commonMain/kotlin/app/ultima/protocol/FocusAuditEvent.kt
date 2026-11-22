package app.ultima.protocol

import kotlinx.serialization.Serializable

/** Device-reported history, never an instruction to change another device's enforcement. */
@Serializable
data class FocusAuditEvent(
    val id: String,
    val ownerId: String,
    val sourceDeviceId: String,
    val deviceName: String,
    val happenedAt: Long,
    val action: String,
    val revision: Long = 0,
)
