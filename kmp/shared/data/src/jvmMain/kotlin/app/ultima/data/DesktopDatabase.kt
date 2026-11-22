package app.ultima.data

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.ultima.data.db.UltimaDatabase
import java.nio.file.Path

/** Caller owns the driver. Failed migrations propagate without deleting the database. */
fun openDesktopDatabase(path: Path): JdbcSqliteDriver {
    val driver = JdbcSqliteDriver("jdbc:sqlite:${path.toAbsolutePath()}")
    try {
        val version =
            driver
                .executeQuery(
                    null,
                    "PRAGMA user_version",
                    { cursor ->
                        app.cash.sqldelight.db.QueryResult.Value(
                            if (cursor.next().value) cursor.getLong(0)!! else 0L
                        )
                    },
                    0,
                )
                .value
        object : app.cash.sqldelight.TransacterImpl(driver) {}.transaction {
            if (version == 0L)
                UltimaDatabase.Schema.migrate(driver, 0, UltimaDatabase.Schema.version)
            else {
                check(version <= UltimaDatabase.Schema.version) { "Database requires a newer app" }
                UltimaDatabase.Schema.migrate(driver, version, UltimaDatabase.Schema.version)
            }
            driver.execute(null, "PRAGMA user_version = ${UltimaDatabase.Schema.version}", 0)
        }
        return driver
    } catch (failure: Throwable) {
        driver.close()
        throw failure
    }
}
