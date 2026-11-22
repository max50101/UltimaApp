package app.ultima.server

/** A safe application failure translated to an HTTP response by the server adapter. */
class ApiFailure(val status: Int, val code: String, message: String) : RuntimeException(message)
