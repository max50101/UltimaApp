package app.ultima.server

import java.util.UUID

fun uuid(value: String): UUID = try {
    UUID.fromString(value).also { require(it.toString() == value) }
} catch (_: IllegalArgumentException) {
    throw ApiFailure(400, "invalid_id", "A canonical lowercase UUID is required.")
}

fun validName(value: String): String {
    if (value.isBlank() || value.trim().length > 100) {
        throw ApiFailure(400, "invalid_name", "Use a name of 1–100 characters.")
    }
    return value.trim()
}
