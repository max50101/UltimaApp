import Foundation
import Security
import Network
import CryptoKit

enum PairingError: String, Error {
    case rejected = "The server rejected this change. Refresh and retry."
    case unavailable = "Link unavailable, expired or already used. Create a fresh link."
    case identity = "The account or device identity differs. Access is blocked."
    case revoked = "The server rejected this credential. Check for revocation on your computer."
    case transport = "Could not verify or reach the server. Check the address and certificate."
    case storage = "Keychain unavailable. Unlock your iPhone and retry."
    case pending = "Approve this iPhone on your computer, then check again."
    case waiting = "Enrolled. Waiting for the computer’s signed key confirmation."
    case changed = "Device keys missing or changed. Peer verification blocked."
}

struct Enrollment: Codable {
    struct Identity: Codable {
        let deviceId: UUID
        let accountId: UUID
        var accountNumber: String?
    }
    let identity: Identity
    let origin: URL
    let pin: String
    let credential: String
    let signing: Data
    let agreement: Data
    var peer: PeerKeys?
    var additionalPeers: [PeerKeys]?
    // The app and its Share extension read the same Keychain enrollment.
    var vpnAddress: String?

    var peers: [PeerKeys] { [peer].compactMap { $0 } + (additionalPeers ?? []) }

    mutating func confirm(_ keys: PeerKeys) throws {
        if let prior = peers.first(where: { $0.deviceId == keys.deviceId }) {
            guard prior == keys else { throw PairingError.changed }
            return
        }
        if peer == nil { peer = keys } else { additionalPeers = (additionalPeers ?? []) + [keys] }
    }

    func publicKeys() throws -> PeerKeys {
        try PeerKeys(deviceId: identity.deviceId,
                     signingKey: Curve25519.Signing.PrivateKey(rawRepresentation: signing).publicKey.rawRepresentation,
                     agreementKey: Curve25519.KeyAgreement.PrivateKey(rawRepresentation: agreement).publicKey.rawRepresentation)
    }

    private static var query: [String: Any] {
        [kSecClass as String: kSecClassGenericPassword, kSecAttrService as String: "app.ultima.ios.enrollment",
         kSecAttrAccount as String: "current"]
    }

    static func load() throws -> Enrollment? {
        var request = query
        request[kSecReturnData as String] = true
        var item: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &item)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = item as? Data,
              let value = try? JSONDecoder().decode(Self.self, from: data) else { throw PairingError.storage }
        return value
    }

    func save() throws {
        let attributes: [String: Any] = [kSecValueData as String: try JSONEncoder().encode(self),
                                         kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        let result = SecItemAdd(Self.query.merging(attributes) { _, value in value } as CFDictionary, nil)
        if result == errSecDuplicateItem {
            guard try Self.load()?.identity.deviceId == identity.deviceId,
                  SecItemUpdate(Self.query as CFDictionary, attributes as CFDictionary) == errSecSuccess
            else { throw PairingError.storage }
        } else if result != errSecSuccess { throw PairingError.storage }
    }

    static func forget() throws {
        let status = SecItemDelete(query as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw PairingError.storage }
    }
}

final class ServerTrust: NSObject, URLSessionTaskDelegate {
    let pin: String
    init(_ pin: String) { self.pin = pin }

    private func evaluate(_ trust: SecTrust, leaf: SecCertificate, host: String) -> Bool {
        var error: CFError?
        if SecTrustEvaluateWithError(trust, &error) { return true }
        guard let error, CFErrorGetCode(error) == errSecCertificateValidityPeriodTooLong,
              SecTrustGetCertificateCount(trust) == 1, LANCertificate.matches(leaf, host: host),
              SecTrustSetPolicies(trust, SecPolicyCreateBasicX509()) == errSecSuccess else { return false }
        return SecTrustEvaluateWithError(trust, nil)
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping @Sendable (URLRequest?) -> Void) {
        completionHandler(nil)
    }

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping @Sendable (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        let space = challenge.protectionSpace
        guard space.authenticationMethod == NSURLAuthenticationMethodServerTrust else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        if pin.isEmpty { return completionHandler(.performDefaultHandling, nil) }
        guard let trust = space.serverTrust,
              let leaf = (SecTrustCopyCertificateChain(trust) as? [SecCertificate])?.first,
              Data(SHA256.hash(data: SecCertificateCopyData(leaf) as Data)).hex == pin,
              SecTrustSetAnchorCertificates(trust, [leaf] as CFArray) == errSecSuccess,
              SecTrustSetAnchorCertificatesOnly(trust, true) == errSecSuccess,
              evaluate(trust, leaf: leaf, host: space.host) else {
            return completionHandler(.cancelAuthenticationChallenge, nil)
        }
        completionHandler(.useCredential, URLCredential(trust: trust))
    }
}

/// Only the connection path changes. The request URL, TLS host and pinned leaf stay paired.
enum VPNRoute {
    static func supported(_ origin: URL, pin: String) -> Bool {
        Data(hex: pin) != nil && NumberPairing.endpoint(origin.absoluteString, discovered: true) != nil &&
            origin.host.flatMap({ IPv4Address($0) }) != nil && origin.host?.hasPrefix("169.254.") == false
    }

    static func saved(_ origin: URL, pin: String) throws -> String {
        guard supported(origin, pin: pin), let account = try Enrollment.load(),
              account.origin == origin, account.pin == pin else { return "" }
        return account.vpnAddress ?? ""
    }

    static func apply(_ config: URLSessionConfiguration, origin: URL, pin: String,
                      candidate: String? = nil) throws {
        let address = try candidate ?? saved(origin, pin: pin)
        guard !address.isEmpty else { return }
        guard supported(origin, pin: pin), let ip = IPv4Address(address),
              !address.hasPrefix("169.254."),
              NumberPairing.endpoint("https://\(address):8443", discovered: true) != nil,
              let value = origin.port, let number = UInt16(exactly: value),
              let port = NWEndpoint.Port(rawValue: number) else { throw PairingError.transport }
        let proxy = ProxyConfiguration(httpCONNECTProxy: .hostPort(host: .ipv4(ip), port: port), tlsOptions: nil)
        config.proxyConfigurations = [proxy]
    }
}

actor PairingClient {
    private var grant: Enrollment?
    private var routeCache: (origin: URL, pin: String, bridge: String, address: String, at: ContinuousClock.Instant)?

    // Test the paired certificate without sending credentials. A failed write is never replayed.
    func route(_ origin: URL, pin: String) async throws -> String {
        let bridge = try VPNRoute.saved(origin, pin: pin)
        guard !bridge.isEmpty else { return "" }
        if let cache = routeCache, cache.origin == origin, cache.pin == pin, cache.bridge == bridge,
           cache.at.duration(to: .now) < .seconds(10) { return cache.address }
        let address: String
        do {
            try await checkServer(origin, pin: pin, candidate: "")
            address = ""
        } catch {
            try Task.checkCancellation()
            try await checkServer(origin, pin: pin, candidate: bridge)
            address = bridge
        }
        guard try VPNRoute.saved(origin, pin: pin) == bridge else { throw PairingError.transport }
        routeCache = (origin, pin, bridge, address, .now)
        return address
    }

    func load() throws -> Enrollment? { try Enrollment.load() }

    func forget() throws {
        try Enrollment.forget()
        routeCache = nil
        grant = nil
    }

    private func session(_ origin: URL, pin: String, candidate: String? = nil) throws -> URLSession {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.timeoutIntervalForResource = 15
        try VPNRoute.apply(configuration, origin: origin, pin: pin, candidate: candidate)
        return URLSession(configuration: configuration, delegate: ServerTrust(pin), delegateQueue: nil)
    }

    func inbox(for device: UUID, verifiedRecipient: UUID? = nil) async throws -> InboxTransfer {
        guard let saved = try load(), saved.identity.deviceId == device else { throw PairingError.identity }
        let account = try await verify(saved, secret: nil, publish: false)
        if let verifiedRecipient, !account.peers.contains(where: { $0.deviceId == verifiedRecipient }) {
            throw TransferError.permission
        }
        let address = try await route(account.origin, pin: account.pin)
        let session = try session(account.origin, pin: account.pin, candidate: address)
        let base = account.origin.appending(path: "v1/inbox/files")
        return InboxTransfer(device: device, close: { session.invalidateAndCancel() }) { path, query, body in
            var url = path.isEmpty ? base : base.appending(path: path)
            if !query.isEmpty { url.append(queryItems: query) }
            var request = URLRequest(url: url)
            request.setValue("Bearer " + account.credential, forHTTPHeaderField: "Authorization")
            if let body {
                request.httpMethod = "POST"
                request.httpBody = body
                request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            }
            let (data, response) = try await session.data(for: request)
            guard let http = response as? HTTPURLResponse else { throw TransferError.unavailable }
            switch http.statusCode {
            case 200 where data.count <= 524288: return data
            case 401, 403: throw TransferError.permission
            case 409: throw TransferError.integrity
            case 429: throw TransferError.quota
            default: throw TransferError.unavailable
            }
        }
    }

    func request(_ origin: URL, pin: String, path: String, token: String? = nil,
                         body: [String: String]? = nil, json: Data? = nil, query: [URLQueryItem] = [],
                         candidate: String? = nil) async throws -> Data {
        let address: String
        if let candidate { address = candidate }
        else { address = try await route(origin, pin: pin) }
        let session = try session(origin, pin: pin, candidate: address)
        defer { session.invalidateAndCancel() }
        var url = origin.appending(path: path)
        if !query.isEmpty { url.append(queryItems: query) }
        var request = URLRequest(url: url)
        if let candidate { request.timeoutInterval = candidate.isEmpty ? 1.2 : 3.5 }
        if let token { request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization") }
        if let payload = try json ?? body.map({ try JSONEncoder().encode($0) }) {
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = payload
        }
        let (data, response) = try await session.data(for: request)
        guard let http = response as? HTTPURLResponse else { throw PairingError.transport }
        if path == "v1/inbox/text", json != nil {
            if http.statusCode == 403 { throw MessageError.unavailable }
            if http.statusCode == 429 { throw MessageError.quota }
        }
        if (path == "v1/sync/push" || path == "v1/time/command") && [400, 409].contains(http.statusCode) {
            throw PairingError.rejected
        }
        switch http.statusCode {
        case 200, 204: return data
        case 401 where token != nil, 403 where token != nil: throw PairingError.revoked
        case 400, 401, 403, 409, 410: throw token == nil ? PairingError.unavailable : PairingError.transport
        default: throw PairingError.transport
        }
    }

    func devices(for enrollment: Enrollment) async throws -> DeviceDirectory {
        let checked = try await verify(enrollment, secret: nil, publish: false)
        let data = try await request(checked.origin, pin: checked.pin, path: "v1/devices", token: checked.credential)
        let devices = try JSONDecoder().decode([AccountDevice].self, from: data)
        return try DeviceDirectory(devices: devices, localID: checked.identity.deviceId,
                                   verifiedID: checked.peer?.deviceId,
                                   additional: Set(checked.peers.map(\.deviceId)))
    }

    func setVPNRoute(_ address: String, for account: Enrollment) async throws {
        guard VPNRoute.supported(account.origin, pin: account.pin) else { throw PairingError.identity }
        if !address.isEmpty {
            try await checkServer(account.origin, pin: account.pin, candidate: address)
        }
        guard var current = try load(), current.identity.deviceId == account.identity.deviceId,
              current.origin == account.origin, current.pin == account.pin else { throw PairingError.identity }
        routeCache = nil
        current.vpnAddress = address.isEmpty ? nil : address
        try current.save()
    }

    func checkServer(_ origin: URL, pin: String, candidate: String? = nil) async throws {
        struct Health: Decodable {
            let status: String
            let protocolVersion: Int
        }
        let data = try await request(origin, pin: pin, path: "health", candidate: candidate)
        let health = try JSONDecoder().decode(Health.self, from: data)
        guard health.status == "ok", health.protocolVersion == 1 else { throw PairingError.transport }
    }

    func join(_ link: PairingLink, id: UUID) async throws -> Enrollment {
        struct Reply: Decodable {
            let status: String
            let identity: Enrollment.Identity?
            let credential: String?
        }
        if let grant {
            guard grant.identity.deviceId == id else {
                self.grant = nil
                throw PairingError.storage
            }
            try grant.save()
            self.grant = nil
            return grant
        }
        guard try Enrollment.load() == nil else { throw PairingError.identity }
        let data = try await request(link.origin, pin: link.fingerprint, path: "v1/pair/join",
                                     body: ["code": link.code, "deviceId": id.wireID, "deviceName": "iPhone"])
        let reply = try JSONDecoder().decode(Reply.self, from: data)
        if reply.status == "pending_confirmation" { throw PairingError.pending }
        guard reply.status == "paired", let identity = reply.identity, identity.deviceId == id,
              let credential = reply.credential, Data(hex: credential) != nil else { throw PairingError.identity }
        let value = Enrollment(identity: identity, origin: link.origin, pin: link.fingerprint,
                               credential: credential, signing: Curve25519.Signing.PrivateKey().rawRepresentation,
                               agreement: Curve25519.KeyAgreement.PrivateKey().rawRepresentation)
        grant = value
        try value.save()
        grant = nil
        return value
    }

    func verify(_ account: Enrollment, secret: Data?, publish: Bool) async throws -> Enrollment {
        var value = account
        let data = try await request(value.origin, pin: value.pin, path: "v1/me", token: value.credential)
        let identity = try JSONDecoder().decode(Enrollment.Identity.self, from: data)
        guard identity.deviceId == value.identity.deviceId, identity.accountId == value.identity.accountId
        else { throw PairingError.identity }
        let own = try value.publicKeys()
        let confirmation = secret.map { LinkConfirmation(account: identity.accountId, own: own, secret: $0) }
        if publish {
            var body = ["signingKey": own.signingKey.hex, "agreementKey": own.agreementKey.hex]
            body["proof"] = confirmation?.proof
            _ = try await request(value.origin, pin: value.pin, path: "v1/devices/\(identity.deviceId.wireID)/keys",
                                  token: value.credential, body: body)
        }
        let directory = try await request(value.origin, pin: value.pin, path: "v1/devices/keys", token: value.credential)
        let entries = try JSONDecoder().decode([DirectoryEntry].self, from: directory)
        guard Set(entries.map(\.deviceId)).count == entries.count,
              entries.first(where: { $0.deviceId == own.deviceId })?.keys == own else { throw PairingError.changed }
        if !value.peers.isEmpty {
            let current = value.peers.filter { peer in
                entries.first(where: { $0.deviceId == peer.deviceId })?.keys == peer
            }
            // Only use peers whose keys still match. Leave the pinned keys in Keychain.
            value.peer = current.first
            value.additionalPeers = Array(current.dropFirst())
        } else if let confirmation {
            guard let peer = confirmation.verifiedPeer(in: entries) else { throw PairingError.waiting }
            value.peer = peer
            try value.save()
        }
        return value
    }
}
