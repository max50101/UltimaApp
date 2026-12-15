package app.ultima.platform.desktop

import app.ultima.domain.*
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import kotlin.test.*

class NativeNotificationsTest {
    /** Explicit local integration check; CI without a graphical session skips it. */
    @Test fun submitsThroughTheRealDesktopNotificationService() = runBlocking {
        assumeTrue(System.getenv("ULTIMA_NATIVE_NOTIFICATION_TEST") == "true")
        val adapter = LinuxNotifications()
        assertTrue(adapter.availability().available)
        val reminder = Reminder("native-test", "test-task", "Ultima reminder check", System.currentTimeMillis(),
            "Notification service test", "local", "native-test", ReminderStatus.DISPATCHING, 1, 1)
        assertTrue(adapter.submit(reminder).accepted)
        assertTrue(adapter.connection("Ultima notification test").accepted)
    }
}