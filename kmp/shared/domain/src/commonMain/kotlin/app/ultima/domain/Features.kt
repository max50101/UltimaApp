package app.ultima.domain

/**
 * Which destinations this device hides from its menu. The choice belongs to the device: it is never
 * synchronized through the account and never enters the outbox. Hiding changes visibility only; the
 * feature's data and background work are untouched.
 */
interface FeatureVisibility {
    suspend fun hidden(): Set<String>

    suspend fun setHidden(name: String, hidden: Boolean)

    suspend fun showAll()
}
