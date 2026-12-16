import CryptoKit
import Foundation

enum StartError: Error {
    case unavailable, busy, denied, invalid, timeout, limit
}

extension SharedApp {
    var isEmulator: Bool { screenId.wholeMatch(of: /emulator-[0-9]{4,5}/) != nil }
}

enum StartAction: Equatable {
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
        case .manage: return "manage"
        default: return "avd"
        }
    }

    var emulator: Bool { purpose == "avd" }

    func request(password: String = "") throws -> String {
        guard password.utf16.count <= 256, !emulator || password.isEmpty else { throw StartError.invalid }
        switch self {
        case .terminal: return password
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
            case "limit": throw StartError.limit
            case "busy": throw StartError.busy
            case "not_allowed": throw StartError.denied
            default:
                guard value.hasPrefix("ok/"), (4...67).contains(value.utf8.count) else { throw StartError.invalid }
                let id = String(value.dropFirst(3))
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
        case .terminal, .manage: throw StartError.invalid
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

    init(action: StartAction, account: UUID, own: PeerKeys, peer: PeerKeys,
         signer: Curve25519.Signing.PrivateKey) throws {
        guard peer.deviceId != own.deviceId, signer.publicKey.rawRepresentation == own.signingKey
        else { throw StreamError.unverified }
        host = peer.deviceId.wireID
        viewer = own.deviceId.wireID
        self.action = action
        if case .stop(let app, _) = action, app.sourceDeviceId != host { throw StartError.invalid }
        if case .manage(let terminal, _, _) = action, terminal.sourceDeviceId != host { throw StartError.invalid }
        let purpose = action.purpose
        let prefix = "Ultima/4/\(purpose)/\(account.wireID)/\(host)/\(viewer)/\(id)"
        let context = Data(prefix.utf8) + peer.signingKey + peer.agreementKey + own.signingKey + own.agreementKey
        handshake = try ViewerHandshake(context: context, peer: peer.signingKey) { try signer.signature(for: $0) }
    }

    private func frame(_ kind: String, _ bytes: Data) -> RelayFrame {
        RelayFrame(type: "start_exchange", sourceDeviceId: host, viewerDeviceId: viewer,
                   emulator: action.emulator, requestId: id, kind: kind, data: bytes)
    }

    var offer: RelayFrame {
        frame("offer", action.purpose == "manage" ? Data([1]) + handshake.offer : handshake.offer)
    }

    private func payload(_ frame: RelayFrame, kind: String) throws -> Data {
        guard frame.type == "start_exchange", (frame.emulator ?? false) == action.emulator, frame.kind == kind,
              frame.sourceDeviceId == host, frame.viewerDeviceId == viewer, frame.requestId == id,
              let data = frame.data, data.count <= 1536 else { throw StartError.invalid }
        return data
    }

    mutating func request(after answer: RelayFrame, password: String = "") throws -> RelayFrame {
        let bytes = try payload(answer, kind: "answer")
        let keys = try handshake.sessionKeys(bytes)
        let text = try action.request(password: password)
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
        return try action.result(value)
    }
}
