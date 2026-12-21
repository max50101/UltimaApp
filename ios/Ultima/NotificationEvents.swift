import CryptoKit
import Foundation

// Persist only opaque identifiers and presence. A new enrollment starts silently.
struct AlertHistory: Codable, Equatable {
    private var owner: Data?
    private var presence: [Data: Bool] = [:]
    private var inbox: Set<Data>?

    private static func key(_ id: UUID) -> Data {
        Data(SHA256.hash(data: Data(id.uuidString.utf8)))
    }

    private mutating func select(_ device: UUID) {
        let key = Self.key(device)
        if key != owner { self = AlertHistory(owner: key) }
    }

    mutating func desktops(_ directory: DeviceDirectory) -> String? {
        select(directory.local.id)
        var current: [Data: Bool] = [:]
        var changes = Set<Bool>()
        for device in directory.others where directory.verifiedIDs.contains(device.id) {
            let key = Self.key(device.id)
            guard device.activity != .unknown else {
                current[key] = presence[key]
                continue
            }
            let online = device.activity == .online
            if let previous = presence[key], previous != online { changes.insert(online) }
            current[key] = online
        }
        presence = current
        if changes.count > 1 { return "Desktop availability changed." }
        return changes.first.map { $0 ? "A paired desktop is online." : "A paired desktop is offline." }
    }

    mutating func arrivals(_ ids: [UUID], device: UUID) -> Int {
        select(device)
        let current = Set(ids.map(Self.key))
        defer { inbox = current }
        return inbox.map { current.subtracting($0).count } ?? 0
    }

    mutating func resetDesktops() { presence.removeAll() }
    mutating func resetInbox() { inbox = nil }
}

// Encrypted S:<session> activity responses never include titles, filenames or terminal text.
struct ProjectActivity: Codable, Equatable, Sendable {
    let turns: Int64
    let screenshots: Int64

    init(_ text: String) throws {
        let fields = text.components(separatedBy: " ")
        guard fields.count == 2, let first = Int64(fields[0]), let second = Int64(fields[1]),
              first >= 0, second >= 0 else { throw CocoaError(.fileReadCorruptFile) }
        turns = first
        screenshots = second
    }

    func message(since old: Self, codex: Bool, images: Bool) -> String? {
        var changes = [String]()
        if codex && turns > old.turns { changes.append("Codex finished a turn.") }
        if images && screenshots > old.screenshots { changes.append("New screenshots in Results.") }
        return changes.isEmpty ? nil : changes.joined(separator: " ")
    }
}

struct ProjectWatch: Codable, Equatable, Sendable {
    let owner: UUID
    let host: UUID
    let session: UUID
    let counters: ProjectActivity
    let expires: Date
}

struct WatchedCommand {
    let token = UUID().uuidString

    // Only the user's draft goes into the shell. A literal printf format in
    // echoed input cannot match a completed line with a numeric exit status.
    func input(_ draft: String, powerShell: Bool) -> Data? {
        guard !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        if powerShell {
            // PowerShell also treats typographic quotes as delimiters.
            guard draft.rangeOfCharacter(from: CharacterSet(charactersIn: "‘’‚‛")) == nil else { return nil }
            let quoted = draft.replacingOccurrences(of: "'", with: "''")
            let run = "& ([scriptblock]::Create('\(quoted)'))"
            let done = "if ($?) { \"\u{60}n[Ultima \(token) 0]\" } else { \"\u{60}n[Ultima \(token) 1]\" }"
            return TerminalInput.text("\(run); \(done)", enter: true)
        }
        let quoted = draft.replacingOccurrences(of: "'", with: "'\\''")
        return TerminalInput.text("sh -c '\(quoted)'; printf '\\n[Ultima \(token) %d]\\n' \"$?\"", enter: true)
    }

    func result(in lines: [String]) -> Bool? {
        let prefix = "[Ultima \(token) "
        for line in lines.reversed() where line.hasPrefix(prefix) && line.last == "]" {
            if let code = UInt8(line.dropFirst(prefix.count).dropLast()) { return code == 0 }
        }
        return nil
    }
}
