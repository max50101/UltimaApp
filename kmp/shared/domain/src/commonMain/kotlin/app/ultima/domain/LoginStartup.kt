package app.ultima.domain

data class LoginStartupState(val available: Boolean, val enabled: Boolean, val message: String)

/** Opening the app at login is a per-user desktop setting that only an explicit action changes. */
interface LoginStartup {
    fun state(): LoginStartupState

    fun set(enabled: Boolean): LoginStartupState
}
