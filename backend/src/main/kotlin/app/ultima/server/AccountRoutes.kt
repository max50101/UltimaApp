package app.ultima.server

import app.ultima.server.files.BlobStore
import app.ultima.server.http.RequestContext
import app.ultima.server.http.accountJoinRoutes
import app.ultima.server.http.fileRoutes
import app.ultima.server.http.fileSharingRoutes
import app.ultima.server.http.identityRoutes
import app.ultima.server.http.inboxRoutes
import app.ultima.server.http.syncRoutes
import app.ultima.server.http.terminalRoutes
import app.ultima.server.http.timeRoutes
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/** Composition root: adapters are created here, never inside individual request handlers. */
fun Application.accountRoutes(store: PgStore, blobs: BlobStore? = null) {
    val context = RequestContext(store)
    val identities = IdentityService(store)
    val sync = SyncService(store)
    val time = TimeService(store)
    val inbox = InboxService(store)
    val files = blobs?.let { FileService(store, it) }
    startInboxCleanup(InboxRetention(store, blobs))
    val terminals =
        TerminalRelay { principal ->
            identities.devices(principal).filterNot { it.revoked }.associate { it.id to it.name }
        }
    startTerminalRelay(terminals)
    routing {
        route("/v1") {
            identityRoutes(context, identities, store, terminals::drop)
            accountJoinRoutes(context, AccountJoinService(store), store, terminals::drop)
            terminalRoutes(context, terminals)
            syncRoutes(context, sync)
            timeRoutes(context, time)
            inboxRoutes(context, inbox)
            if (files != null) {
                fileRoutes(context, files)
                fileSharingRoutes(context, FileSharingService(store, blobs), files)
            }
        }
    }
}

/** Revalidates open terminal streams every minute and ends them all when the server stops. */
private fun Application.startTerminalRelay(relay: TerminalRelay, intervalMillis: Long = 60_000) {
    val worker =
        launch(CoroutineName("terminal-relay")) {
            while (isActive) {
                delay(intervalMillis)
                try {
                    relay.revalidate()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    environment.log.warn(
                        "Terminal stream revalidation will retry: ${failure.javaClass.simpleName}"
                    )
                }
            }
        }
    monitor.subscribe(ApplicationStopping) {
        worker.cancel()
        runBlocking { relay.closeAll() }
    }
}
