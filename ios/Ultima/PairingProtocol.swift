import Foundation
import CryptoKit

extension Data {
    init?(hex: String, bytes: Int = 32) {
        guard hex.utf8.count == bytes * 2, hex.allSatisfy({ "0123456789abcdef".contains($0) }) else { return nil }
        self.init()
        var remaining = hex[...]
        while !remaining.isEmpty {
            guard let byte = UInt8(remaining.prefix(2), radix: 16) else { return nil }
            append(byte)
            remaining = remaining.dropFirst(2)
        }
    }

    var hex: String { map { String(format: "%02x", $0) }.joined() }
}

struct PairingLink: CustomStringConvertible, CustomDebugStringConvertible {
    let origin: URL
    let fingerprint: String
    let code: String
    let secret: Data?
    var description: String { "PairingLink(redacted)" }
    var debugDescription: String { description }

    init?(_ text: String) {
        let link = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let second = link.hasPrefix("ultima-pair:2:")
        guard link.utf8.count <= 1024, second || link.hasPrefix("ultima-pair:1:") else { return nil }
        let payload = String(link.dropFirst("ultima-pair:1:".count))
        guard payload.wholeMatch(of: /[A-Za-z0-9_-]+={0,2}/) != nil,
              !payload.contains("=") || payload.count.isMultiple(of: 4) else { return nil }
        let padded = payload.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
            + String(repeating: "=", count: (4 - payload.count % 4) % 4)
        guard let data = Data(base64Encoded: padded), let json = String(data: data, encoding: .utf8),
              let match = json.wholeMatch(of: #/\{"u":"([^"\\]{1,300})","f":"([a-f0-9]{64}|)","c":"([a-f0-9]{64})"(?:,"k":"([a-f0-9]{64})")?\}/#),
              second == (match.4 != nil),
              let parts = match.1.wholeMatch(of: #/(https?)://([A-Za-z0-9.-]{1,253}|\[[0-9A-Fa-f:]{2,45}\])(?::([0-9]{1,5}))?/#),
              parts.1 == "https" || parts.2 == "127.0.0.1" || parts.2 == "[::1]",
              let url = URL(string: String(match.1), encodingInvalidCharacters: false),
              url.host != nil, (1...65535).contains(url.port ?? 443) else { return nil }
        origin = url
        fingerprint = String(match.2)
        code = String(match.3)
        secret = match.4.flatMap { Data(hex: String($0)) }
    }
}

extension UUID {
    var wireID: String { uuidString.lowercased() }
    var bytes: Data { withUnsafeBytes(of: uuid) { Data($0) } }
}

struct PeerKeys: Codable, Equatable {
    let deviceId: UUID
    let signingKey: Data
    let agreementKey: Data
    var bytes: Data { deviceId.bytes + signingKey + agreementKey }
}

struct DirectoryEntry: Decodable {
    struct Signature: Decodable {
        let signerId: UUID
        let signature: String
        let proof: String?
    }
    let deviceId: UUID
    let signingKey: String
    let agreementKey: String
    let signatures: [Signature]?

    var keys: PeerKeys? {
        guard let signing = Data(hex: signingKey), let agreement = Data(hex: agreementKey) else { return nil }
        return PeerKeys(deviceId: deviceId, signingKey: signing, agreementKey: agreement)
    }
}

struct LinkConfirmation {
    let account: UUID
    let own: PeerKeys
    let secret: Data

    private func key(_ role: String) -> SymmetricKey {
        HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret),
                               info: Data("ultima-link-confirmation-1 \(role)".utf8), outputByteCount: 32)
    }

    var proof: String {
        Data(HMAC<SHA256>.authenticationCode(for: account.bytes + own.bytes, using: key("new device"))).hex
    }

    func accepts(_ peer: PeerKeys, proof: Data) -> Bool {
        peer.deviceId != own.deviceId && HMAC<SHA256>.isValidAuthenticationCode(
            proof, authenticating: account.bytes + peer.bytes + own.bytes, using: key("approver"))
    }

    func verifiedPeer(in directory: [DirectoryEntry]) -> PeerKeys? {
        guard Set(directory.map(\.deviceId)).count == directory.count,
              let mine = directory.first(where: { $0.deviceId == own.deviceId }), mine.keys == own else { return nil }
        for signature in mine.signatures ?? [] {
            guard let proof = signature.proof.flatMap({ Data(hex: $0) }),
                  let peer = directory.first(where: { $0.deviceId == signature.signerId })?.keys,
                  accepts(peer, proof: proof),
                  let verifier = try? Curve25519.Signing.PublicKey(rawRepresentation: peer.signingKey),
                  let bytes = Data(hex: signature.signature, bytes: 64) else { continue }
            let statement = Data("ultima-device-key-signature-1".utf8) + account.bytes + own.bytes + peer.deviceId.bytes
            if verifier.isValidSignature(bytes, for: statement) { return peer }
        }
        return nil
    }
}
