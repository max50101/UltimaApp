package app.ultima.server

import java.sql.Connection
import java.sql.ResultSet

fun Connection.execute(sql: String, vararg values: Any?): Int = prepareStatement(sql).use { statement ->
    values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
    statement.queryTimeout = 10
    statement.executeUpdate()
}

fun <T> Connection.rows(sql: String, vararg values: Any?, read: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
        statement.queryTimeout = 10
        statement.executeQuery().use { result ->
            buildList {
                while (result.next()) add(read(result))
            }
        }
    }
