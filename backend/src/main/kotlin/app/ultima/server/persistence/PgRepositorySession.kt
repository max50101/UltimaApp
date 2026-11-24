package app.ultima.server.persistence

import java.sql.Connection

internal class PgRepositorySession(connection: Connection) : RepositorySession {
    override val identities: IdentityRepository = PgIdentityRepository(connection)
    override val joins: AccountJoinRepository = PgAccountJoinRepository(connection)
    override val sync: SyncRepository = PgSyncRepository(connection)
    override val sharing: FileSharingRepository = PgFileSharingRepository(connection)
    override val files: FileRepository = PgFileRepository(connection)
    override val retention: RetentionRepository = PgRetentionRepository(connection)
    override val inbox: InboxRepository = PgInboxRepository(connection)
    override val timers: TimerRepository = PgTimerRepository(connection)
}
