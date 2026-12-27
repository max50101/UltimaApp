import CryptoKit
import Foundation

enum StartError: Error {
    case unavailable, busy, denied, invalid, timeout, limit, projectUnavailable, projectActive
}

enum ResultFilter: String, CaseIterable, Sendable {
    case all = "All", images = "Images", text = "Text", markdown = "Markdown", others = "Others"

    func matches(_ name: String) -> Bool { self == .all || self == Self.category(name) }

    private static func category(_ name: String) -> Self {
        switch (name as NSString).pathExtension.lowercased() {
        case "png", "jpg", "jpeg", "gif", "webp", "heic", "heif", "avif", "bmp", "tif", "tiff", "svg": return .images
        case "txt", "text", "log", "csv", "tsv", "json", "jsonl", "xml", "yaml", "yml", "ini", "conf", "properties": return .text
        case "md", "markdown", "mdx", "mdown", "mkd": return .markdown
        default: return .others
        }
    }
}

// A daemon-backed Codex chat may lack the PTY environment. Accept only the
// host helper's numeric directory suffix and the exact attached session ID.
enum CodexPublishing {
    static func instructions(scope: String, reply: String) throws -> String {
        let session = String(scope.dropFirst(2))
        let prefix = "ultima-apps-"
        let directory = String(reply.prefix { $0 != " " })
        let suffix = directory.utf8.dropFirst(prefix.utf8.count)
        guard scope.hasPrefix("S:"), UUID(uuidString: session)?.wireID == session,
              directory.hasPrefix(prefix), (1...20).contains(suffix.count),
              suffix.allSatisfy({ (48...57).contains($0) }),
              reply == directory + " " + session else { throw StartError.invalid }
        return "Publish only the files I requested to this Ultima session. Run /tmp/\(directory)/ultima " +
            "publish-session \(session) followed by the exact quoted file paths. " +
            "Use this command even if ULTIMA_OUTPUT_DIR is missing. If it fails, stop and tell me."
    }
}

struct ProjectPulseFeed {
    private(set) var rows: [ProjectPulse] = []
    private(set) var notice: String?

    mutating func receive(_ data: String) throws {
        rows = try ProjectPulse.decode(data)
        notice = nil
    }

    mutating func failed(denied: Bool) {
        if denied {
            rows = []
            notice = "Refresh Projects to verify access to chats."
        } else {
            notice = rows.isEmpty ? "Couldn’t update chats. Retrying…" : "Showing the last known chats. Retrying…"
        }
    }
}

struct ProjectPulse: Identifiable, Equatable {
    enum Phase: String { case APPROVAL, INPUT, WORKING, FAILED, OPEN }
    let project: String
    let id: String
    let phase: Phase
    let reply: String?

    var section: String {
        switch phase {
        case .APPROVAL, .INPUT, .FAILED: return "Needs attention"
        case .WORKING: return "Working"
        case .OPEN: return reply == nil ? "Open" : "Completed"
        }
    }

    var label: String {
        switch phase {
        case .APPROVAL: return "Approval needed"
        case .INPUT: return "Waiting for input"
        case .FAILED: return "Turn failed"
        default: return section
        }
    }

    static func decode(_ text: String) throws -> [Self] {
        let lines = text.split(separator: "\n")
        guard lines.count <= 6 else { throw StartError.invalid }
        var seen = Set<String>()
        return try lines.map { line in
            let values = line.split(separator: " ").map(String.init)
            guard values.count == 4, UUID(uuidString: values[0])?.wireID == values[0],
                  UUID(uuidString: values[1])?.wireID == values[1], seen.insert(values[1]).inserted,
                  let phase = Phase(rawValue: values[2]),
                  values[3] == "-" || UUID(uuidString: values[3])?.wireID == values[3] else { throw StartError.invalid }
            return Self(project: values[0], id: values[1], phase: phase, reply: values[3] == "-" ? nil : values[3])
        }
    }
}

struct TerminalStartGrant: Equatable {
    let id = UUID()
    let account: UUID
    let viewer: UUID
    let peer: PeerKeys
    let password: Bool
}

// The signed-in workspace owns this only in memory. A new stream gets a new
// grant ID, but reuse still requires the same account, viewer and verified keys.
struct RemoteStartPasswords {
    private struct Entry {
        let grant: TerminalStartGrant
        let password: String

        func matches(_ current: TerminalStartGrant) -> Bool {
            grant.account == current.account && grant.viewer == current.viewer && grant.peer == current.peer
        }
    }
    private var entries: [UUID: Entry] = [:]

    func needsEntry(_ grant: TerminalStartGrant?) -> Bool {
        guard let grant, grant.password else { return false }
        return entries[grant.peer.deviceId]?.matches(grant) != true
    }

    func password(for grant: TerminalStartGrant, entered: String) throws -> String {
        guard grant.password else { return "" }
        if !entered.isEmpty { return entered }
        guard let entry = entries[grant.peer.deviceId], entry.matches(grant) else { throw StartError.denied }
        return entry.password
    }

    mutating func accepted(_ grant: TerminalStartGrant, entered: String) {
        guard grant.password, !entered.isEmpty else { return }
        entries[grant.peer.deviceId] = Entry(grant: grant, password: entered)
    }

    mutating func forget(_ grant: TerminalStartGrant) {
        if entries[grant.peer.deviceId]?.matches(grant) == true { entries[grant.peer.deviceId] = nil }
    }

    mutating func update(from previous: TerminalStartGrant?, to current: TerminalStartGrant?) {
        if let current {
            if !current.password || needsEntry(current) { entries[current.peer.deviceId] = nil }
        } else if let previous {
            forget(previous)
        }
    }

    mutating func retainVerified(_ devices: Set<UUID>) {
        entries = entries.filter { devices.contains($0.key) }
    }
}

extension SharedApp {
    var isEmulator: Bool { screenId.wholeMatch(of: /emulator-[0-9]{4,5}/) != nil }
}

struct ProjectQuery: Equatable {
    enum Operation: String {
        case list = "LIST", create = "CREATE", register = "IMPORT", chats = "CHATS"
        case results = "RESULTS", overview = "OVERVIEW", sessions = "SESSIONS", gitSession = "GIT_SESSION"
        case codex = "CODEX"
        case shell = "SHELL", new = "NEW", latest = "LATEST", resume = "RESUME"
        case gitStatus = "GIT_STATUS", gitFetch = "GIT_FETCH", gitPull = "GIT_PULL"
        case gitChanges = "GIT_CHANGES", gitDiff = "GIT_DIFF", gitStage = "GIT_STAGE", gitUnstage = "GIT_UNSTAGE"
        case gitCommit = "GIT_COMMIT", gitBranches = "GIT_BRANCHES", gitCreate = "GIT_CREATE"
        case gitSwitch = "GIT_SWITCH", gitSync = "GIT_SYNC", gitPush = "GIT_PUSH"

        var needsText: Bool { self == .gitCommit || self == .gitCreate }
        var needsConfirmation: Bool { needsText || self == .gitSwitch || self == .gitPush }
    }
    static let root = "00000000-0000-0000-0000-000000000000"
    let op: Operation
    let id: String
    let argument: String

    init(_ op: Operation, _ id: String = ProjectQuery.root, argument: String = "") {
        self.op = op
        self.id = id
        self.argument = argument
    }

    var git: Bool { op.rawValue.hasPrefix("GIT_") }
    var launch: Bool { [.shell, .new, .latest, .resume].contains(op) }

    func encode(password: String) throws -> String {
        guard UUID(uuidString: id)?.wireID == id,
              (id == Self.root) == [.list, .create, .register].contains(op),
              argument.utf8.count <= 384, argument.rangeOfCharacter(from: .controlCharacters) == nil
        else { throw StartError.invalid }
        switch op {
        case .register, .create:
            guard !argument.isEmpty, !argument.hasPrefix("."), !argument.contains("/") else { throw StartError.invalid }
        case .codex:
            guard argument.isEmpty || (argument != Self.root && UUID(uuidString: argument)?.wireID == argument)
            else { throw StartError.invalid }
        case .resume, .gitPull, .gitDiff, .gitStage, .gitUnstage, .gitSwitch, .gitPush:
            guard (op == .resume || argument != Self.root), UUID(uuidString: argument)?.wireID == argument else { throw StartError.invalid }
        case .gitSession:
            let parts = argument.components(separatedBy: ":")
            guard parts.count <= 2, parts[0] != Self.root, UUID(uuidString: parts[0])?.wireID == parts[0],
                  parts.count == 1 || (1...10000).contains(Int(parts[1]) ?? -1) else { throw StartError.invalid }
        case .gitCommit, .gitCreate:
            let fields = argument.split(separator: " ", maxSplits: 1, omittingEmptySubsequences: false)
            guard fields.count == 2, fields[0] != Self.root, UUID(uuidString: String(fields[0]))?.wireID == String(fields[0]),
                  !fields[1].trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
                  fields[1].utf8.count <= 300 else { throw StartError.invalid }
            if op == .gitCreate && String(fields[1]).range(of: "^[a-zA-Z0-9][a-zA-Z0-9._/-]{0,119}$", options: .regularExpression) == nil {
                throw StartError.invalid
            }
        case .list, .chats, .gitBranches, .gitChanges:
            guard argument.isEmpty || (0...10000).contains(Int(argument) ?? -1) else { throw StartError.invalid }
        default: guard argument.isEmpty else { throw StartError.invalid }
        }
        return "project\n\(id)\n\(op.rawValue)\t\(argument)\n\(password)"
    }
}

struct ProjectItem: Identifiable, Equatable {
    let id: String
    let title: String
    let detail: String

    init(line: String) throws {
        let fields = line.components(separatedBy: "\t")
        guard fields.count == 3, UUID(uuidString: fields[0])?.wireID == fields[0], !fields[1].isEmpty
        else { throw StartError.invalid }
        id = fields[0]
        title = fields[1]
        detail = fields[2]
    }
}

struct ProjectLink {
    let repository: String
    let branch: String
    let history: [String]

    func comparison(_ other: ProjectLink) -> String {
        if repository != other.repository { return "Different repositories" }
        if history.first == other.history.first { return "Same commit" }
        if other.history.contains(history[0]) { return "Other computer is ahead" }
        if history.contains(other.history[0]) { return "This computer is ahead" }
        if !Set(history).isDisjoint(with: other.history) { return "Histories diverged" }
        return "Different commits · fetch to check ancestry"
    }
}

struct ProjectGitAction: Identifiable {
    let id: String
    let op: ProjectQuery.Operation
    let label: String
    let argument: String
}

struct ProjectGitReport {
    let title: String
    let summary: String
    let pull: String?
    private(set) var actions: [ProjectGitAction] = []
    private(set) var patch: String?
    private(set) var link: ProjectLink?

    init(_ lines: [String], for query: ProjectQuery) throws {
        guard query.git, lines.count >= 2, lines[0] == "done" else { throw StartError.invalid }
        let row = try ProjectItem(line: lines[1])
        let fields = row.detail.split(separator: " ", maxSplits: 1)
        guard row.id == query.id, fields.count == 2 else { throw StartError.invalid }
        let token = String(fields[0])
        if token != "-" {
            guard query.op == .gitFetch, token != ProjectQuery.root, UUID(uuidString: token)?.wireID == token
            else { throw StartError.invalid }
        }
        title = row.title
        summary = String(fields[1])
        pull = token == "-" ? nil : token
        for line in lines.dropFirst(2) {
            let item = try ProjectItem(line: line)
            if item.title == "PATCH" {
                guard query.op == .gitDiff || query.op == .gitSession, patch == nil, let bytes = Data(base64Encoded: item.detail),
                      let text = String(data: bytes, encoding: .utf8) else { throw StartError.invalid }
                patch = text
            } else if item.title == "LINK" {
                let values = item.detail.split(separator: " ").map(String.init)
                guard query.op == .gitSync, link == nil, values.count >= 2,
                      values.allSatisfy({ $0.wholeMatch(of: /[a-f0-9]{40}|[a-f0-9]{64}/) != nil }) else { throw StartError.invalid }
                link = ProjectLink(repository: values[0], branch: row.title, history: Array(values.dropFirst()))
            } else {
                guard let op = ProjectQuery.Operation(rawValue: item.title),
                      [.gitChanges, .gitBranches, .gitSession, .gitDiff, .gitStage, .gitUnstage, .gitCommit, .gitCreate, .gitSwitch, .gitPush].contains(op)
                else { throw StartError.invalid }
                let paging = op == .gitChanges || op == .gitBranches || op == .gitSession
                let parts = item.detail.split(separator: " ", maxSplits: 1)
                guard !parts.isEmpty, !paging || parts.count == 2 else { throw StartError.invalid }
                let argument = paging ? String(parts[0]) : item.id
                if op == .gitSession {
                    guard query.op == op, argument.split(separator: ":").first == query.argument.split(separator: ":").first
                    else { throw StartError.invalid }
                }
                _ = try ProjectQuery(op, query.id, argument: op.needsText ? argument + " test" : argument).encode(password: "")
                actions.append(ProjectGitAction(id: item.id, op: op, label: paging ? String(parts[1]) : item.detail,
                                                argument: argument))
            }
        }
    }
}

// Scoped to a verified computer by Workspace. A remembered launch never grants access.
struct ProjectVisit: Identifiable {
    let project: String
    let session: String
    let chat: String?
    let title: String
    let shell: Bool
    let date = Date()
    var id: String { session }

    static func refreshed(_ result: [String], project: String, on host: UUID, sources: [SharedTerminal],
                          previous: [ProjectVisit]) throws -> [ProjectVisit] {
        guard result.first == "done", result.count <= 7 else { throw StartError.invalid }
        var seen = Set<String>()
        var active: [ProjectVisit] = []
        for line in result.dropFirst() {
            let item = try ProjectItem(line: line)
            guard seen.insert(item.id).inserted, item.detail == "new" || item.detail == "shell" ||
                    UUID(uuidString: item.detail)?.wireID == item.detail else { throw StartError.invalid }
            guard sources.contains(where: { $0.sourceDeviceId == host.wireID && $0.sessionId == item.id }) else { continue }
            let old = previous.first { $0.project == project && $0.session == item.id }
            let chat = item.detail == "new" || item.detail == "shell" ? nil : item.detail
            active.append(ProjectVisit(project: project, session: item.id, chat: chat,
                                       title: old?.title ?? item.title, shell: item.detail == "shell"))
        }
        let other = previous.filter { $0.project != project || $0.terminal(on: host, in: sources) == nil }
        return Array((active + other).prefix(50))
    }

    func terminal(on host: UUID, in sources: [SharedTerminal]) -> SharedTerminal? {
        sources.first { $0.sourceDeviceId == host.wireID && $0.sessionId == session }
    }
}

// An overview contains one status row, up to six visible sessions, then a chat
// availability marker and up to three previews. Validate all sections before publishing.
struct ProjectOverview {
    let git: ProjectGitReport
    let visits: [ProjectVisit]
    let chats: ProjectResults

    init(_ lines: [String], project: String, on host: UUID, sources: [SharedTerminal],
         previous: [ProjectVisit]) throws {
        guard (3...12).contains(lines.count), lines[0] == "done" || lines[0] == "more",
              let marker = lines.indices.dropFirst(2).first(where: { lines[$0].hasPrefix(ProjectQuery.root + "\t") }),
              lines.count - marker <= 4 else { throw StartError.invalid }
        git = try ProjectGitReport(["done", lines[1]], for: ProjectQuery(.gitStatus, project))
        visits = try ProjectVisit.refreshed(["done"] + Array(lines[2..<marker]), project: project,
                                            on: host, sources: sources, previous: previous)
        let boundary = try ProjectItem(line: lines[marker])
        var page = ProjectResults()
        guard boundary.title == "CHATS" else { throw StartError.invalid }
        if boundary.detail == "available" {
            try page.apply([lines[0]] + Array(lines.dropFirst(marker + 1)), ProjectQuery(.chats, project))
            guard page.rows.count == lines.count - marker - 1, page.rows.allSatisfy({
                $0.id != ProjectQuery.root && ($0.detail.isEmpty || Int64($0.detail) != nil)
            }) else { throw StartError.invalid }
        } else {
            guard boundary.detail == "unavailable", lines[0] == "done", marker == lines.count - 1
            else { throw StartError.invalid }
        }
        chats = page
    }
}

struct ProjectResults {
    var rows: [ProjectItem] = []
    var more = false
    var loaded = false
    var scope = ProjectQuery.root

    mutating func apply(_ result: [String], _ query: ProjectQuery) throws {
        guard let status = result.first, status == "done" || status == "more" else { throw StartError.invalid }
        let items = try result.dropFirst().map { try ProjectItem(line: $0) }
        let registering = query.op == .create || query.op == .register
        let previous = scope == query.id && !query.argument.isEmpty ? rows : []
        var ids = Set<String>()
        rows = (registering ? items + previous : previous + items).filter { ids.insert($0.id).inserted }
        scope = query.id
        if !registering { more = status == "more" }
        loaded = true
    }
}

enum HostDesktopStatus: String {
    case signedIn = "DESKTOP_SIGNED_IN", locked = "DESKTOP_LOCKED", greeter = "DESKTOP_GREETER", unknown = "DESKTOP_UNKNOWN"

    init(capabilities: [String]) {
        let markers = capabilities.filter { $0.hasPrefix("DESKTOP_") }
        self = markers.count == 1 ? Self(rawValue: markers[0]) ?? .unknown : .unknown
    }

    static func rustDeskID(in capabilities: [String]) -> String? {
        let entries = capabilities.filter { $0.hasPrefix("RUSTDESK_") }
        guard entries.count == 1 else { return nil }
        let id = String(entries[0].dropFirst("RUSTDESK_".count))
        return id.wholeMatch(of: /[0-9]{6,12}/) != nil ? id : nil
    }

    var title: String {
        switch self {
        case .signedIn: "Signed in"
        case .locked: "Locked"
        case .greeter: "Sign-in screen"
        case .unknown: "Unknown"
        }
    }
}

enum ComputerCommand: String, CaseIterable {
    case status = "STATUS", app = "RESTART_APP", server = "RESTART_SERVER", reboot = "REBOOT", powerOff = "POWER_OFF"
    case lockDesktop = "LOCK_DESKTOP"

    func available(in capabilities: [String]) -> Bool {
        self != .status && capabilities.contains(rawValue) &&
            (self != .lockDesktop || HostDesktopStatus(capabilities: capabilities) == .signedIn)
    }

    var title: String {
        switch self {
        case .status: "Refresh"
        case .lockDesktop: "Lock desktop"
        case .app: "Restart Ultima"
        case .server: "Restart server"
        case .reboot: "Restart computer"
        case .powerOff: "Shut down"
        }
    }
}

enum StartAction: Equatable {
    case computer(ComputerCommand, String)
    case project(ProjectQuery)
    case terminal
    case manage(SharedTerminal, title: String?, epoch: UUID)
    case list
    case start(String, headless: Bool)
    case stop(SharedApp, epoch: UUID)

    static func validName(_ name: String) -> Bool {
        name.wholeMatch(of: /[A-Za-z0-9_][A-Za-z0-9_.\-]{0,59}/) != nil
    }

    static func canStop(_ app: SharedApp) -> Bool {
        app.control == true && app.isEmulator && validName(app.title)
    }

    var purpose: String {
        switch self {
        case .terminal: return "start"
        case .manage, .project, .computer: return "manage"
        default: return "avd"
        }
    }

    var emulator: Bool { purpose == "avd" }

    func request(password: String = "") throws -> String {
        guard password.utf16.count <= 256, !emulator || password.isEmpty else { throw StartError.invalid }
        switch self {
        case .computer(let command, let token):
            guard !password.isEmpty, UUID(uuidString: token)?.wireID == token,
                  (command == .status) == (token == ProjectQuery.root) else { throw StartError.invalid }
            return "computer\n\(token)\n\(command.rawValue)\n\(password)"
        case .terminal: return password
        case .project(let query): return try query.encode(password: password)
        case .manage(let terminal, let title, _):
            guard UUID(uuidString: terminal.sessionId)?.wireID == terminal.sessionId else { throw StartError.invalid }
            if let title {
                guard TerminalHistory.validTitle(title), title == title.trimmingCharacters(in: .whitespaces)
                else { throw StartError.invalid }
                return "rename\n\(terminal.sessionId)\n\(title)\n\(password)"
            }
            return "close\n\(terminal.sessionId)\n\n\(password)"
        case .list: return "list"
        case .start(let name, let headless):
            guard Self.validName(name) else { throw StartError.invalid }
            return (headless ? "headless/" : "start/") + name
        case .stop(let app, _):
            guard Self.canStop(app) else { throw StartError.invalid }
            return "stop/\(app.screenId)/\(app.title)"
        }
    }

    func result(_ value: String) throws -> [String] {
        if !emulator {
            switch value {
            case "project_error": throw StartError.projectUnavailable
            case "project_active": throw StartError.projectActive
            case "limit": throw StartError.limit
            case "busy": throw StartError.busy
            case "not_allowed", "start_locked", "start_unavailable": throw StartError.denied
            default:
                if case .computer(let command, _) = self {
                    guard value.hasPrefix("computer/") else { throw StartError.unavailable }
                    let fields = String(value.dropFirst(9)).components(separatedBy: "|")
                    if command != .status {
                        guard fields == ["scheduled"] else { throw StartError.invalid }
                    } else {
                        guard fields.count == 12, UUID(uuidString: fields[0])?.wireID == fields[0],
                              fields[0] != ProjectQuery.root,
                              fields[1...5].allSatisfy({ UInt64($0) != nil }),
                              fields[6...10].allSatisfy({ $0.wholeMatch(of: /[a-z-]{1,30}/) != nil })
                        else { throw StartError.invalid }
                    }
                    return fields
                }
                if case .project(let query) = self, !query.launch {
                    guard value.hasPrefix("page/") else { throw StartError.invalid }
                    let lines = String(value.dropFirst(5)).components(separatedBy: "\n")
                    guard lines.first == "more" || lines.first == "done" else { throw StartError.invalid }
                    return lines
                }
                guard value.hasPrefix("ok/"), (4...67).contains(value.utf8.count) else { throw StartError.invalid }
                let id = String(value.dropFirst(3))
                if case .project = self, UUID(uuidString: id)?.wireID != id { throw StartError.invalid }
                if case .manage(let terminal, _, _) = self, id != terminal.sessionId { throw StartError.invalid }
                return [id]
            }
        }
        switch value {
        case "denied": throw StartError.denied
        case "unavailable": throw StartError.unavailable
        default: break
        }
        switch self {
        case .terminal, .manage, .project, .computer: throw StartError.invalid
        case .list:
            guard value.hasPrefix("ok/"), value.utf16.count <= 1453 else { throw StartError.invalid }
            let names = value.dropFirst(3).split(separator: "\n").map(String.init)
            guard names.allSatisfy(Self.validName), Set(names).count == names.count else { throw StartError.invalid }
            return names
        case .start: guard value == "ok/ready" else { throw StartError.invalid }
        case .stop: guard value == "ok/stopped" else { throw StartError.invalid }
        }
        return []
    }
}

// One signed exchange per operation, independent of the screen's group key.
struct StartExchange {
    let id = UUID().wireID
    let action: StartAction
    private let host: String
    private let viewer: String
    private var handshake: ViewerHandshake
    private var response: RecordReader?
    private let fileRequest: String?
    private var prefix: String { fileRequest == nil ? "" : "files_" }

    init(action: StartAction, account: UUID, own: PeerKeys, peer: PeerKeys,
         signer: Curve25519.Signing.PrivateKey, fileRequest: String? = nil) throws {
        guard peer.deviceId != own.deviceId, signer.publicKey.rawRepresentation == own.signingKey
        else { throw StreamError.unverified }
        host = peer.deviceId.wireID
        viewer = own.deviceId.wireID
        guard fileRequest == nil || action == .terminal else { throw StartError.invalid }
        self.action = action
        self.fileRequest = fileRequest
        if case .stop(let app, _) = action, app.sourceDeviceId != host { throw StartError.invalid }
        if case .manage(let terminal, _, _) = action, terminal.sourceDeviceId != host { throw StartError.invalid }
        let purpose = fileRequest == nil ? action.purpose : "results"
        let prefix = "Ultima/4/\(purpose)/\(account.wireID)/\(host)/\(viewer)/\(id)"
        let context = Data(prefix.utf8) + peer.signingKey + peer.agreementKey + own.signingKey + own.agreementKey
        handshake = try ViewerHandshake(context: context, peer: peer.signingKey) { try signer.signature(for: $0) }
    }

    private func frame(_ kind: String, _ bytes: Data) -> RelayFrame {
        RelayFrame(type: "start_exchange", sourceDeviceId: host, viewerDeviceId: viewer,
                   emulator: action.emulator, requestId: id, kind: prefix + kind, data: bytes)
    }

    var offer: RelayFrame {
        frame("offer", action.purpose == "manage" ? Data([1]) + handshake.offer : handshake.offer)
    }

    private func payload(_ frame: RelayFrame, kind: String) throws -> Data {
        guard frame.type == "start_exchange", (frame.emulator ?? false) == action.emulator, frame.kind == prefix + kind,
              frame.sourceDeviceId == host, frame.viewerDeviceId == viewer, frame.requestId == id,
              let data = frame.data, data.count <= (fileRequest != nil && kind == "result" ? 270000 : 1536) else { throw StartError.invalid }
        return data
    }

    mutating func request(after answer: RelayFrame, password: String = "") throws -> RelayFrame {
        let bytes = try payload(answer, kind: "answer")
        let keys = try handshake.sessionKeys(bytes)
        let text: String
        if let fileRequest { text = fileRequest }
        else { text = try action.request(password: password) }
        var block = Data(count: action.purpose == "manage" ? 1282 : 1026)
        guard text.utf8.count <= block.count - 2 else { throw StartError.invalid }
        defer { block.resetBytes(in: 0..<block.count) }
        block[0] = UInt8(text.utf8.count >> 8)
        block[1] = UInt8(truncatingIfNeeded: text.utf8.count)
        block.replaceSubrange(2..<(2 + text.utf8.count), with: text.utf8)
        let box = try ChaChaPoly.seal(block, using: keys.toSource, nonce: RecordReader.nonce(0),
                                      authenticating: Data("start-request".utf8))
        response = keys.toViewer
        return frame("request", box.ciphertext + box.tag)
    }

    mutating func finish(_ frame: RelayFrame) throws -> [String] {
        let bytes = try payload(frame, kind: "result")
        guard var reader = response else { throw StartError.invalid }
        response = nil
        let plain = try reader.open(bytes, counter: 0, aad: Data("start-result".utf8))
        guard let value = String(data: plain, encoding: .utf8) else { throw StartError.invalid }
        if let fileRequest {
            if value == "denied" && (fileRequest.hasSuffix(" activity") || fileRequest.hasSuffix(" overview")) {
                throw StartError.denied
            }
            guard value.hasPrefix("ok/") else { throw StartError.unavailable }
            return [String(value.dropFirst(3))]
        }
        return try action.result(value)
    }
}

struct ChatSnapshot: Decodable {
    struct Queued: Decodable, Identifiable {
        let id: String
        let text: String
        let images: Int
    }
    struct Message: Decodable {
        let role: String
        let text: String
        let images: Int
        let id: String?
        let photos: [String]?
        let pictures: [String]?
        let at: Double?
    }
    struct Approval: Decodable, Identifiable {
        let token: String
        var id: String { token }
        let kind: String
        let reason: String?
        let details: String
        let choices: [String]
    }
    let revision: String
    let history: String?
    let activity: String?
    let model: String?
    let effort: String?
    let tokens: Int?
    let contextWindow: Int?
    let sandbox: String?
    let accessPicker: Bool?
    let imageInput: Bool?
    let active: String?
    let connected: Bool
    let status: String
    let error: String?
    let earlier: Bool
    private(set) var messages: [Message]
    let approvals: [Approval]
    let queueLimit: Int?
    let queued: [Queued]?

    // Update permissions, activity and queue even if a running turn has no transcript yet.
    // The caller supplies only the preceding snapshot from this open chat.
    static func decode(_ reply: String, previous: Self? = nil) throws -> Self {
        var next = try JSONDecoder().decode(Self.self, from: Data(reply.utf8))
        if next.active != nil, next.messages.isEmpty, let previous {
            next.messages = previous.messages
        }
        return next
    }
}

// A desktop can pull exactly one large chat fragment while its outer exchange
// is pending. This is the source side of the existing signed Results exchange.
struct ChatFragmentReply {
    let host: String
    let viewer: String
    let ticket: String
    let part: String
    let grant: UUID
    private var challenge: (id: String, request: RecordReader, response: SymmetricKey)?

    init(host: String, viewer: String, ticket: String, part: String, grant: UUID) throws {
        guard part.utf8.count <= 241000, part.hasPrefix("part ") || part.hasPrefix("last "),
              UUID(uuidString: ticket)?.wireID == ticket else { throw StartError.invalid }
        self.host = host
        self.viewer = viewer
        self.ticket = ticket
        self.part = part
        self.grant = grant
    }

    mutating func receive(_ frame: RelayFrame, account: UUID, own: PeerKeys, peer: PeerKeys,
                          signer: Curve25519.Signing.PrivateKey) throws -> RelayFrame {
        guard frame.type == "start_exchange", frame.emulator != true,
              let id = frame.requestId, UUID(uuidString: id)?.wireID == id,
              own.deviceId.wireID == host, peer.deviceId.wireID == viewer,
              frame.sourceDeviceId == host, frame.viewerDeviceId == viewer,
              signer.publicKey.rawRepresentation == own.signingKey,
              let bytes = frame.data else { throw StartError.invalid }
        func reply(_ kind: String, _ data: Data) -> RelayFrame {
            RelayFrame(type: "start_exchange", sourceDeviceId: host, viewerDeviceId: viewer,
                       emulator: false, requestId: id, kind: kind, data: data)
        }
        if frame.kind == "files_offer" {
            guard challenge == nil, bytes.count == 96 else { throw StartError.invalid }
            let name = Data("Noise_NN_25519_ChaChaPoly_SHA256".utf8)
            let prefix = Data("Ultima/4/results/\(account.wireID)/\(host)/\(viewer)/\(id)".utf8)
            let context = prefix + own.signingKey + own.agreementKey + peer.signingKey + peer.agreementKey
            func hash(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
            let signed = hash(hash(name + context) + bytes.prefix(32))
            let key = try Curve25519.Signing.PublicKey(rawRepresentation: peer.signingKey)
            guard key.isValidSignature(bytes.suffix(64), for: Data("Ultima-v4-viewer".utf8) + signed)
            else { throw StreamError.authentication }
            let eph = Curve25519.KeyAgreement.PrivateKey()
            let transcript = hash(hash(signed + bytes.suffix(64)) + eph.publicKey.rawRepresentation)
            let secret = try eph.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: bytes.prefix(32)))
            let mixed = secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: name, sharedInfo: Data(), outputByteCount: 64)
                .withUnsafeBytes { Data($0) }
            let signature = try signer.signature(for: Data("Ultima-v4-source".utf8) + transcript)
            let answer = try ChaChaPoly.seal(signature, using: SymmetricKey(data: mixed.suffix(32)),
                                            nonce: RecordReader.nonce(0), authenticating: transcript)
            let keys = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data()),
                                              salt: mixed.prefix(32), info: Data(), outputByteCount: 64)
                .withUnsafeBytes { Data($0) }
            challenge = (id, RecordReader(key: SymmetricKey(data: keys.prefix(32))), SymmetricKey(data: keys.suffix(32)))
            return reply("files_answer", eph.publicKey.rawRepresentation + answer.ciphertext + answer.tag)
        }
        guard frame.kind == "files_request", bytes.count == 1042, var pending = challenge, pending.id == id
        else { throw StartError.invalid }
        challenge = nil
        let plain = try pending.request.open(bytes, counter: 0, aad: Data("start-request".utf8))
        let count = Int(plain[0]) * 256 + Int(plain[1])
        guard count <= 1024, plain.dropFirst(2).prefix(count) == Data(("chat-fragment " + ticket).utf8)
        else { throw StartError.denied }
        let box = try ChaChaPoly.seal(Data(("ok/" + part).utf8), using: pending.response,
                                     nonce: RecordReader.nonce(0), authenticating: Data("start-result".utf8))
        return reply("files_result", box.ciphertext + box.tag)
    }
}
