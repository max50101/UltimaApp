package app.ultima.desktop

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.*
import app.ultima.data.db.UltimaDatabase
import app.ultima.domain.*
import app.ultima.platform.desktop.*
import app.ultima.presentation.*
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlinx.coroutines.*

/** Owns partial-open cleanup as well as normal close; no resource escapes a cancelled open. */
internal class DesktopResources(
    val directory: Path,
    val database: JdbcSqliteDriver,
    val transport: DesktopSyncTransport,
    private val lock: FileLock,
    private val channel: FileChannel,
) {
    fun restoreRoutes() {
        val settings = UltimaDatabase(database).deviceSettingsQueries
        settings.all().executeAsList().filter { it.name.startsWith(VPN_PREFIX) }.forEach {
            transport.restoreVpn(it.name.removePrefix(VPN_PREFIX), it.value_)
        }
    }

    fun close() {
        var failure: Throwable? = null
        for (close in
            listOf<() -> Unit>(transport::close, database::close, lock::release, channel::close)) {
            try {
                close()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        const val VPN_PREFIX = "server.vpn."

        fun open(requested: Path): DesktopResources {
            val directory = Files.createDirectories(requested).toRealPath()
            val channel =
                FileChannel.open(
                    directory.resolve("ultima.lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
            var lock: FileLock? = null
            var database: JdbcSqliteDriver? = null
            try {
                lock =
                    try {
                        channel.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                if (lock == null) throw WorkspaceAlreadyOpen()
                database = openDesktopDatabase(directory.resolve("ultima.db"))
                return DesktopResources(directory, database, DesktopSyncTransport(), lock, channel)
            } catch (failure: Throwable) {
                for (close in
                    listOf<() -> Unit>(
                        { database?.close() },
                        { lock?.release() },
                        channel::close,
                    )) {
                    try {
                        close()
                    } catch (cleanup: Throwable) {
                        failure.addSuppressed(cleanup)
                    }
                }
                throw failure
            }
        }
    }
}
