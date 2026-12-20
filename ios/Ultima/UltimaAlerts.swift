import BackgroundTasks
import SwiftUI
import UserNotifications

@Observable @MainActor
final class UltimaAlerts: NSObject, UNUserNotificationCenterDelegate {
    static let shared = UltimaAlerts()
    nonisolated static let refreshID = "app.ultima.UltimaDemo.refresh"
    private let center = UNUserNotificationCenter.current()
    private let historyKey = "alerts.history"
    private var history = UserDefaults.standard.data(forKey: "alerts.history")
        .flatMap { try? JSONDecoder().decode(AlertHistory.self, from: $0) } ?? AlertHistory()
    private(set) var enabled = UserDefaults.standard.bool(forKey: "alerts.enabled")
    private(set) var denied = false
    private(set) var issue: String?
    var reminders = UserDefaults.standard.object(forKey: "alerts.reminders") as? Bool ?? true {
        didSet { UserDefaults.standard.set(reminders, forKey: "alerts.reminders") }
    }
    var codexTurns = UserDefaults.standard.bool(forKey: "alerts.codexTurns") {
        didSet { UserDefaults.standard.set(codexTurns, forKey: "alerts.codexTurns") }
    }
    var commands = UserDefaults.standard.object(forKey: "alerts.commands") as? Bool ?? true {
        didSet { UserDefaults.standard.set(commands, forKey: "alerts.commands") }
    }
    var desktops = UserDefaults.standard.object(forKey: "alerts.desktops") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(desktops, forKey: "alerts.desktops")
            history.resetDesktops()
            save()
            schedule()
        }
    }
    var files = UserDefaults.standard.object(forKey: "alerts.files") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(files, forKey: "alerts.files")
            history.resetInbox()
            save()
            schedule()
        }
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter,
        willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    func checkPermission() async {
        let status = await center.notificationSettings().authorizationStatus
        denied = status == .denied
        if enabled && (denied || status == .notDetermined) { disable() }
    }

    func enable() async {
        do {
            enabled = try await center.requestAuthorization(options: [.alert, .sound])
            UserDefaults.standard.set(enabled, forKey: "alerts.enabled")
            await checkPermission()
            schedule()
        } catch { issue = "Couldn’t request notifications. Try again in Settings." }
    }

    func disable() {
        enabled = false
        UserDefaults.standard.set(false, forKey: "alerts.enabled")
        history = AlertHistory()
        UserDefaults.standard.removeObject(forKey: historyKey)
        center.removeAllDeliveredNotifications()
        schedule()
    }

    private func save() {
        UserDefaults.standard.set(try? JSONEncoder().encode(history), forKey: historyKey)
    }

    func post(_ message: String) {
        guard enabled else { return }
        let content = UNMutableNotificationContent()
        content.title = "Ultima"
        content.body = message
        content.sound = .default
        center.add(UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)) { error in
            if error != nil { Task { @MainActor in self.issue = "Couldn’t deliver a notification." } }
        }
    }

    func transfer(_ message: String) {
        if files { post(message) }
    }

    func observe(_ directory: DeviceDirectory) {
        guard enabled, desktops else { return }
        let previous = history
        if let message = history.desktops(directory) { post(message) }
        if previous != history { save() }
    }

    private func schedule() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
        issue = nil
        guard enabled, desktops || files else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.refreshID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 900)
        do { try BGTaskScheduler.shared.submit(request) }
        catch { issue = "Background refresh unavailable. Checks will continue while Ultima is open." }
    }

    func backgroundRefresh() async {
        await checkPermission()
        schedule()
        guard enabled, desktops || files else { return }
        if desktops { await checkDesktops() }
        if files, !Task.isCancelled, let account = try? await PairingClient().load() {
            await checkInbox(account.identity.deviceId)
        }
    }

    func checkDesktops() async {
        let client = PairingClient()
        guard let account = try? await client.load(),
              let directory = try? await client.devices(for: account), !Task.isCancelled else { return }
        observe(directory)
    }

    func checkInbox(_ device: UUID) async {
        guard enabled, files,
              let inbox = try? await PairingClient().inbox(for: device),
              let items = try? await inbox.list(), !Task.isCancelled, enabled, files else { return }
        let previous = history
        let count = history.arrivals(items.map(\.id), device: device)
        if previous != history { save() }
        if count > 0 { post(count == 1 ? "A new file is in your Inbox." : "\(count) new files are in your Inbox.") }
    }
}

struct NotificationPreferencesView: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @Environment(\.scenePhase) private var phase
    @Bindable private var alerts = UltimaAlerts.shared

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    if alerts.denied {
                        Button("Open notification settings") {
                            if let url = URL(string: UIApplication.openNotificationSettingsURLString) { openURL(url) }
                        }
                    } else if alerts.enabled {
                        Button("Send test notification") { alerts.post("Notifications are working.") }
                        Button("Turn off notifications", role: .destructive) { alerts.disable() }
                    } else {
                        Button("Enable notifications") { Task { await alerts.enable() } }
                    }
                    if let issue = alerts.issue { Text(issue).foregroundStyle(.secondary) }
                } footer: {
                    Text("Alerts hide command text, output, device names and filenames.")
                }
                Section {
                    Toggle("Desktop online or offline", isOn: $alerts.desktops)
                    Toggle("Inbox and file transfers", isOn: $alerts.files)
                    Toggle("Task reminders", isOn: $alerts.reminders)
                    Toggle("Watched commands", isOn: $alerts.commands)
                    Toggle("Codex turn completed", isOn: $alerts.codexTurns)
                } footer: {
                    Text("Desktop and Inbox checks run while Ultima is open and when iOS allows background refresh. For commands, choose Run & notify in Draft mode and keep the terminal open. For Codex alerts, keep the live project chat open in Ultima. Alerts hide chat text.")
                }
            }
            .navigationTitle("Notifications")
            .toolbar { Button("Done") { dismiss() } }
            .task(id: phase) { if phase == .active { await alerts.checkPermission() } }
        }
    }
}
