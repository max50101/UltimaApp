import Foundation
import CryptoKit
import Network

enum NumberError: String, Error {
    case invalid = "The comparison changed or could not be verified. Start again."
    case refused = "The request was declined or expired."
    case expired = "The comparison expired. Start again."
    case limited = "Too many number comparisons. Wait up to an hour or use a pairing link."
    case missing = "This server did not return a nine-digit Account ID."
    case interrupted = "The comparison was interrupted. If this keeps happening, check the server before retrying."
    case wrongPeer = "The selected computer hasn’t confirmed these keys. Open Ultima on that computer and try again."
    case certificate = "Couldn’t read the server certificate. Check the HTTPS address and network."
}

struct NumberPairing {
    static func digits(_ text: String) -> String? {
        let value = text.trimmingCharacters(in: .whitespacesAndNewlines).filter { !" .-".contains($0) }
        return value.wholeMatch(of: /[0-9]{9}/) == nil ? nil : value
    }

    static func endpoint(_ text: String, discovered: Bool) -> URL? {
        let address = text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard address.utf8.count <= (discovered ? 64 : 300),
              let match = address.wholeMatch(of: #/https://([a-z0-9.-]+|\[[0-9a-f:]+\])(?::([0-9]{1,5}))?/?/#),
              let url = URL(string: address, encodingInvalidCharacters: false),
              url.host != nil, (1...65535).contains(url.port ?? 443) else { return nil }
        if discovered {
            guard match.2 != nil else { return nil }
            let host = String(match.1)
            if let ip = IPv4Address(host) {
                let b = Array(ip.rawValue)
                guard b.map(String.init).joined(separator: ".") == host,
                      b[0] == 10 || b[0] == 172 && (16...31).contains(b[1]) ||
                      b[0] == 192 && b[1] == 168 || b[0] == 169 && b[1] == 254 else { return nil }
            } else {
                guard host.first == "[", let ip = IPv6Address(String(host.dropFirst().dropLast())),
                      ip.rawValue.first.map({ $0 & 0xfe == 0xfc }) == true else { return nil }
            }
        }
        return url
    }

    static func commitment(opening: Data, keys: PeerKeys) -> Data {
        Data(SHA256.hash(data: Data("ultima-device-key-commitment-1".utf8) + opening + keys.bytes))
    }

    static func code(pin: String, id: String, value: Data, approver: Data) throws -> String {
        guard id.wholeMatch(of: /[a-zA-Z0-9-]{1,64}/) != nil, value.count == 32, approver.count == 32
        else { throw NumberError.invalid }
        var input: Data
        if pin.isEmpty {
            input = Data("ultima-join-2 no certificate".utf8)
        } else {
            guard let certificate = Data(hex: pin) else { throw NumberError.invalid }
            input = Data("ultima-join-1".utf8) + certificate
        }
        input += Data(id.utf8) + value + approver
        let integer = SHA256.hash(data: input).prefix(8).reduce(UInt64.zero) { ($0 << 8) | UInt64($1) }
        return String(format: "%06d", Int(integer % 1_000_000))
    }

    let own: PeerKeys
    let opening: Data
    let target: UUID?
    var value: Data { Self.commitment(opening: opening, keys: own) }
    var commitment: String { Data(SHA256.hash(data: value)).hex }

    func verifiedPeer(in entries: [DirectoryEntry], account: UUID, approver: Data) throws -> PeerKeys? {
        guard Set(entries.map(\.deviceId)).count == entries.count,
              let mine = entries.first(where: { $0.deviceId == own.deviceId }), mine.keys == own
        else { throw NumberError.invalid }
        for signature in mine.signatures ?? [] {
            guard signature.signerId != own.deviceId,
                  let peer = entries.first(where: { $0.deviceId == signature.signerId })?.keys,
                  let proof = signature.proof.flatMap({ Data(hex: $0) }),
                  Self.commitment(opening: proof, keys: peer) == approver,
                  let verifier = try? Curve25519.Signing.PublicKey(rawRepresentation: peer.signingKey),
                  let bytes = Data(hex: signature.signature, bytes: 64) else { continue }
            let statement = Data("ultima-device-key-signature-1".utf8) + account.bytes + own.bytes + peer.deviceId.bytes
            guard verifier.isValidSignature(bytes, for: statement) else { throw NumberError.invalid }
            guard target == nil || target == peer.deviceId else { throw NumberError.wrongPeer }
            return peer
        }
        return nil
    }
}
