package app.ultima.server

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import java.util.UUID
import kotlinx.coroutines.*

/** Immediate first sweep, then bounded batches; application shutdown cancels this child job. */
internal fun Application.startInboxCleanup(
    retention: InboxRetention,
    intervalMillis: Long = 60_000,
): Job {
    require(intervalMillis > 0)
    val worker =
        launch(Dispatchers.IO + CoroutineName("inbox-cleanup")) {
            var after: UUID? = null
            while (isActive) {
                try {
                    val batch = retention.sweep(after)
                    after = batch.next
                    if (batch.failures > 0)
                        environment.log.warn(
                            "Inbox cleanup: ${batch.failures} operations will retry."
                        )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    environment.log.warn(
                        "Inbox cleanup will retry: ${failure.javaClass.simpleName}"
                    )
                }
                delay(intervalMillis)
            }
        }
    monitor.subscribe(ApplicationStopping) { worker.cancel() }
    return worker
}
