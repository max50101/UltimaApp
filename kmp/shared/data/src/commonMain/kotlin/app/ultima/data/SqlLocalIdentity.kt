package app.ultima.data

import app.ultima.data.db.UltimaDatabase
import kotlin.uuid.Uuid

internal fun UltimaDatabase.localOwner(): String {
    tasksQueries.insertIdentity(Uuid.random().toString())
    return tasksQueries.identity().executeAsOne()
}

internal fun UltimaDatabase.localDevice(): String {
    timeQueries.insertDevice(Uuid.random().toString())
    return timeQueries.localDevice().executeAsOne()
}
