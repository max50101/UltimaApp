package app.ultima.data

import app.cash.sqldelight.db.SqlDriver
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.protocol.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*

internal fun accountStoreKey(endpoint: String, account: String, device: String) = "$endpoint|$account|$device"

/**
 * Network calls never run within SQLite transactions. One gate serializes connection lifecycle and
 * retries.
 */
class SqlServerSync(
    driver: SqlDriver,
    private val dispatcher: CoroutineDispatcher,
    private val transport: SyncTransport,
    private val credentials: CredentialStore,
    private val now: () -> Long,
    timerClock: TimerClock? = null,
    /** Secure random bytes for joining by account ID; without it that join is unavailable. */
    joinRandom: ((Int) -> ByteArray)? = null,
    /** The platform's cryptography for the device's own keys (ADR-042); without it the device has none. */
    deviceCrypto: DeviceCrypto? = null,
    /** Milliseconds that only move forward, for lifetimes held in memory (ADR-042). */
    monotonic: () -> Long = monotonicMillis(),
) : ServerSync, InboxRepository, AccountJoining, KeyConfirming {
    private val database = UltimaDatabase(driver)
    private val inbox = SqlInbox(database, dispatcher, transport, now)
    private val q = database.syncQueries
    private val reminderSync = SqlReminderSync(driver, dispatcher, transport)
    private val focusSync = FocusProfileSync(database, dispatcher, transport)
    private val focusAudit = FocusAuditSync(database, dispatcher, transport)
    private val recovery =
        SnapshotRecovery(
            database,
            dispatcher,
            transport,
            reminderSync,
            focusSync,
            { record, account -> accept(record, account) },
        ) {
            workspaceVersion++
        }
    private val taskSync = SqlTaskSync(database) { workspaceVersion++ }
    private val taskTransport = TaskSyncTransport(database, dispatcher, transport, taskSync)
    private val timeSync = timerClock?.let { SqlTimeSync(driver, dispatcher, transport, it) }
    private val gate = Mutex()
    private val deviceKeys = deviceCrypto?.let { DeviceKeys(credentials, it, SqlKeyMarker(database, dispatcher)) }
    private val deviceTrust =
        if (deviceCrypto != null && deviceKeys != null)
            DeviceTrust(database, dispatcher, transport, deviceCrypto, deviceKeys, monotonic, now)
        else null
    private val keyBinding =
        object : KeyBinding {
            override fun commit(account: LinkedAccount?, deviceId: String): Pair<ByteArray, ByteArray>? {
                val keys = deviceKeys ?: return null
                val trust = deviceTrust ?: return null
                val public = (if (account == null) keys.prepare() else keys.held(key(account))) ?: return null
                return DeviceKeySet.parse(deviceId, public.signingKey, public.agreementKey)?.let(trust::commit)
            }

            override fun allowed(deviceId: String, newDeviceValue: ByteArray, opening: ByteArray) {
                deviceTrust?.allowed(deviceId, newDeviceValue, opening)
            }
        }
    private val joins =
        joinRandom?.let { AccountJoinExchange(transport, it, keyBinding, SqlNumberExchangeLog(database, dispatcher, now), monotonic) }
    /** Whether the server took this device's public keys on the latest connection. */
    internal var deviceKeysPublished = false
        private set
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }
    private var workspaceVersion = 0L
    // A flow so the terminal stream ends the moment the credential is set, replaced or cleared.
    private val currentToken = MutableStateFlow<String?>(null)
    private var token: String?
        get() = currentToken.value
        set(value) {
            retryLogin = false
            syncFailed = false
            needsAuthorization = false
            currentToken.value = value
        }
    private var retryLogin = false
    private var syncFailed = false
    private var needsAuthorization = false
    private var grant: Pair<ServerConnection, JoinReply>? = null
    /** From the server's identity answer; shown only while connected. */
    private var accountNumber: AccountId? = null
    private var message =
        "Tasks, timer ownership and targeted reminders synchronize when connected. Local delivery requires the recipient app to remain open."

    private suspend fun <T> db(block: () -> T): T =
        withContext(dispatcher) { database.transactionWithResult { block() } }

    private fun binding(): LinkedAccount? =
        q.binding().executeAsOneOrNull()?.let {
            LinkedAccount(
                ServerConnection(it.endpoint, it.pin, it.endpoint.startsWith("http:")),
                it.account_id,
                it.account_name,
                it.device_id,
                it.device_name,
            )
        }

    private fun key(account: LinkedAccount) =
        accountStoreKey(account.connection.endpoint, account.accountId, account.deviceId)

    /**
     * Gives the server's directory this device's public keys (ADR-042): new ones when the server
     * just [admitted] the device, else the ones it has, made now for a device linked before keys
     * existed. Nothing depends on the keys yet, so a server without the directory, a lost request
     * or a failing key store never ends a connection that is otherwise good; the next connection
     * uploads again. Runs inside the gate.
     */
    private suspend fun publishDeviceKeys(account: LinkedAccount, credential: String, admitted: Boolean, persist: Boolean) {
        val keys = deviceKeys ?: return
        deviceKeysPublished = false
        try {
            val public = if (admitted) keys.renew(key(account), persist) else keys.current(key(account))
            if (keys.takeRemadeAfterLoss())
                message =
                    "Connected. The system key store did not keep this device's own keys last time, so new ones were made. Your other devices show this device as changed until you confirm it again."
            // With the keys goes what lets the device that confirms them see that they took part.
            val proof =
                DeviceKeySet.parse(account.deviceId, public.signingKey, public.agreementKey)?.let {
                    deviceTrust?.proof(account.accountId, it)
                }
            transport.publishDeviceKeys(account.connection, credential, account.deviceId, public.copy(proof = proof))
            deviceKeysPublished = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: DeviceKeysUnreadable) {
            // Nothing was made and nothing uploaded. The user is told, because until this is
            // settled no other device can confirm this one.
            message =
                "Connected. This device's own keys could not be read from the system key store, so your other devices cannot confirm it. Unlock the key store and start Ultima again; if it stays like this, sign in again on this device."
        } catch (_: Exception) {
            // Stays false, which is all that is known here.
        }
        refreshTrust(account, credential)
    }

    /**
     * Reads the directory and works out which devices' keys this device accepts (ADR-042). After
     * a failure nothing is known: what was worked out before is not kept.
     */
    private suspend fun refreshTrust(account: LinkedAccount, credential: String) {
        val trust = deviceTrust ?: return
        try {
            trust.refresh(account, credential, key(account))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // An older server, a lost request: the next refresh tries again.
        }
    }

    /**
     * The linked, unlocked account and its credential while connected, else null. The credential
     * stays inside this module; the long-lived terminal stream must not hold the connection gate.
     */
    internal val terminalAccess: Flow<Pair<LinkedAccount, String>?> =
        currentToken.map { secret ->
            if (secret == null) null else transferAccount()?.let { it to secret }
        }

    /**
     * Announces the server address on the local network while this workspace is connected, so a
     * new device can find it and join by account ID (ADR-032). Only an address a new device would
     * accept, and only with a pinned certificate, which the approval needs. A failure of the
     * network is retried and never ends the workspace session.
     */
    suspend fun announce(discovery: ServerDiscovery) {
        terminalAccess
            .map { access ->
                access?.first?.connection?.takeIf { it.certificatePin.isNotEmpty() }?.endpoint?.let(ServerAnnouncement::accept)
            }
            .distinctUntilChanged()
            .collectLatest { endpoint ->
                while (endpoint != null) {
                    try {
                        discovery.announce(endpoint)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        delay(ANNOUNCE_RETRY_MILLIS)
                    }
                }
            }
    }

    /** A single reading of the device directory, bound to this unlocked workspace. */
    internal suspend fun streamIdentity(account: LinkedAccount, refresh: Boolean = false): StreamIdentity? = gate.withLock {
        val secret = token ?: return@withLock null
        if (account != transferAccount()) return@withLock null
        if (refresh) refreshTrust(account, secret)
        deviceTrust?.streamIdentity(account, key(account)) { currentToken.value == secret }
    }

    internal suspend fun pairedDevices(): List<PairedDevice> = inbox.devices(transferAccount())

    internal suspend fun transferAccount(): LinkedAccount? = db {
        if (database.recoveryQueries.locked().executeAsOne() != 0L) null else binding()
    }

    internal suspend fun <T> withFileConnection(
        owner: String,
        block: suspend (LinkedAccount, String) -> T,
    ): T = gate.withLock {
        val account =
            transferAccount() ?: throw SyncFailure("Pair and unlock this workspace first.")
        if (account.accountId != owner)
            throw SyncFailure("The transfer belongs to another workspace account.")
        block(account, token ?: throw TransportFailure(503, "not_connected"))
    }

    override suspend fun inboxStatus(): InboxStatus = inbox.status(db { binding() })

    override suspend fun queueText(recipient: String, text: String, fileId: String?) {
        inbox.queue(
            db { binding() } ?: throw SyncFailure("Pair this workspace first."),
            recipient,
            text,
            fileId,
        )
    }

    override suspend fun refreshInbox() = gate.withLock {
        inbox.synchronize(
            db { binding() } ?: throw SyncFailure("Pair this workspace first."),
            token ?: throw SyncFailure("Connect this workspace in Server first."),
            refreshReceipts = true,
        )
    }

    override suspend fun retryInbox() = gate.withLock {
        inbox.retry(db { binding() } ?: throw SyncFailure("Pair this workspace first."))
    }

    override suspend fun cancelInbox(id: String) = gate.withLock {
        inbox.cancel(db { binding() } ?: throw SyncFailure("Pair this workspace first."), id)
    }

    override suspend fun status(): ServerStatus = gate.withLock {
        db {
            val binding = binding()
            if (database.recoveryQueries.locked().executeAsOne() != 0L && token == null)
                return@db ServerStatus(
                    account = binding,
                    locked = true,
                    message =
                        "Workspace locked. " +
                            if (grant != null || message.startsWith("Waiting for approval")) message
                            else
                                "Pair this device again to unlock it, or open a different workspace.",
                )
            ServerStatus(
                binding,
                token != null,
                q.pendingCount(database.localOwner()).executeAsOne().toInt(),
                taskSync.conflicts(),
                q.binding().executeAsOneOrNull()?.last_sync,
                recovering = database.recoveryQueries.state().executeAsOneOrNull() != null,
                reminderNotices = database.reminderSyncQueries.notices().executeAsList(),
                workspaceVersion = workspaceVersion,
                time = binding?.let { timeSync?.cached(it.deviceId) },
                message = message,
                reconnecting = retryLogin || syncFailed,
                authorizationRequired = needsAuthorization,
                autoConnect = q.binding().executeAsOneOrNull()?.auto_connect == 1L,
                // Kept with the link, so an offline workspace can ask to sign in again (ADR-034).
                accountNumber = q.binding().executeAsOneOrNull()?.account_number?.let(::number),
            )
        }
    }

    override suspend fun reconnect() = gate.withLock { restoreLogin() }

    /** A terminal-only host needs current recipients without processing pending inbox messages. */
    suspend fun reconnectForTerminals(): Boolean = gate.withLock {
        restoreLogin()
        if (token == null) return@withLock false
        val (account, credential) = connected()
        inbox.refreshDevices(account, credential)
        true
    }

    private suspend fun restoreLogin() {
        retryLogin = false
        val account =
            db { if (q.binding().executeAsOneOrNull()?.auto_connect == 1L) binding() else null }
                ?: return
        if (token != null || grant != null) return
        val stored = credentials.read(key(account))
        if (stored == null) {
            needsAuthorization = true
            message = "Unlock the OS keychain and retry. If the saved credential was removed, pair again."
            return
        }
        needsAuthorization = false
        try {
            verify(account, stored)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is TransportFailure && failure.status == 401) {
                needsAuthorization = true
                message = "Device authorization expired or was revoked. Pair again."
            } else if (failure is SyncFailure) {
                message = failure.message ?: "Server identity could not be verified."
            } else {
                retryLogin = true
                message = "Cannot reach the saved server. Retrying automatically."
            }
            throw failure
        }
        token = stored
        message = "Connected. Account tasks, time and reminders synchronize when connected."
        publishDeviceKeys(account, stored, admitted = false, persist = true)
    }

    private suspend fun verify(account: LinkedAccount, credential: String) {
        val identity = transport.identity(account.connection, credential)
        if (identity.accountId != account.accountId || identity.deviceId != account.deviceId)
            throw SyncFailure(
                "Server identity differs from this workspace. Use its original server/account."
            )
        remember(identity.accountNumber)
    }

    /** Keeps the account number with the link; an older server sends none and changes nothing. */
    private suspend fun remember(digits: String) {
        val known = number(digits) ?: return
        accountNumber = known
        db { q.setAccountNumber(known.digits) }
    }

    override suspend fun pair(
        connection: ServerConnection,
        code: String,
        deviceName: String,
        linkGuest: Boolean,
        sessionOnly: Boolean,
    ): Boolean = gate.withLock {
        val previous = db { binding() }
        if (previous != null && previous.connection != connection)
            throw SyncFailure(
                "This workspace is linked to another server configuration. Open a separate workspace for another server."
            )
        if (previous == null && !linkGuest)
            throw SyncFailure(
                "Confirm linking this workspace and its local records before pairing."
            )
        val device = db { database.localDevice() }
        val pendingGrant = grant
        val reply =
            if (pendingGrant != null) {
                if (pendingGrant.first != connection)
                    throw SyncFailure("Finish saving the pending pairing credential first.")
                pendingGrant.second
            } else
                try {
                    transport.join(connection, JoinRequest(code.trim(), device, deviceName.trim()))
                } catch (failure: TransportFailure) {
                    // Say what is wrong with the code instead of pointing at the network.
                    throw when (failure.code) {
                        "pairing_unavailable" ->
                            SyncFailure(
                                "This connection link or code is invalid, already used or expired. Create a new one on a connected device."
                            )
                        "pairing_claimed" ->
                            SyncFailure(
                                "This connection link or code was already used by another device. Create a new one."
                            )
                        "device_account_mismatch" ->
                            SyncFailure(
                                "This workspace belongs to another account. Open a separate workspace for this one."
                            )
                        else -> failure
                    }
                }
        if (reply.status == "pending_confirmation") {
            message =
                "Waiting for approval on your other device."
            return@withLock false
        }
        admit(connection, previous, device, reply, sessionOnly)
    }

    /**
     * Saves a credential the server issued and links the workspace to the account. Shared by link
     * pairing and account join. Runs inside the gate.
     */
    private suspend fun admit(
        connection: ServerConnection,
        previous: LinkedAccount?,
        device: String,
        reply: JoinReply,
        sessionOnly: Boolean,
    ): Boolean {
        val identity = reply.identity ?: throw SyncFailure("Server omitted the paired identity.")
        val secret = reply.credential ?: throw SyncFailure("Server omitted the device credential.")
        if (
            identity.deviceId != device ||
                previous != null && identity.accountId != previous.accountId
        )
            throw SyncFailure("Paired identity does not match this workspace.")
        grant =
            connection to
                reply // Retain in memory if keyring/linking fails after one-use redemption.
        val account =
            LinkedAccount(
                connection,
                identity.accountId,
                identity.accountName,
                device,
                identity.deviceName,
            )
        if (!sessionOnly && !credentials.write(key(account), secret)) {
            message =
                "Pairing was redeemed. Finish by enabling session-only credentials and pressing Pair again, or unlock the OS keyring. The credential is held only in memory."
            throw SyncFailure(
                "OS credential storage is unavailable. Enable session-only credentials and press Pair again. The redeemed credential is held only in memory."
            )
        }
        db {
            if (previous == null) {
                val guest = database.localOwner()
                q.linkIdentity(account.accountId)
                q.linkTasks(account.accountId, guest)
                q.linkSessions(account.accountId, guest)
                q.linkSegments(account.accountId, guest)
                q.linkReminders(account.accountId, guest)
                q.linkOutbox(account.accountId, guest)
                q.bindAccount(
                    connection.endpoint,
                    connection.certificatePin,
                    account.accountId,
                    account.accountName,
                    device,
                    account.deviceName,
                )
                // Archive source operations, preserving UUIDs/payloads; import current task
                // snapshots once.
                workspaceVersion++
                q.supersedeGuest()
                val tasks = q.allStoredTasks(account.accountId).executeAsList()
                tasks
                    .groupBy { it.status }
                    .values
                    .forEach { column ->
                        var anchor: String? = null
                        column.asReversed().forEach { task ->
                            with(taskSync) {
                                val payload = task.payload(placement = true, before = anchor)
                                queue(task.id, account.accountId, payload)
                            }
                            if (task.deleted == 0L) anchor = task.id
                        }
                    }
            }
        }
        db {
            database.deviceSettingsQueries.put(SqlTerminalSettings.BOOT_GRANT, "")
            q.setAutoConnect(if (sessionOnly) 0 else 1)
            database.recoveryQueries.lockWorkspace(0)
        }
        token = secret
        grant = null
        remember(identity.accountNumber)
        publishDeviceKeys(account, secret, admitted = true, persist = !sessionOnly)
        message =
            if (sessionOnly)
                "Connected for this app session only. Re-pair after reopening. Account tasks, time and reminders synchronize when connected."
            else
                "Connected using OS credential storage. Account tasks, time and reminders synchronize when connected."
        return true
    }

    override suspend fun disconnect() = gate.withLock {
        val account = db {
            database.deviceSettingsQueries.put(SqlTerminalSettings.BOOT_GRANT, "")
            q.setAutoConnect(0)
            binding()
        }
        token = null
        grant = null
        val cleared = account == null || credentials.remove(key(account))
        // The device's own keys go with its credential; pairing again makes new ones (ADR-042).
        if (account != null) deviceKeys?.forget(key(account))
        deviceTrust?.reset()
        message =
            if (cleared)
                "Disconnected. This account’s workspace remains on this PC. Re-pair to resume sync."
            else
                "Disconnected; automatic reconnect is disabled. The OS keyring could not be cleared. Unlock it to remove the saved credential. Local records remain on this PC."
    }

    private fun accept(record: EntityRecord, account: LinkedAccount, acknowledged: String? = null) {
        if (record.kind == "focus_event") {
            focusAudit.accept(record, account)
            return
        }
        if (record.kind == "focus") {
            focusSync.accept(record, account)
            return
        }
        if (record.kind == "reminder") {
            reminderSync.accept(record, account)
            return
        }
        if (record.kind == "timer") {
            val previous = q.base("timer", record.id).executeAsOneOrNull()
            if (record.revision > (previous?.revision ?: 0)) {
                val session = json.decodeFromJsonElement<TimerOperation>(record.payload)
                if (session.id != record.id || session.ownerId != account.accountId)
                    throw SyncFailure("Server returned invalid timer ownership.")
                q.setBase("timer", record.id, record.revision, json.encodeToString(record))
                // Apply terminal metadata only to already-closed local clocks; raw intervals remain
                // intact.
                if (session.status == "STOPPED")
                    database.timeSyncQueries.finishRemotePaused(account.accountId, record.id)
            }
            return
        }
        if (record.kind != "task") return
        taskSync.accept(record, account, acknowledged)
    }

    override suspend fun synchronize() = gate.withLock {
        if (retryLogin) restoreLogin()
        val account = db { binding() } ?: return@withLock
        val credential = token ?: return@withLock
        try {
            suspend fun pull() {
                var pages = 0
                while (true) {
                    val cursor = db { q.binding().executeAsOne().cursor }
                    val reply = transport.pull(account.connection, credential, cursor)
                    if (reply.resetRequired)
                        throw SyncFailure(
                            "Server history was reset. Local work is preserved. Use Recover server snapshot in Server to rebuild synchronization and review differences."
                        )
                    if (
                        reply.cursor < cursor ||
                            reply.cursor > reply.latestCursor ||
                            reply.changes.any { it.cursor <= cursor || it.cursor > reply.cursor }
                    )
                        throw SyncFailure("Server returned an invalid synchronization cursor.")
                    db {
                        reply.changes.forEach { accept(it, account) }
                        q.advanceCursor(reply.cursor)
                    }
                    if (reply.cursor >= reply.latestCursor) break
                    if (reply.cursor == cursor || ++pages >= 100)
                        throw SyncFailure("More server changes remain. Sync again to continue.")
                }
            }
            if (databaseRecoveryPending()) recover(account, credential)
            pull()
            taskTransport.synchronize(account, credential)
            pull()
            reminderSync.synchronize(account, credential)
            pull()
            focusSync.synchronize(account, credential)
            pull()
            timeSync?.synchronize(account, credential)
            focusAudit.synchronize(account, credential)
            inbox.synchronize(account, credential)
            pull()
            db {
                // Local rebalances can touch rows that the server did not mutate. Restore their
                // canonical ranks after uploads, without overwriting any pending/conflicted draft.
                q.allTaskBases().executeAsList().forEach { base ->
                    if (
                        q.entityPending(account.accountId, base.entity_id).executeAsList().isEmpty()
                    ) {
                        val record = json.decodeFromString<EntityRecord>(base.payload)
                        val task = json.decodeFromJsonElement<TaskOperation>(record.payload)
                        q.restoreRank(task.order, account.accountId, task.taskId, task.order)
                        if (database.outboxQueries.changedRows().executeAsOne() != 0L)
                            workspaceVersion++
                    }
                }
                q.synced(now())
            }
            // While two devices are confirming each other, the other one's part is looked for.
            if (deviceTrust?.waiting() == true) refreshTrust(account, credential)
            syncFailed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            syncFailed = true
            if (failure is TransportFailure && failure.status == 401) {
                token = null
                needsAuthorization = true
                message =
                    "Device credential was revoked or expired. Local work is preserved; re-pair to continue."
            }
            throw failure
        }
    }

    override suspend fun resolve(taskId: String, keepLocal: Boolean) = gate.withLock {
        db {
            val account = binding() ?: throw SyncFailure("Connect this workspace first.")
            taskSync.resolve(account, taskId, keepLocal)
        }
    }

    private suspend fun connected(): Pair<LinkedAccount, String> =
        (db { binding() } ?: throw SyncFailure("Pair this workspace first.")) to
            (token ?: throw SyncFailure("Re-pair to connect this workspace."))

    private suspend fun databaseRecoveryPending() = db {
        database.recoveryQueries.state().executeAsOneOrNull() != null
    }

    private suspend fun recover(account: LinkedAccount, credential: String) {
        recovery.recover(account, credential)
        message =
            "Server snapshot recovered. Local history is retained; review any task conflicts before choosing versions."
    }

    override suspend fun rebootstrap() = gate.withLock {
        db { database.inboxQueries.resetCursors() }
        val (a, t) = connected()
        db {
            database.recoveryQueries.clearStage()
            database.recoveryQueries.start()
        }
        recover(a, t)
    }

    override suspend fun logout() = gate.withLock {
        db {
            database.recoveryQueries.lockWorkspace(1)
            database.deviceSettingsQueries.put(SqlTerminalSettings.BOOT_GRANT, "")
            q.setAutoConnect(0)
        }
        val account = db { binding() }
        token = null
        grant = null
        if (account != null) {
            credentials.remove(key(account))
            deviceKeys?.forget(key(account))
        }
        deviceTrust?.reset()
        message =
            "Logged out. This account workspace is locked until re-pairing. Local records are retained."
    }

    override suspend fun loadPausedTimers(more: Boolean) = gate.withLock {
        val (a, t) = connected()
        (timeSync ?: throw SyncFailure("Time synchronization is unavailable in this runtime."))
            .loadPaused(a, t, more)
    }

    override suspend fun finishTimer(id: String) = gate.withLock {
        val (a, t) = connected()
        (timeSync ?: throw SyncFailure("Time synchronization is unavailable in this runtime."))
            .finish(a, t, id)
    }

    override suspend fun resumeTimer(id: String) = gate.withLock {
        val (a, t) = connected()
        (timeSync ?: throw SyncFailure("Time synchronization is unavailable in this runtime."))
            .resume(a, t, id)
    }

    override suspend fun takeTimer() = gate.withLock {
        val (a, t) = connected()
        (timeSync ?: throw SyncFailure("Time synchronization is unavailable in this runtime."))
            .take(a, t)
    }

    override suspend fun reviewTime(segmentId: String) = gate.withLock {
        val (a, t) = connected()
        (timeSync ?: throw SyncFailure("Time synchronization is unavailable in this runtime."))
            .review(a, t, segmentId)
    }

    override suspend fun createPairing(): String = gate.withLock {
        val (a, t) = connected()
        transport.ticket(a.connection, t).code
    }

    override suspend fun confirmPairing(id: String) = gate.withLock {
        val (a, t) = connected()
        transport.confirm(a.connection, t, id)
    }

    override suspend fun revokeDevice(id: String) = gate.withLock {
        val (a, t) = connected()
        val removal = deviceTrust?.removal(a, id, key(a))
        if (removal != null) transport.revokeSigned(a.connection, t, removal)
        else transport.revoke(a.connection, t, id)
        // Removed here is removed for good on this device, whatever the server shows later:
        // its keys are never accepted again and its signatures no longer count (ADR-042).
        if (id != a.deviceId) deviceTrust?.remove(a, id)
        if (id == a.deviceId) {
            token = null
            needsAuthorization = true
            message = "Access revoked. Pair again to resume synchronization."
        }
    }

    override suspend fun devices(): Pair<List<PairedDevice>, List<PairRequest>> = gate.withLock {
        val (a, t) = connected()
        // The reading of the keys comes first and is cleared before anything can fail, so that
        // a list is never shown with what an earlier reading said.
        refreshTrust(a, t)
        val listed = transport.devices(a.connection, t)
        val requests = transport.pending(a.connection, t).map { PairRequest(it.id, it.deviceName) }
        listed.map { PairedDevice(it.id, it.name, it.revoked, deviceTrust?.trustOf(it.id) ?: KeyTrust.UNCONFIRMED, it.seenSecondsAgo) } to requests
    }

    override suspend fun newLinkSecret(): String? = gate.withLock {
        val (a, _) = connected()
        // Only a device with keys of its own can answer for them.
        if (deviceKeys?.held(key(a)) == null) null else deviceTrust?.newLinkSecret()
    }

    override suspend fun dropLinkSecret() = gate.withLock {
        deviceTrust?.dropLinkSecret()
        Unit
    }

    override suspend fun useLinkSecret(secret: String?) = gate.withLock {
        deviceTrust?.pasted(secret)
        Unit
    }

    override suspend fun startKeyComparison(): JoinProgress = gate.withLock {
        val (a, _) = connected()
        if (deviceTrust == null || deviceKeys?.held(key(a)) == null)
            throw SyncFailure("This device has no keys of its own yet. Reconnect it and try again.")
        val number = accountNumber ?: throw SyncFailure("The server did not say this account's ID. Update the server first.")
        joins().start(
            a.connection.endpoint, number, a.deviceId, a.deviceName, false,
            a.connection.certificatePin.takeIf { it.isNotBlank() }, confirming = a,
        )
    }

    override suspend fun keyCheck(): KeyCheck? = gate.withLock { deviceTrust?.check() }

    override suspend fun answerKeyCheck(same: Boolean) = gate.withLock {
        if (deviceTrust?.answer(same) == false)
            throw SyncFailure("That comparison is too old to count. Nothing was confirmed; compare a number again.")
        val account = db { binding() }
        val secret = token
        if (same && account != null && secret != null) refreshTrust(account, secret)
    }

    private fun joins() =
        joins ?: throw SyncFailure("Joining by account ID is unavailable in this runtime.")

    override suspend fun startJoin(
        endpoint: String,
        accountId: AccountId,
        deviceName: String,
        linkGuest: Boolean,
        sessionOnly: Boolean,
    ): JoinProgress = gate.withLock {
        val previous = db { binding() }
        if (previous == null && !linkGuest)
            throw SyncFailure("Confirm linking this workspace and its local records before joining.")
        if (previous != null && previous.connection.endpoint.trimEnd('/') != endpoint.trim().trimEnd('/'))
            throw SyncFailure(
                "This workspace is linked to another server configuration. Open a separate workspace for another server."
            )
        val device = db { database.localDevice() }
        val pending = grant
        if (pending != null) {
            // The credential was issued, but saving it failed; it is issued only once, so it is
            // used again here, like pressing Pair again after a pairing was redeemed.
            if (pending.first.endpoint.trimEnd('/') != endpoint.trim().trimEnd('/'))
                throw SyncFailure("Finish saving the pending pairing credential first.")
            admit(pending.first, previous, device, pending.second, sessionOnly)
            return@withLock JoinProgress(JoinRequestState.ALLOWED, now())
        }
        // A linked workspace signs in again only on the server whose certificate it already trusts.
        // Without a pinned certificate there is nothing to compare, and the key issued after Allow
        // could not be accepted; nothing is sent then.
        val pinned = previous?.connection?.certificatePin
        if (pinned != null && pinned.isBlank())
            throw SyncFailure(
                "Signing in again with the account ID needs a server whose certificate this workspace pins. Use a connection link."
            )
        joins().start(endpoint, accountId, device, deviceName, sessionOnly, pinned).also {
            message = "Waiting for a connected device of this account to answer."
        }
    }

    override suspend fun advanceJoin(): JoinProgress = gate.withLock {
        val advance = joins().advance()
        val progress = advance.progress
        val admission = advance.admission
        // Before the keys are uploaded, so the opening of this device's value goes with them.
        advance.compared?.let { deviceTrust?.exchanged(it.code, it.approverValue, it.opening) }
        if (admission == null && advance.compared != null) {
            // Compared only: the keys stay, and their opening goes to the directory.
            val account = db { binding() }
            val secret = token
            if (account != null && secret != null) publishDeviceKeys(account, secret, admitted = false, persist = true)
        }
        if (admission != null) {
            val previous = db { binding() }
            if (previous != null && !samePin(previous.connection, admission.connection))
                throw SyncFailure(
                    "The server presented a different certificate than the one this workspace trusts. Joining stopped."
                )
            val device = db { database.localDevice() }
            admit(previous?.connection ?: admission.connection, previous, device, admission.reply, admission.sessionOnly)
        }
        progress
    }

    override suspend fun cancelJoin() = gate.withLock { joins().cancel() }

    override suspend fun joinRequests(): List<JoinApproval> = gate.withLock {
        val (a, t) = connected()
        joins().requests(a, t)
    }

    override suspend fun answerJoin(id: String) = gate.withLock {
        val (a, t) = connected()
        joins().answer(a, t, id)
    }

    override suspend fun joinWarning(): String? = gate.withLock { joins?.takeWarning() }

    override suspend fun allowJoin(id: String) = gate.withLock {
        val (a, t) = connected()
        joins().allow(a, t, id)
    }

    override suspend fun declineJoin(id: String) = gate.withLock {
        val (a, t) = connected()
        joins().decline(a, t, id)
    }

    /** Older servers send no number; a malformed one is not shown. */
    private fun number(digits: String) = runCatching { AccountId(digits) }.getOrNull()

    private fun samePin(first: ServerConnection, second: ServerConnection) =
        first.certificatePin.replace(":", "").lowercase() == second.certificatePin.replace(":", "").lowercase()

    private companion object {
        const val ANNOUNCE_RETRY_MILLIS = 60_000L
    }
}
