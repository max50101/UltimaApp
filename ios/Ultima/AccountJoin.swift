import Foundation
import CryptoKit
import Synchronization

// Observe the first TLS certificate without transmitting credentials or an
// account number. All subsequent requests use the regular pinned session.
private final class CertificateProbe: NSObject, URLSessionDelegate {
    private let fingerprint = Mutex<String?>(nil)

    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping @Sendable (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if let trust = challenge.protectionSpace.serverTrust,
           let leaf = (SecTrustCopyCertificateChain(trust) as? [SecCertificate])?.first {
            let hash = Data(SHA256.hash(data: SecCertificateCopyData(leaf) as Data)).hex
            fingerprint.withLock { $0 = hash }
        }
        completionHandler(.cancelAuthenticationChallenge, nil)
    }

    func read(_ url: URL) async throws -> String {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForResource = 10
        config.urlCredentialStorage = nil
        let session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        defer { session.invalidateAndCancel() }
        _ = try? await session.data(from: url.appending(path: "health"))
        try Task.checkCancellation()
        guard let pin = fingerprint.withLock({ $0 }) else { throw NumberError.certificate }
        return pin
    }
}

private struct JoinTicket: Decodable {
    let requestId: String
    let secret: String
}

private struct JoinStatus: Decodable {
    let state: String
    let approverValue: String?
    let identity: Enrollment.Identity?
    let credential: String?
}

struct PendingComparison {
    let pairing: NumberPairing
    let account: Enrollment
    let approver: Data
    let deadline: ContinuousClock.Instant
}

// Record counts only. No account IDs, codes, key openings or tickets persist.
private enum ComparisonLimits {
    static func recent(_ key: String) -> [Double] {
        let times = UserDefaults.standard.array(forKey: key) as? [Double] ?? []
        return times.filter { Date().timeIntervalSince1970 - $0 < 3600 }
    }

    static func record(_ key: String) {
        UserDefaults.standard.set(recent(key) + [Date().timeIntervalSince1970], forKey: key)
    }

    static func start() throws {
        guard recent("comparisonStarts").count < 6, recent("comparisonInterruptions").count < 2
        else { throw NumberError.limited }
        record("comparisonStarts")
    }
}

extension PairingClient {
    func compare(origin: URL?, digits: String?, target: AccountDevice?,
                 display: @escaping @MainActor @Sendable (String) -> Void) async throws -> PendingComparison {
        struct Start: Encodable {
            let accountNumber: String
            let deviceId: String
            let deviceName = "iPhone"
            let commitment: String
            let confirmOnly: Bool
            let form: String
        }
        let existing = try load()
        let number: String
        let endpoint: URL
        let pin: String
        let signing: Data
        let agreement: Data
        let device: UUID
        if let existing, let target {
            let directory = try await devices(for: existing)
            guard directory.others.contains(where: { $0.id == target.id }),
                  !directory.verifiedIDs.contains(target.id) else { throw PairingError.identity }
            let me = try await request(existing.origin, pin: existing.pin, path: "v1/me", token: existing.credential)
            let identity = try JSONDecoder().decode(Enrollment.Identity.self, from: me)
            guard identity.accountId == existing.identity.accountId, identity.deviceId == existing.identity.deviceId,
                  let digits = identity.accountNumber, NumberPairing.digits(digits) == digits else { throw NumberError.missing }
            number = digits
            endpoint = existing.origin
            pin = existing.pin
            device = identity.deviceId
            signing = existing.signing
            agreement = existing.agreement
        } else {
            guard existing == nil, target == nil, let origin, origin.scheme == "https",
                  let digits, NumberPairing.digits(digits) == digits else { throw NumberError.invalid }
            number = digits
            endpoint = origin
            pin = try await CertificateProbe().read(origin)
            device = UUID()
            signing = Curve25519.Signing.PrivateKey().rawRepresentation
            agreement = Curve25519.KeyAgreement.PrivateKey().rawRepresentation
        }
        let own = try PeerKeys(deviceId: device,
            signingKey: Curve25519.Signing.PrivateKey(rawRepresentation: signing).publicKey.rawRepresentation,
            agreementKey: Curve25519.KeyAgreement.PrivateKey(rawRepresentation: agreement).publicKey.rawRepresentation)
        let opening = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        let pairing = NumberPairing(own: own, opening: opening, target: target?.id)
        let start = Start(accountNumber: number, deviceId: device.wireID, commitment: pairing.commitment,
                          confirmOnly: existing != nil, form: pin.isEmpty ? "unpinned" : "pinned")
        try Task.checkCancellation()
        try ComparisonLimits.start()
        let deadline = ContinuousClock.now.advanced(by: .seconds(600))
        let ticketData = try await request(endpoint, pin: pin, path: "v1/join/request", json: JSONEncoder().encode(start))
        let ticket = try JSONDecoder().decode(JoinTicket.self, from: ticketData)
        guard UUID(uuidString: ticket.requestId)?.wireID == ticket.requestId,
              Data(hex: ticket.secret) != nil else { throw NumberError.invalid }
        let poll = ["requestId": ticket.requestId, "secret": ticket.secret]
        var approver: Data?
        var shown = false
        do {
            while ContinuousClock.now < deadline {
                try await Task.sleep(for: .seconds(2))
                let data = try await request(endpoint, pin: pin, path: "v1/join/status", body: poll)
                var status = try JSONDecoder().decode(JoinStatus.self, from: data)
                if status.state == "WAITING_FOR_APPROVER", approver == nil { continue }
                if status.state == "WAITING_FOR_REVEAL" {
                    guard approver == nil, let value = status.approverValue.flatMap({ Data(hex: $0) })
                    else { throw NumberError.invalid }
                    approver = value
                    var reveal = poll
                    reveal["value"] = pairing.value.hex
                    let reply = try await request(endpoint, pin: pin, path: "v1/join/reveal", body: reveal)
                    status = try JSONDecoder().decode(JoinStatus.self, from: reply)
                }
                if status.state == "DECLINED" || status.state == "EXPIRED" { throw NumberError.refused }
                guard let approver, status.approverValue == approver.hex, ContinuousClock.now < deadline
                else { throw NumberError.invalid }
                if status.state == "READY_TO_COMPARE" {
                    if !shown {
                        let code = try NumberPairing.code(pin: pin, id: ticket.requestId, value: pairing.value, approver: approver)
                        try Task.checkCancellation()
                        await display(code)
                        shown = true
                    }
                    continue
                }
                guard status.state == "ALLOWED", shown else { throw NumberError.invalid }
                let account: Enrollment
                if let existing {
                    guard status.credential == nil, status.identity == nil else { throw NumberError.invalid }
                    account = existing
                } else {
                    guard let identity = status.identity, identity.deviceId == device, identity.accountNumber == number,
                          let token = status.credential, Data(hex: token) != nil else { throw PairingError.identity }
                    account = Enrollment(identity: identity, origin: endpoint, pin: pin, credential: token,
                                         signing: signing, agreement: agreement)
                }
                return PendingComparison(pairing: pairing, account: account, approver: approver, deadline: deadline)
            }
            throw NumberError.expired
        } catch {
            if approver != nil && !shown {
                ComparisonLimits.record("comparisonInterruptions")
                throw NumberError.interrupted
            }
            throw error
        }
    }

    func confirm(_ pending: PendingComparison) async throws -> Enrollment {
        var account = pending.account
        let own = pending.pairing.own
        let saved = try load()
        guard saved?.credential == account.credential || (saved == nil && pending.pairing.target == nil),
              ContinuousClock.now < pending.deadline else { throw NumberError.expired }
        try Task.checkCancellation()
        let body = ["signingKey": own.signingKey.hex, "agreementKey": own.agreementKey.hex,
                    "proof": pending.pairing.opening.hex]
        _ = try await request(account.origin, pin: account.pin, path: "v1/devices/\(own.deviceId.wireID)/keys",
                              token: account.credential, body: body)
        if saved == nil { try account.save() }
        for _ in 0..<30 {
            try Task.checkCancellation()
            guard ContinuousClock.now < pending.deadline else { throw NumberError.expired }
            let data = try await request(account.origin, pin: account.pin, path: "v1/devices/keys", token: account.credential)
            let directory = try JSONDecoder().decode([DirectoryEntry].self, from: data)
            if let peer = try pending.pairing.verifiedPeer(in: directory, account: account.identity.accountId,
                                                           approver: pending.approver) {
                try account.confirm(peer)
                let statement = Data("ultima-device-key-signature-1".utf8) + account.identity.accountId.bytes
                    + peer.bytes + own.deviceId.bytes
                let signature = try Curve25519.Signing.PrivateKey(rawRepresentation: account.signing).signature(for: statement)
                _ = try await request(account.origin, pin: account.pin, path: "v1/devices/\(peer.deviceId.wireID)/signature",
                    token: account.credential, body: ["signingKey": peer.signingKey.hex,
                        "agreementKey": peer.agreementKey.hex, "signature": signature.hex])
                try Task.checkCancellation()
                guard try load()?.credential == account.credential else { throw PairingError.identity }
                try account.save()
                return account
            }
            try await Task.sleep(for: .seconds(2))
        }
        throw NumberError.wrongPeer
    }
}
