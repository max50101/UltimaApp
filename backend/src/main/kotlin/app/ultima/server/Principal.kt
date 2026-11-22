package app.ultima.server

import java.util.UUID

/** Authenticated device identity; revalidated inside each account transaction. */
data class Principal(val accountId: UUID, val deviceId: UUID, val credentialHash: String)
