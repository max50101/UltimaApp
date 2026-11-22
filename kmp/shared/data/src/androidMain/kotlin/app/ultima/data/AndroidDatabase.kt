package app.ultima.data
import android.content.Context
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.ultima.data.db.UltimaDatabase
private val schema = object : app.cash.sqldelight.db.SqlSchema<app.cash.sqldelight.db.QueryResult.Value<Unit>> by UltimaDatabase.Schema {
 override fun create(driver: app.cash.sqldelight.db.SqlDriver) = UltimaDatabase.Schema.migrate(driver, 0, version)
}
fun openAndroidDatabase(context: Context) = AndroidSqliteDriver(schema, context.applicationContext, "ultima.db")
