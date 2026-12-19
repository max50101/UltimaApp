import Foundation
import Observation
import UserNotifications

@Observable @MainActor
final class TaskBoardStore {
    private(set) var state: TaskLedger
    private(set) var busy = false
    private(set) var connection = "Waiting to sync"
    var error: String?
    private let file: URL?
    private let client = PairingClient()
    private(set) var active = true
    static let blockedDeviceKey = "tasks.blockedDevice"

    func lock() {
        UserDefaults.standard.set(state.device, forKey: Self.blockedDeviceKey)
        invalidate()
        state = TaskLedger(account: state.account, device: state.device)
        connection = "Device access changed. Check Home."
    }
    private var again = false
    private var reminderPass: Task<Void, Never>?

    init(account: String, device: String, temporary: Bool = false) throws {
        var ledger = TaskLedger(account: account, device: device)
        if temporary {
            file = nil
            connection = "Local demo · Changes last until the app closes"
        } else {
            var directory = URL.applicationSupportDirectory.appending(path: "TaskBoards", directoryHint: .isDirectory)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            var options = URLResourceValues()
            options.isExcludedFromBackup = true
            try directory.setResourceValues(options)
            let url = directory.appending(path: "\(account)-\(device).json")
            if FileManager.default.fileExists(atPath: url.path) {
                ledger = try JSONDecoder().decode(TaskLedger.self, from: Data(contentsOf: url))
                guard ledger.account == account, ledger.device == device else { throw BoardFault.storage }
            }
            file = url
        }
        state = ledger
    }

    var demo: Bool { file == nil }

    func invalidate() {
        active = false
        reminderPass?.cancel()
        UNUserNotificationCenter.current().removePendingNotificationRequests(
            withIdentifiers: state.reminders.map(\.notificationID))
    }

    private func commit(_ update: (inout TaskLedger) throws -> Void) throws {
        guard active else { throw CancellationError() }
        var copy = state
        try update(&copy)
        if let file {
            do {
                try JSONEncoder().encode(copy).write(to: file, options: [.atomic, .completeFileProtection])
            } catch { throw BoardFault.storage }
        }
        state = copy
    }

    @discardableResult
    func change(_ update: (inout TaskLedger) throws -> Void) -> Bool {
        do {
            try commit { ledger in
                try update(&ledger)
                if demo { ledger.timer.advanceDemo() }
            }
            reconcileReminders()
            Task { await sync() }
            return true
        } catch BoardFault.stale {
            error = "This item changed. Reopen it before saving."
        } catch { self.error = "Couldn’t save changes on this iPhone." }
        return false
    }

    func sync() async {
        guard active, !demo else { return }
        guard !busy else { again = true; return }
        busy = true
        defer {
            busy = false
            if again {
                again = false
                Task { await sync() }
            }
        }
        do {
            guard let saved = try await client.load(), saved.identity.accountId.wireID == state.account,
                  saved.identity.deviceId.wireID == state.device else { throw PairingError.identity }
            let account = try await client.verify(saved, secret: nil, publish: false)
            try await pull(account)
            for edit in state.pending where !state.conflicts.contains(edit.entity) {
                do {
                    let result: BoardReply = try await send(account, "sync/push", body: edit.request())
                    try commit { try $0.acknowledge(result, edit: edit) }
                } catch PairingError.rejected {
                    try commit { $0.conflicts.insert(edit.entity) }
                }
            }
            if !state.receipts.isEmpty || !state.scheduled.isEmpty { reconcileReminders() }
            try await syncTimer(account)
            connection = "Synced"
        } catch PairingError.revoked, PairingError.identity, PairingError.changed {
            lock()
        } catch BoardFault.storage {
            connection = "Unlock iPhone and check available storage."
        } catch is CancellationError {
            return
        } catch {
            connection = "Sync unavailable · Changes saved on iPhone"
        }
    }

    private func send<T: Decodable>(_ account: Enrollment, _ path: String, body: Data? = nil,
                                    cursor: String? = nil) async throws -> T {
        try Task.checkCancellation()
        guard active else { throw CancellationError() }
        let query = cursor.map { [URLQueryItem(name: "cursor", value: $0)] } ?? []
        let data = try await client.request(account.origin, pin: account.pin, path: "v1/" + path,
                                            token: account.credential, json: body, query: query)
        return try JSONDecoder().decode(T.self, from: data)
    }

    private func pull(_ account: Enrollment) async throws {
        while true {
            let page: BoardPage = try await send(account, "sync/pull", cursor: String(state.cursor))
            if !page.changes.isEmpty || page.resetRequired { try commit { try $0.apply(page) } }
            if !page.resetRequired && state.cursor == page.latestCursor { return }
            if page.changes.isEmpty && !page.resetRequired { throw BoardFault.invalid }
        }
    }

    private func flushUploads(_ account: Enrollment) async throws {
        struct Ack: Decodable { let operationId: String }
        while let body = state.timer.uploads.first {
            let ack: Ack = try await send(account, "time/upload", body: body)
            guard try JSONDecoder().decode(Ack.self, from: body).operationId == ack.operationId else {
                throw BoardFault.invalid
            }
            try commit { $0.timer.uploads.removeFirst() }
        }
    }

    private func syncTimer(_ account: Enrollment) async throws {
        // Upload frozen evidence before claiming its segment, including after a lost response.
        for _ in 0..<4 {
            try await flushUploads(account)
            let action = state.timer.command
            if let action {
                do {
                    let _: AccountTimer = try await send(account, "time/command", body: JSONEncoder().encode(action))
                } catch PairingError.rejected {
                    try commit {
                        if action.action == "claim", $0.timer.local?.status == "RUNNING" {
                            try $0.timer.close(stop: false)
                        }
                        $0.timer.command = nil
                        $0.timer.warning = "The timer changed on another device. Check its current state."
                    }
                }
            }
            let overview: TimeOverview = try await send(account, "time/state")
            // An explicit action queued while fetching state must be sent first.
            if let pending = state.timer.command, pending.commandId != action?.commandId { continue }
            guard state.timer.needsCheckpoint(overview) else { break }
            try commit {
                $0.timer.provisional = overview.provisionalMillis
                try $0.timer.reconcile(overview.authority, device: $0.device)
                if $0.timer.local != nil && (action == nil || $0.timer.local?.status != "RUNNING") {
                    try $0.timer.checkpoint(account: $0.account, device: $0.device)
                }
            }
            try await flushUploads(account)
            if state.timer.command == nil { break }
        }
        var rows: [PausedSession] = []
        var cursor: String?
        repeat {
            let page: PausedPage = try await send(account, "time/paused", cursor: cursor)
            rows += page.sessions
            guard page.nextCursor == nil || page.nextCursor != cursor else { throw BoardFault.invalid }
            cursor = page.nextCursor
        } while cursor != nil
        if rows != state.timer.paused { try commit { $0.timer.paused = rows } }
    }

    func reconcileReminders() {
        reminderPass?.cancel()
        reminderPass = Task { await schedule() }
    }

    private func schedule() async {
        guard active, !demo else { return }
        let center = UNUserNotificationCenter.current()
        let alerts = UltimaAlerts.shared
        let pending = await center.pendingNotificationRequests().map(\.identifier).filter { $0.hasPrefix("task.") }
        let delivered = Set(await center.deliveredNotifications().map(\.request.identifier))
        guard active, !Task.isCancelled else { return }
        let items = alerts.enabled && alerts.reminders ? Array(state.reminders.prefix(60)) : []
        let wanted = Set(items.map(\.notificationID))
        center.removePendingNotificationRequests(withIdentifiers: pending.filter { !wanted.contains($0) })
        if !state.scheduled.isSubset(of: wanted) {
            do { try commit { $0.scheduled.formIntersection(wanted) } } catch { return }
        }
        for var item in items where !pending.contains(item.notificationID) {
            guard active, !Task.isCancelled else { return }
            // The user may already have dismissed a delivered alert. Submission
            // refers to iOS accepting the request, never proof the user saw it.
            if delivered.contains(item.notificationID) ||
                (item.date <= .now && state.scheduled.contains(item.notificationID)) {
                item.status = "SUBMITTED"
                item.attempts += 1
                do { try commit { $0.queue(item) } } catch { return }
                continue
            }
            let content = UNMutableNotificationContent()
            content.title = "Ultima"
            content.body = "A task reminder is due. Open Tasks to review it."
            content.sound = .default
            let delay = item.date.timeIntervalSinceNow
            let trigger = delay > 0 ? UNTimeIntervalNotificationTrigger(timeInterval: max(1, delay), repeats: false) : nil
            do {
                try await center.add(UNNotificationRequest(identifier: item.notificationID, content: content, trigger: trigger))
                guard active, !Task.isCancelled else { return }
                if delay <= 0 {
                    item.status = "SUBMITTED"
                    item.attempts += 1
                    try commit { $0.queue(item) }
                } else {
                    try commit { $0.scheduled.insert(item.notificationID) }
                }
            } catch { self.error = "Couldn’t schedule a task reminder. Check notification settings." }
        }
    }
}
