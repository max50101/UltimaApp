import Foundation
import Network

// A route change is a hint to establish a new connection, never proof of server access.
enum NetworkRoute: Equatable, Sendable {
    case checking, offline, available(Set<Int>)

    init(_ path: NWPath) {
        guard path.status != .unsatisfied else { self = .offline; return }
        self = .available(Set(path.availableInterfaces.filter { path.usesInterfaceType($0.type) }.map(\.index)))
    }

    var offline: Bool { self == .offline }
}

struct AccountDevice: Decodable, Identifiable, Equatable {
    let id: UUID
    let name: String
    let revoked: Bool
    let seenSecondsAgo: Int64?

    enum Activity: Equatable {
        case online, offline, unknown
    }

    var activity: Activity { activity(after: 0) }

    func age(after elapsed: Int64) -> Int64? {
        guard !revoked, let age = seenSecondsAgo, age >= 0 else { return nil }
        return age + min(max(0, elapsed), Int64.max - age)
    }

    func activity(after elapsed: Int64) -> Activity {
        guard let age = age(after: elapsed) else { return .unknown }
        return age < 45 ? .online : .offline
    }

    func presence(after elapsed: Int64) -> String {
        guard let seconds = age(after: elapsed) else { return "Activity unknown" }
        if seconds < 45 { return "Online" }
        if seconds < 60 { return "Offline · Last seen under a minute ago" }
        if seconds < 3600 { return "Offline · Last seen \(seconds / 60) min ago" }
        if seconds < 86400 { return "Offline · Last seen \(seconds / 3600) h ago" }
        return "Offline · Last seen \(seconds / 86400) d ago"
    }
}

// Server presence and a verified peer identity are independent. In particular,
// a matching name never grants access to the terminal viewer.
struct DeviceDirectory {
    let sampledAt = ContinuousClock.now
    let local: AccountDevice
    let others: [AccountDevice]
    let verified: AccountDevice?
    let verifiedIDs: Set<UUID>

    func computer(_ id: UUID?) -> AccountDevice? {
        guard let id else { return verified }
        return others.first { $0.id == id && verifiedIDs.contains(id) }
    }

    init(devices: [AccountDevice], localID: UUID, verifiedID: UUID?, additional: Set<UUID> = []) throws {
        guard Set(devices.map(\.id)).count == devices.count,
              let current = devices.first(where: { $0.id == localID }) else { throw DirectoryError.invalid }
        guard !current.revoked else { throw DirectoryError.revoked }
        local = current
        others = devices.filter { !$0.revoked && $0.id != localID }.sorted {
            if $0.name == $1.name { return $0.id.uuidString < $1.id.uuidString }
            return $0.name.localizedStandardCompare($1.name) == .orderedAscending
        }
        let trusted = additional.union([verifiedID].compactMap { $0 }).intersection(others.map(\.id))
        verifiedIDs = trusted
        verified = others.first { $0.id == verifiedID } ?? others.first { trusted.contains($0.id) }
    }

    enum DirectoryError: Error { case invalid, revoked }
}

struct SharedTerminal: Decodable, Identifiable, Hashable {
    let sourceDeviceId: String
    let sessionId: String
    let sourceName: String
    let title: String
    let cols: Int
    let rows: Int
    var input: Bool?
    var id: String { sourceDeviceId + "/" + sessionId }
}

// Keep only tab metadata in memory, scoped to the current enrollment.
struct TerminalHistory {
    private(set) var tabs: [SharedTerminal] = []
    var last: SharedTerminal? { tabs.last }
    private var lastApp: SharedApp?
    var recent: ViewerTarget? { lastApp.map(ViewerTarget.app) ?? last.map(ViewerTarget.terminal) }

    // A terminal and an app may share an identifier, even on the same host.
    var sessions: [ViewerTarget] {
        var items = tabs.reversed().map(ViewerTarget.terminal)
        if let lastApp { items.insert(.app(lastApp), at: 0) }
        return items
    }

    mutating func forget(_ target: ViewerTarget) {
        switch target {
        case .terminal(let terminal): withdrawn(terminal)
        case .app(let app): withdrawnApp(app)
        }
    }

    mutating func forgetComputer(_ id: UUID) {
        if lastApp?.sourceDeviceId == id.wireID { lastApp = nil }
        tabs.removeAll { $0.sourceDeviceId == id.wireID }
    }

    func verifiedSession(_ target: ViewerTarget, in directory: DeviceDirectory) -> ViewerTarget? {
        guard let host = UUID(uuidString: target.sourceDeviceId),
              directory.verifiedIDs.contains(host) else { return nil }
        return sessions.first { $0.id == target.id }
    }

    mutating func viewed(_ app: SharedApp, verifiedID: UUID?) {
        guard let verifiedID, app.sourceDeviceId == verifiedID.wireID else { return }
        lastApp = app
    }

    mutating func reconcileApps(_ apps: [SharedApp], computer: UUID?) {
        guard let lastApp, lastApp.sourceDeviceId == computer?.wireID else { return }
        self.lastApp = apps.first { $0.id == lastApp.id }
    }

    mutating func withdrawnApp(_ app: SharedApp) {
        if lastApp?.id == app.id { lastApp = nil }
    }

    static func validTitle(_ text: String) -> Bool {
        let trimmed = text.trimmingCharacters(in: .whitespaces)
        return (1...80).contains(trimmed.utf16.count) &&
            !trimmed.unicodeScalars.contains(where: CharacterSet.controlCharacters.union(.newlines).contains)
    }

    mutating func viewed(_ terminal: SharedTerminal, verifiedID: UUID?) {
        guard let verifiedID, terminal.sourceDeviceId == verifiedID.wireID else { return }
        tabs.removeAll { $0.id == terminal.id }
        lastApp = nil
        tabs.append(terminal)
    }

    mutating func reconcile(_ sources: [SharedTerminal], computer: UUID? = nil) {
        tabs = tabs.compactMap { previous in
            if let computer, previous.sourceDeviceId != computer.wireID { return previous }
            return sources.first { $0.id == previous.id }
        }
    }

    mutating func retainVerified(_ devices: Set<UUID>) {
        let trusted = Set(devices.map(\.wireID))
        if let lastApp, !trusted.contains(lastApp.sourceDeviceId) { self.lastApp = nil }
        tabs.removeAll { !trusted.contains($0.sourceDeviceId) }
    }

    mutating func withdrawn(_ terminal: SharedTerminal?) {
        guard let terminal else { return }
        tabs.removeAll { $0.id == terminal.id }
    }
}

struct SharedApp: Decodable, Identifiable, Hashable {
    let sourceDeviceId: String
    let screenId: String
    let title: String
    let width: Int
    let height: Int
    var control: Bool?
    var id: String { sourceDeviceId + "/" + screenId }
}

enum ViewerTarget: Equatable, Identifiable {
    case terminal(SharedTerminal)
    case app(SharedApp)

    var id: String {
        switch self {
        case .terminal(let terminal): "terminal/" + terminal.id
        case .app(let app): "app/" + app.id
        }
    }

    var sourceDeviceId: String {
        switch self {
        case .terminal(let terminal): terminal.sourceDeviceId
        case .app(let app): app.sourceDeviceId
        }
    }

    var streamID: String {
        switch self {
        case .terminal(let terminal): terminal.sessionId
        case .app(let app): app.screenId
        }
    }

    var title: String {
        switch self {
        case .terminal(let terminal): terminal.title
        case .app(let app): app.title
        }
    }

    var isVideo: Bool {
        if case .app = self { return true }
        return false
    }
}
