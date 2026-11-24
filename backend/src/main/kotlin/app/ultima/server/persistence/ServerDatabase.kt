package app.ultima.server.persistence

import app.ultima.server.Principal

/** Services own transaction scope; repositories in a session share one connection. */
interface ServerDatabase {
    fun <T> readFileAccess(
        principal: Principal,
        owner: java.util.UUID,
        block: (RepositorySession) -> T,
    ): T =
        readWrite(principal) {
            check(owner == principal.accountId) { "Shared account transactions are unavailable" }
            block(it)
        }

    fun <T> readWrite(principal: Principal? = null, block: (RepositorySession) -> T): T
}

interface RepositorySession {
    val identities: IdentityRepository
    val joins: AccountJoinRepository
    val sync: SyncRepository
    val sharing: FileSharingRepository
    val files: FileRepository
    val retention: RetentionRepository
    val inbox: InboxRepository
    val timers: TimerRepository
}
