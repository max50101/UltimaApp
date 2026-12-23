import CryptoKit
import Network
import XCTest

final class PairingTests: XCTestCase {
    func testVPNRouteRequiresPinnedServerAndPrivateBridge() throws {
        let origin = try XCTUnwrap(URL(string: "https://192.168.0.100:8443"))
        let pin = String(repeating: "a1", count: 32)
        let config = URLSessionConfiguration.ephemeral
        for address in ["example.org", "8.8.8.8", "127.0.0.1", "10.8.1.1:8080", "169.254.1.2"] {
            XCTAssertThrowsError(try VPNRoute.apply(config, origin: origin, pin: pin, candidate: address))
        }
        XCTAssertThrowsError(try VPNRoute.apply(config, origin: origin, pin: "", candidate: "10.8.1.1"))
        try VPNRoute.apply(config, origin: origin, pin: pin, candidate: "10.8.1.1")
        XCTAssertEqual(config.proxyConfigurations.count, 1)
    }

    func testAccountID() throws {
        XCTAssertEqual(NumberPairing.digits("012-345 678"), "012345678")
        XCTAssertNil(NumberPairing.digits("12345678"))
        XCTAssertNil(NumberPairing.digits("12345678a"))
        XCTAssertNotNil(NumberPairing.endpoint("https://192.168.1.1:8443", discovered: true))
        XCTAssertNil(NumberPairing.endpoint("https://example.com:8443", discovered: true))
        XCTAssertNil(NumberPairing.endpoint("https://user@host", discovered: false))
        XCTAssertNil(NumberPairing.endpoint("http://host", discovered: false))
        XCTAssertEqual(try NumberPairing.code(pin: String(repeating: "a1", count: 32),
            id: "7f3c2b1e-0d4a-4c8e-9b6f-2a1d3e4f5a6b", value: Data(0..<32), approver: Data(32..<64)), "032409")
    }

    func testDesktopProofVectors() throws {
        // Same counting bytes and expected values as KeyConfirmationTest.kt.
        let own = PeerKeys(deviceId: try XCTUnwrap(UUID(uuidString: "01234567-89ab-4cde-8f01-23456789abcd")),
                           signingKey: Data(64..<96), agreementKey: Data(96..<128))
        XCTAssertEqual(NumberPairing.commitment(opening: Data(repeating: 7, count: 32), keys: own).hex,
                       "d30a7c82a3cea10f359fef6ba4bcc5eb90084d0479c8216eadf82992af656f17")
        let peer = PeerKeys(deviceId: try XCTUnwrap(UUID(uuidString: "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee")),
                            signingKey: Data(0..<32), agreementKey: Data(32..<64))
        let account = try XCTUnwrap(UUID(uuidString: "11111111-2222-4333-8444-555555555555"))
        let check = LinkConfirmation(account: account, own: own, secret: Data(repeating: 9, count: 32))
        XCTAssertEqual(check.proof, "a159869d1ed574cc18d4baafdd323bc2388eeb3d02eead9f3e7cfcb05c9ebb80")
        let answer = try XCTUnwrap(Data(hex: "7e0d59f04b4139d4c4d9437fec770ead8a6390e589accd481a11d545c4dd70a1"))
        XCTAssertTrue(check.accepts(peer, proof: answer))
        let changed = PeerKeys(deviceId: peer.deviceId, signingKey: own.signingKey, agreementKey: peer.agreementKey)
        XCTAssertFalse(check.accepts(changed, proof: answer))
        XCTAssertFalse(check.accepts(peer, proof: Data(repeating: 0, count: 32)))
    }

    func testSignedDirectory() throws {
        let account = UUID()
        let signing = Curve25519.Signing.PrivateKey()
        let peer = PeerKeys(deviceId: UUID(), signingKey: signing.publicKey.rawRepresentation,
                            agreementKey: Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation)
        let own = PeerKeys(deviceId: UUID(), signingKey: Curve25519.Signing.PrivateKey().publicKey.rawRepresentation,
                           agreementKey: Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation)
        let secret = Data(repeating: 9, count: 32)
        let check = LinkConfirmation(account: account, own: own, secret: secret)
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret),
                                         info: Data("ultima-link-confirmation-1 approver".utf8), outputByteCount: 32)
        let proof = Data(HMAC<SHA256>.authenticationCode(for: account.bytes + peer.bytes + own.bytes, using: key))
        let statement = Data("ultima-device-key-signature-1".utf8) + account.bytes + own.bytes + peer.deviceId.bytes
        let valid = try signing.signature(for: statement)
        func directory(_ signature: Data) -> [DirectoryEntry] {
            let answer = DirectoryEntry.Signature(signerId: peer.deviceId, signature: signature.hex, proof: proof.hex)
            return [
                DirectoryEntry(deviceId: own.deviceId, signingKey: own.signingKey.hex,
                               agreementKey: own.agreementKey.hex, signatures: [answer]),
                DirectoryEntry(deviceId: peer.deviceId, signingKey: peer.signingKey.hex,
                               agreementKey: peer.agreementKey.hex, signatures: nil)
            ]
        }
        let comparison = NumberPairing(own: own, opening: secret, target: peer.deviceId)
        let other = NumberPairing(own: own, opening: secret, target: UUID())
        let approver = NumberPairing.commitment(opening: proof, keys: peer)
        XCTAssertEqual(try comparison.verifiedPeer(in: directory(valid), account: account, approver: approver), peer)
        XCTAssertThrowsError(try other.verifiedPeer(in: directory(valid), account: account, approver: approver))
        XCTAssertNil(try comparison.verifiedPeer(in: directory(valid), account: account, approver: secret))
        XCTAssertThrowsError(try comparison.verifiedPeer(in: directory(valid), account: UUID(), approver: approver))
        XCTAssertEqual(check.verifiedPeer(in: directory(valid)), peer)
        XCTAssertNil(check.verifiedPeer(in: directory(Data(repeating: 0, count: 64))))
        XCTAssertNil(check.verifiedPeer(in: directory(valid) + directory(valid)))
    }

    func testLANAddressRequiresExactSubjectAlternativeName() {
        func field(_ tag: UInt8, _ body: Data) -> Data { Data([tag, UInt8(body.count)]) + body }
        let ip = Data([192, 168, 1, 23])
        let oid = field(6, Data([0x55, 0x1d, 0x11]))
        func fixture(_ tag: UInt8, extra: Data = Data()) -> Data {
            let names = field(0x30, field(tag, ip))
            let san = field(0x30, oid + field(4, names))
            let extensions = field(0xa3, field(0x30, san + extra))
            let prefix = field(0xa0, Data([2, 1, 2])) + field(2, Data([1]))
            let fields = Data(Array(repeating: [UInt8(0x30), 0], count: 5).joined())
            return field(0x30, field(0x30, prefix + fields + extensions))
        }
        let valid = fixture(0x87)
        XCTAssertTrue(LANCertificate.hasAddress(valid, ip: ip))
        XCTAssertFalse(LANCertificate.hasAddress(valid, ip: Data([192, 168, 1, 24])))
        XCTAssertFalse(LANCertificate.hasAddress(fixture(0x82), ip: ip))
        XCTAssertFalse(LANCertificate.hasAddress(fixture(0x87, extra: field(0x30, oid)), ip: ip))
        for length in 0..<valid.count {
            XCTAssertFalse(LANCertificate.hasAddress(valid.prefix(length), ip: ip))
        }
    }

    func testDeviceDirectory() throws {
        func device(_ age: Int64?, revoked: Bool = false) -> AccountDevice {
            AccountDevice(id: UUID(), name: "Workstation", revoked: revoked, seenSecondsAgo: age)
        }
        let local = device(0)
        let host = device(44)
        let duplicateName = device(45)
        let removed = device(0, revoked: true)
        let all = [local, duplicateName, removed, host]
        let list = try DeviceDirectory(devices: all, localID: local.id, verifiedID: host.id)
        let both = try DeviceDirectory(devices: all, localID: local.id, verifiedID: host.id,
                                       additional: [duplicateName.id, removed.id])
        XCTAssertEqual(both.computer(nil), host)
        XCTAssertEqual(both.computer(duplicateName.id), duplicateName)
        XCTAssertNil(both.computer(removed.id))
        XCTAssertEqual(list.local.id, local.id)
        XCTAssertEqual(list.verified?.id, host.id)
        XCTAssertEqual(Set(list.others.map(\.id)), [host.id, duplicateName.id])
        XCTAssertEqual(host.activity, .online)
        XCTAssertEqual(host.activity(after: 1), .offline)
        XCTAssertEqual(host.presence(after: 16), "Offline · Last seen 1 min ago")
        XCTAssertEqual(device(3600).presence(after: 0), "Offline · Last seen 1 h ago")
        XCTAssertEqual(device(.max).age(after: 30), .max)
        XCTAssertEqual(device(nil).activity(after: 60), .unknown)
        XCTAssertEqual(removed.activity, .unknown)
        XCTAssertEqual(duplicateName.activity, .offline)
        XCTAssertEqual(device(nil).activity, .unknown)
        XCTAssertEqual(device(-1).activity, .unknown)
        XCTAssertNil(try DeviceDirectory(devices: all, localID: local.id, verifiedID: removed.id).verified)
        XCTAssertThrowsError(try DeviceDirectory(devices: all + [host], localID: local.id, verifiedID: host.id))
        XCTAssertThrowsError(try DeviceDirectory(devices: all, localID: removed.id, verifiedID: host.id))
        XCTAssertThrowsError(try DeviceDirectory(devices: all, localID: UUID(), verifiedID: host.id))
    }

    func testLinks() throws {
        let code = String(repeating: "ab", count: 32)
        func parse(_ origin: String, _ version: Int = 1, extra: String = "") -> PairingLink? {
            let json = #"{"u":"\#(origin)","f":"","c":"\#(code)"\#(extra)}"#
            let payload = Data(json.utf8).base64EncodedString().replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
            return PairingLink(" ultima-pair:\(version):" + payload + "\n")
        }
        XCTAssertNotNil(parse("http://[::1]:8080"))
        XCTAssertNotNil(parse("http://127.0.0.1:8080"))
        XCTAssertNil(parse("http://192.168.1.1"))
        XCTAssertNil(parse("https://user@host"))
        XCTAssertNil(parse("https://host/path"))
        XCTAssertNil(parse("https://host", 2))
        XCTAssertNil(parse("https://host", extra: #","x":"1""#))
        let field = #","k":"\#(code)""#
        XCTAssertNil(parse("https://host", extra: field))
        let link = try XCTUnwrap(parse("https://host", 2, extra: field))
        XCTAssertEqual(link.secret?.count, 32)
        XCTAssertFalse(String(reflecting: link).contains(code))
    }
}

// A loopback-only fixture exercises the app's URLSession and Keychain in its own process.
private final class PairingServer: @unchecked Sendable {
    let queue = DispatchQueue(label: "PairingServer")
    let listener: NWListener
    private var attempts = 0

    init() throws {
        let parameters = NWParameters.tcp
        parameters.requiredLocalEndpoint = .hostPort(host: "127.0.0.1", port: .any)
        listener = try NWListener(using: parameters)
        listener.newConnectionHandler = { [weak self] connection in
            guard let self else { return }
            connection.start(queue: queue)
            receive(connection, Data())
        }
    }

    private func receive(_ connection: NWConnection, _ buffer: Data) {
        connection.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, done, error in
            guard let self, let data, error == nil, buffer.count < 8192 else { return connection.cancel() }
            let request = buffer + data
            let text = String(decoding: request, as: UTF8.self)
            let parts = text.components(separatedBy: "\r\n\r\n")
            if parts.count < 2 || (text.hasPrefix("POST ") && !parts[1].hasSuffix("}")) {
                if done { connection.cancel() } else { receive(connection, request) }
                return
            }
            var status = "401 Unauthorized"
            var json: [String: Any] = [:]
            if text.hasPrefix("POST /v1/pair/join "),
               let fields = try? JSONDecoder().decode([String: String].self, from: Data(parts[1].utf8)),
               let device = fields["deviceId"], fields.count == 3 {
                attempts += 1
                status = "200 OK"
                switch attempts {
                case 1: json["status"] = "pending_confirmation"
                case 2: status = "400 Bad Request"
                default:
                    let identity = ["deviceId": attempts == 3 ? UUID().wireID : device,
                                    "accountId": "11111111-2222-4333-8444-555555555555"]
                    json = ["status": "paired", "identity": identity, "credential": String(repeating: "bc", count: 32)]
                }
            }
            guard let body = try? JSONSerialization.data(withJSONObject: json) else { return connection.cancel() }
            let header = "HTTP/1.1 \(status)\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
            connection.send(content: Data(header.utf8) + body, completion: .contentProcessed { _ in connection.cancel() })
        }
    }
}

extension PairingTests {
    @MainActor
    func testEnrollment() throws {
        continueAfterFailure = false
        let server = try PairingServer()
        let ready = expectation(description: "Loopback server ready")
        server.listener.stateUpdateHandler = { if case .ready = $0 { ready.fulfill() } }
        server.listener.start(queue: server.queue)
        defer { server.listener.cancel() }
        wait(for: [ready], timeout: 5)
        let port = try XCTUnwrap(server.listener.port)
        let origin = "http://127.0.0.1:\(port)"
        let code = String(repeating: "a", count: 64)
        let json = #"{"u":"\#(origin)","f":"","c":"\#(code)"}"#
        let app = XCUIApplication()
        app.launch()
        app.buttons["Pair device"].tap()
        let field = app.secureTextFields.firstMatch
        guard field.waitForExistence(timeout: 5) else {
            throw XCTSkip("Requires a simulator without an existing enrollment")
        }
        field.tap()
        field.typeText("ultima-pair:1:" + Data(json.utf8).base64EncodedString())
        app.buttons["Review link"].tap()
        XCTAssertTrue(app.staticTexts[origin].waitForExistence(timeout: 4))
        for prefix in ["Approve this", "Link unavailable", "The account or device", "The server rejected"] {
            app.buttons["Join or check approval"].tap()
            XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label BEGINSWITH %@", prefix))
                .firstMatch.waitForExistence(timeout: 5))
        }
        app.launch()
        app.buttons["Pair device"].tap()
        XCTAssertTrue(app.staticTexts[origin].waitForExistence(timeout: 5))
        app.buttons["Sign out"].tap()
        app.buttons["Sign out locally"].tap()
        XCTAssertTrue(field.waitForExistence(timeout: 5))
    }
}
