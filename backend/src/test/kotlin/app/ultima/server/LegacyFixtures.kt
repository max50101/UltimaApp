package app.ultima.server

import java.util.UUID

/**
 * Creates an account with one device directly in SQL, for migration tests that start from a schema
 * older than the current services (before V11 an account has no number, so `bootstrap` cannot run
 * there). Returns the device's principal and its credential.
 */
internal fun PgStore.legacyDevice(account: UUID = UUID.randomUUID(), name: String = "Desktop"): Pair<Principal, String> {
    val device = UUID.randomUUID()
    val credential = opaqueSecret()
    transaction { connection ->
        connection.execute("INSERT INTO account(id, name) VALUES (?, 'Legacy') ON CONFLICT (id) DO NOTHING", account)
        connection.execute(
            "INSERT INTO device(id, account_id, name, credential_hash) VALUES (?, ?, ?, ?)",
            device, account, name, sha256(credential),
        )
    }
    return Principal(account, device, sha256(credential)) to credential
}
