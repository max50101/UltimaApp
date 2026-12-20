import CoreGraphics
import CryptoKit
import Foundation

// Retry only a fresh viewer connection. Commands belong to the old channel.
struct ViewerRecovery {
    private(set) var failures = 0

    mutating func connected() { failures = 0 }

    static func transient(_ error: Error) -> Bool {
        guard let network = error as? URLError else { return false }
        switch network.code {
        case .networkConnectionLost, .notConnectedToInternet, .timedOut,
             .cannotConnectToHost, .cannotFindHost, .dnsLookupFailed: return true
        default: return false
        }
    }

    static func message(_ error: URLError) -> String {
        switch error.code {
        case .notConnectedToInternet: return "Offline. Reconnect to Wi-Fi or cellular data."
        case .cannotFindHost, .dnsLookupFailed: return "Can’t find the server. Check its address and your network."
        case .cannotConnectToHost, .timedOut: return "Server unavailable. Check that Ultima is running and reachable."
        case .secureConnectionFailed, .serverCertificateUntrusted, .serverCertificateHasBadDate,
             .serverCertificateHasUnknownRoot, .serverCertificateNotYetValid:
            return "Server verification failed. Check the certificate and the date on this iPhone."
        default: return "Connection lost. Check the server and your network."
        }
    }

    mutating func nextDelay(for error: Error, operationPending: Bool) -> Duration? {
        guard !operationPending else { return nil }
        guard Self.transient(error) || error as? StreamError == .timeout else { return nil }
        defer { failures += 1 }
        return [.seconds(1), .seconds(3), .seconds(7), .seconds(15)][min(3, failures)]
    }
}

// A WebSocket ping measures the path to the relay, not desktop rendering time.
struct RelayLatency: Equatable, Sendable {
    let milliseconds: Int

    init(_ elapsed: Duration) {
        let parts = elapsed.components
        milliseconds = max(1, Int(parts.seconds * 1000 + parts.attoseconds / 1_000_000_000_000_000))
    }

    var quality: String {
        switch milliseconds {
        case ..<100: "Good"
        case ..<250: "Fair"
        default: "Slow"
        }
    }
}

struct RelayFrame: Codable {
    let type: String
    var `protocol`: Int?
    var sourceDeviceId: String?
    var sessionId: String?
    var screenId: String?
    var viewerDeviceId: String?
    var id: String?
    var screen: Bool?
    var emulatorStarts: Bool?
    var results: Bool?
    var emulator: Bool?
    var requestId: String?
    var kind: String?
    var code: String?
    var data: Data?
    var counter: Int64?
    var seq: Int64?
    var cols: Int?
    var rows: Int?
}

// One authenticated attachment, confined to its TerminalStream actor.
struct TerminalChannel {
    let source: ViewerTarget
    private let viewer: String
    private var handshake: ViewerHandshake?
    private var wrapping: RecordReader?
    private var group: RecordReader?
    private var master: SymmetricKey?
    private var inputKey: SymmetricKey?
    private var inputCounter: Int64 = 0
    private var resizeKey: SymmetricKey?
    private var resizeCounter: Int64 = 0
    private var epoch = UUID()
    private var allowed = false
    private var lastSequence: Int64?
    private var touchActive = false
    private(set) var screen: TerminalScreen?
    private var resizeDeadline: ContinuousClock.Instant?
    var awaitingSnapshot: Bool { resizeDeadline != nil }

    init(source: ViewerTarget, account: UUID, own: PeerKeys, peer: PeerKeys,
         signer: Curve25519.Signing.PrivateKey) throws {
        guard source.sourceDeviceId == peer.deviceId.wireID, peer.deviceId != own.deviceId,
              signer.publicKey.rawRepresentation == own.signingKey else { throw StreamError.unverified }
        self.source = source
        viewer = own.deviceId.wireID
        switch source {
        case .terminal(let terminal): allowed = terminal.input == true
        case .app(let app): allowed = app.control == true
        }
        let prefix = "Ultima/4/\(account.wireID)/\(peer.deviceId.wireID)/\(viewer)/\(source.isVideo)/\(source.streamID)"
        let context = Data(prefix.utf8) + peer.signingKey + peer.agreementKey + own.signingKey + own.agreementKey
        handshake = try ViewerHandshake(context: context, peer: peer.signingKey) { try signer.signature(for: $0) }
    }

    private func exchange(_ kind: String, data: Data) -> RelayFrame {
        RelayFrame(type: "exchange", sourceDeviceId: source.sourceDeviceId, viewerDeviceId: viewer,
                   id: source.streamID, screen: source.isVideo, kind: kind, data: data)
    }

    var offer: RelayFrame? { handshake.map { exchange("offer", data: $0.offer) } }

    mutating func receiveExchange(_ frame: RelayFrame) throws -> RelayFrame? {
        guard frame.type == "exchange", frame.sourceDeviceId == source.sourceDeviceId,
              frame.viewerDeviceId == viewer, frame.id == source.streamID, frame.screen == source.isVideo,
              let bytes = frame.data else { throw StreamError.invalidFrame }
        switch frame.kind {
        case "answer":
            guard let result = try handshake?.finish(bytes) else { throw StreamError.authentication }
            handshake = nil
            wrapping = result.wrapping
            master = result.master
            return exchange("ready", data: result.ready)
        case "key":
            guard let master, bytes.count == 56 else { throw StreamError.invalidFrame }
            let counter = bytes.prefix(8).reduce(Int64.zero) { ($0 << 8) | Int64($1) }
            guard let key = try wrapping?.open(bytes.dropFirst(8), counter: counter, aad: Data("key".utf8))
            else { throw StreamError.authentication }
            // Disconnecting cancels any held pointer on the desktop. An up
            // from an earlier gesture must never be sealed with a new key.
            guard !touchActive else { throw StreamError.gap }
            group = RecordReader(key: SymmetricKey(data: key))
            inputKey = HKDF<SHA256>.deriveKey(inputKeyMaterial: master, salt: key,
                                               info: Data("Ultima-v4-input".utf8), outputByteCount: 32)
            inputCounter = 0
            resizeKey = HKDF<SHA256>.deriveKey(inputKeyMaterial: master, salt: key,
                                                info: Data("Ultima-v4-resize".utf8), outputByteCount: 32)
            resizeCounter = 0
            epoch = UUID()
            if source.isVideo {
                lastSequence = nil
                return RelayFrame(type: "screen_key_request", sourceDeviceId: source.sourceDeviceId,
                                  screenId: source.streamID)
            }
            return nil
        default: throw StreamError.invalidFrame
        }
    }

    // Only the current screen may submit. Never reset a nonce counter on
    // permission changes alone, and never reseal stale input with a new key.
    var inputEpoch: UUID? { allowed && inputKey != nil && hasPicture ? epoch : nil }

    mutating func permission(_ enabled: Bool) {
        if enabled != allowed { epoch = UUID() }
        allowed = enabled
    }

    // Resize is independent of the contiguous keystroke stream, including on legacy hosts.
    mutating func resize(cols: Int, rows: Int, epoch: UUID) throws -> RelayFrame {
        guard !source.isVideo, inputEpoch == epoch, let resizeKey, resizeCounter < Int64.max,
              (1...1000).contains(cols), (1...500).contains(rows) else { throw StreamError.inputRefused }
        let bytes = Data([UInt8(cols >> 8), UInt8(cols & 255), UInt8(rows >> 8), UInt8(rows & 255)])
        let box = try ChaChaPoly.seal(bytes, using: resizeKey, nonce: RecordReader.nonce(resizeCounter),
                                      authenticating: Data("resize".utf8))
        defer { resizeCounter += 1 }
        return RelayFrame(type: "input", sourceDeviceId: source.sourceDeviceId, sessionId: source.streamID,
                          data: box.ciphertext + box.tag, counter: resizeCounter)
    }

    mutating func input(_ bytes: Data, epoch: UUID) throws -> RelayFrame {
        guard !source.isVideo, (1...4096).contains(bytes.count) else { throw StreamError.inputRefused }
        return try seal(bytes, epoch: epoch)
    }

    mutating func control(_ event: ScreenInput, epoch: UUID) throws -> RelayFrame {
        guard case .app(let app) = source else { throw StreamError.inputRefused }
        let frame = try seal(event.encode(for: app), epoch: epoch)
        if case .touch(let phase, _) = event { touchActive = phase == .down || phase == .move }
        return frame
    }

    private mutating func seal(_ bytes: Data, epoch: UUID) throws -> RelayFrame {
        guard inputEpoch == epoch, let inputKey, inputCounter < Int64.max else { throw StreamError.inputRefused }
        let counter = inputCounter
        let box = try ChaChaPoly.seal(bytes, using: inputKey, nonce: RecordReader.nonce(counter),
                                      authenticating: Data((source.isVideo ? "event" : "input").utf8))
        inputCounter += 1
        let sealed = box.ciphertext + box.tag
        if source.isVideo {
            return RelayFrame(type: "screen_input", sourceDeviceId: source.sourceDeviceId,
                              screenId: source.streamID, kind: "sealed", data: sealed, counter: counter)
        }
        return RelayFrame(type: "input", sourceDeviceId: source.sourceDeviceId, sessionId: source.streamID,
                          data: sealed, counter: counter)
    }

    var hasPicture: Bool { screen != nil || lastSequence != nil }

    mutating func video(_ bytes: Data) throws -> VideoPacket? {
        guard case .app(let app) = source else { throw StreamError.invalidFrame }
        let packet = try VideoPacket(envelope: bytes, app: app)
        // The relay can deliver binary frames before the key exchange finishes.
        guard group != nil else { return nil }
        let aad = Data("video/\(packet.sequence)/\(packet.keyFrame)".utf8)
        guard let clear = try group?.open(packet.data, counter: packet.counter, aad: aad, broadcast: true)
        else { throw StreamError.authentication }
        if !packet.keyFrame {
            guard let lastSequence else { return nil }
            guard packet.sequence == lastSequence + 1 else {
                guard !touchActive else { throw StreamError.gap }
                epoch = UUID()
                self.lastSequence = nil
                return nil
            }
        }
        lastSequence = packet.sequence
        var decoded = packet
        decoded.data = clear
        return decoded
    }

    mutating func apply(_ frame: RelayFrame) throws {
        guard !source.isVideo, frame.sourceDeviceId == source.sourceDeviceId, frame.sessionId == source.streamID else {
            throw StreamError.invalidFrame
        }
        guard let bytes = frame.data, let counter = frame.counter else { throw StreamError.invalidFrame }
        let aad: String
        let seq = frame.seq ?? -1
        switch frame.type {
        case "snapshot":
            guard let cols = frame.cols, let rows = frame.rows, frame.viewerDeviceId == viewer
            else { throw StreamError.invalidFrame }
            aad = "snapshot/\(viewer)/\(seq)/\(cols)/\(rows)"
        case "resized":
            guard let cols = frame.cols, let rows = frame.rows else { throw StreamError.invalidFrame }
            aad = "size/\(cols)/\(rows)"
        case "output": aad = "output/\(seq)"
        default: throw StreamError.invalidFrame
        }
        guard let plain = try group?.open(bytes, counter: counter, aad: Data(aad.utf8), broadcast: true)
        else { throw StreamError.authentication }
        if frame.type == "resized" {
            guard plain.isEmpty else { throw StreamError.invalidFrame }
            guard let cols = frame.cols, let rows = frame.rows else { throw StreamError.invalidFrame }
            // Keep the old grid visible until the desktop sends its refreshed snapshot.
            guard (1...1000).contains(cols), (1...500).contains(rows) else { throw StreamError.invalidFrame }
            resizeDeadline = .now.advanced(by: .seconds(3))
            return
        }
        if frame.type == "snapshot", let cols = frame.cols, let rows = frame.rows {
            var next = try TerminalScreen(cols: cols, rows: rows)
            try next.apply(plain, seq: seq, snapshot: true)
            screen = next
            resizeDeadline = nil
        } else {
            // Output in flight during a resize is included in the replacement snapshot.
            // Older desktops need a fresh attachment if the snapshot never arrives.
            if let resizeDeadline {
                if ContinuousClock.now >= resizeDeadline { throw StreamError.gap }
                return
            }
            try screen?.apply(plain, seq: seq, snapshot: false)
        }
    }
}

// Control bytes come only from explicit key actions.
enum TerminalInput {
    static func direct(_ key: String) -> Data? {
        if key == "\n" || key == "\r" { return Data([13]) }
        return text(key, enter: false)
    }

    static func text(_ draft: String, enter: Bool) -> Data? {
        let count = draft.utf8.count + (enter ? 1 : 0)
        guard (1...4096).contains(count),
              !draft.unicodeScalars.contains(where: CharacterSet.controlCharacters.union(.newlines).contains)
        else { return nil }
        var bytes = Data(draft.utf8)
        if enter { bytes.append(13) }
        return bytes
    }
}

struct VideoPacket {
    let sequence: Int64
    let keyFrame: Bool
    let counter: Int64
    var data: Data

    init(envelope: Data, app: SharedApp) throws {
        var bytes = envelope[...]
        func take(_ size: Int) throws -> Data {
            guard bytes.count >= size else { throw StreamError.invalidFrame }
            defer { bytes = bytes.dropFirst(size) }
            return bytes.prefix(size)
        }
        func number() throws -> Int64 {
            let value = try take(8).reduce(Int64.zero) { ($0 << 8) | Int64($1) }
            guard value >= 0, value < Int64.max else { throw StreamError.invalidFrame }
            return value
        }
        func match(_ expected: String) throws {
            guard let length = try take(1).first else { throw StreamError.invalidFrame }
            let size = Int(length)
            guard (1...64).contains(size), try take(size).elementsEqual(expected.utf8)
            else { throw StreamError.invalidFrame }
        }
        guard try take(1).first == 1, let flags = try take(1).first, flags <= 1
        else { throw StreamError.invalidFrame }
        keyFrame = flags == 1
        sequence = try number()
        try match(app.sourceDeviceId)
        try match(app.screenId)
        counter = try number()
        guard (17...(400 * 1024 + 16)).contains(bytes.count) else { throw StreamError.invalidFrame }
        data = bytes
    }
}

enum ScreenInput: Equatable {
    enum Phase: String { case down, move, up, cancel }
    enum Key: String { case back, home, recents, enter, delete, up, down, left, right }
    case touch(Phase, CGPoint)
    case rightClick(CGPoint)
    case scroll(CGPoint, CGSize)
    case key(Key)
    case text(String)

    func encode(for app: SharedApp) throws -> Data {
        struct Event: Encodable {
            let type = "screen_input"
            let sourceDeviceId: String
            let screenId: String
            let kind: String
            var dx: CGFloat?
            var dy: CGFloat?
            var phase: String?
            var x: CGFloat?
            var y: CGFloat?
            var key: String?
            var text: String?
        }
        let event: Event
        switch self {
        case .rightClick(let point):
            guard app.screenId.hasPrefix("app-"), (0...1).contains(point.x), (0...1).contains(point.y)
            else { throw StreamError.inputRefused }
            event = Event(sourceDeviceId: app.sourceDeviceId, screenId: app.screenId, kind: "right_click",
                          x: point.x, y: point.y)
        case .scroll(let point, let delta):
            guard (0...1).contains(point.x), (0...1).contains(point.y), delta != .zero,
                  abs(delta.width) <= 10, abs(delta.height) <= 10 else { throw StreamError.inputRefused }
            event = Event(sourceDeviceId: app.sourceDeviceId, screenId: app.screenId, kind: "scroll",
                          dx: delta.width, dy: delta.height, x: point.x, y: point.y)
        case .touch(let phase, let point):
            guard (0...1).contains(point.x), (0...1).contains(point.y) else { throw StreamError.inputRefused }
            event = Event(sourceDeviceId: app.sourceDeviceId, screenId: app.screenId, kind: "touch",
                          phase: phase.rawValue, x: point.x, y: point.y)
        case .key(let key):
            event = Event(sourceDeviceId: app.sourceDeviceId, screenId: app.screenId, kind: "key", key: key.rawValue)
        case .text(let text):
            guard (1...500).contains(text.utf16.count) else { throw StreamError.inputRefused }
            event = Event(sourceDeviceId: app.sourceDeviceId, screenId: app.screenId, kind: "text", text: text)
        }
        return try JSONEncoder().encode(event)
    }
}
