package app.ultima.protocol
import kotlinx.serialization.Serializable
const val PROTOCOL_VERSION = 1
@Serializable data class Health(val status: String = "ok", val protocolVersion: Int = PROTOCOL_VERSION)
@Serializable data class ApiError(val code: String, val message: String)
