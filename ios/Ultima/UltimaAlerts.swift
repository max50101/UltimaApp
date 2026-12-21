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
        didSet {
            UserDefaults.standard.set(codexTurns, forKey: "alerts.codexTurns")
            if !codexTurns { forgetWatch() }
            schedule()
        }
    }
    private var watch = UserDefaults.standard.data(forKey: "alerts.projectWatch")
        .flatMap { try? JSONDecoder().decode(ProjectWatch.self, from: $0) }
    private var checkingActivity = false

    func forgetWatch() {
        watch = nil
        UserDefaults.standard.removeObject(forKey: "alerts.projectWatch")
    }

    var watchingProject: Bool { (watch?.expires ?? .distantPast) > Date() }

    func watching(_ session: String) -> Bool {
        guard let watch else { return false }
        return watch.session.wireID == session && watch.expires > Date()
    }

    func observeProject(_ counters: ProjectActivity, owner: UUID, host: UUID, session: UUID, live: Bool) {
        guard enabled, codexTurns else { return }
        let old = watch
        let same = old?.owner == owner && old?.host == host && watching(session.wireID)
        if !live && !same { return }
        if same, let old {
            if let message = counters.message(since: old.counters, codex: codexTurns, images: files) { post(message) }
            if counters == old.counters && (!live || old.expires.timeIntervalSinceNow > 23 * 3600) { return }
        }
        let expiry = live ? Date().addingTimeInterval(86400) : old?.expires ?? Date()
        watch = ProjectWatch(owner: owner, host: host, session: session, counters: counters, expires: expiry)
        UserDefaults.standard.set(try? JSONEncoder().encode(watch), forKey: "alerts.projectWatch")
        if !same { schedule() }
    }

    func checkActivity() async {
        guard enabled, codexTurns, !checkingActivity, let target = watch else { return }
        guard target.expires > Date() else { forgetWatch(); return }
        checkingActivity = true
        defer { checkingActivity = false }
        do {
            let counters = try await TerminalStream().checkActivity(target)
            guard !Task.isCancelled, target == watch else { return }
            observeProject(counters, owner: target.owner, host: target.host, session: target.session, live: false)
        } catch StartError.denied {
            if target == watch { forgetWatch() }
        } catch {
            // An offline computer or a delayed background refresh leaves the previous baseline intact.
        }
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
        forgetWatch()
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
        if let watch, watch.owner != directory.local.id || !directory.verifiedIDs.contains(watch.host) {
            forgetWatch()
        }
        guard enabled, desktops else { return }
        let previous = history
        if let message = history.desktops(directory) { post(message) }
        if previous != history { save() }
    }

    private func schedule() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: Self.refreshID)
        issue = nil
        guard enabled, desktops || files || (codexTurns && watch != nil) else { return }
        let request = BGAppRefreshTaskRequest(identifier: Self.refreshID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 900)
        do { try BGTaskScheduler.shared.submit(request) }
        catch { issue = "Background refresh unavailable. Checks will continue while Ultima is open." }
    }

    func backgroundRefresh() async {
        await checkPermission()
        schedule()
        guard enabled else { return }
        await checkActivity()
        if desktops && !Task.isCancelled { await checkDesktops() }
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
                    if alerts.watchingProject {
                        Label("Watching the last project chat", systemImage: "bell.badge")
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                } footer: {
                    Text("Desktop and Inbox checks run while Ultima is open and when iOS allows background refresh. For commands, choose Run & notify in Draft mode and keep the terminal open. Open a writable Codex chat from Projects to watch it for up to 24 hours. Ultima checks the last watched chat when iOS allows background refresh. Keep the computer running. Enable file alerts for new screenshots too.")
                }
            }
            .navigationTitle("Notifications")
            .toolbar { Button("Done") { dismiss() } }
            .task(id: phase) { if phase == .active { await alerts.checkPermission() } }
        }
    }
}
