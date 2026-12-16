import Foundation
import CryptoKit

enum StreamError: Error {
    case unpaired, unverified, protocolMismatch, invalidFrame, authentication, gap, withdrawn, timeout, inputRefused
}

// Viewer half of SecureHandshake.kt. The signed prologue binds both key pairs
// and the exact terminal to the account before any screen bytes are accepted.
struct ViewerHandshake {
    private static let protocolName = Data("Noise_NN_25519_ChaChaPoly_SHA256".utf8)
    private let peer: Curve25519.Signing.PublicKey
    private var ephemeral: Curve25519.KeyAgreement.PrivateKey?
    private let transcript: Data
    let offer: Data

    init(context: Data, peer: Data, ephemeral: Curve25519.KeyAgreement.PrivateKey = .init(),
         sign: (Data) throws -> Data) throws {
        self.peer = try .init(rawRepresentation: peer)
        self.ephemeral = ephemeral
        let pub = ephemeral.publicKey.rawRepresentation
        let prologue = Data(SHA256.hash(data: Self.protocolName + context))
        let hash = Data(SHA256.hash(data: prologue + pub))
        let signature = try sign(Data("Ultima-v4-viewer".utf8) + hash)
        transcript = Data(SHA256.hash(data: hash + signature))
        offer = pub + signature
    }

    mutating func finish(_ answer: Data) throws -> (ready: Data, wrapping: RecordReader, master: SymmetricKey) {
        let keys = try sessionKeys(answer)
        let box = try ChaChaPoly.seal(Data(), using: keys.toSource,
                                      nonce: RecordReader.nonce(0), authenticating: Data("ready".utf8))
        return (box.tag, keys.toViewer, keys.toSource)
    }

    // Emulator requests use nonce zero for the request itself. Only a
    // terminal or video attachment sends a ready record.
    mutating func sessionKeys(_ answer: Data) throws -> (toSource: SymmetricKey, toViewer: RecordReader) {
        guard let secret = ephemeral else { throw StreamError.authentication }
        ephemeral = nil
        guard answer.count == 112 else { throw StreamError.invalidFrame }
        let pub = answer.prefix(32)
        let hash = Data(SHA256.hash(data: transcript + pub))
        let shared = try secret.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: pub))
        let mixed = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: Self.protocolName,
                                                    sharedInfo: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        var reader = RecordReader(key: SymmetricKey(data: mixed.suffix(32)))
        let signature = try reader.open(answer.dropFirst(32), counter: 0, aad: hash)
        guard peer.isValidSignature(signature, for: Data("Ultima-v4-source".utf8) + hash)
        else { throw StreamError.authentication }
        let keys = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data()),
                                           salt: mixed.prefix(32), info: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        return (SymmetricKey(data: keys.prefix(32)), RecordReader(key: SymmetricKey(data: keys.suffix(32))))
    }
}

struct RecordReader {
    private let key: SymmetricKey
    private var next: Int64 = 0

    init(key: SymmetricKey) { self.key = key }

    static func nonce(_ counter: Int64) throws -> ChaChaPoly.Nonce {
        let bytes = withUnsafeBytes(of: counter.littleEndian) { Data($0) }
        return try ChaChaPoly.Nonce(data: Data(repeating: 0, count: 4) + bytes)
    }

    mutating func open(_ data: Data, counter: Int64, aad: Data, broadcast: Bool = false) throws -> Data {
        guard counter >= next, counter < Int64.max, broadcast || counter == next, data.count >= 16
        else { throw StreamError.authentication }
        let box = try ChaChaPoly.SealedBox(nonce: Self.nonce(counter), ciphertext: data.dropLast(16),
                                            tag: data.suffix(16))
        let plaintext = try ChaChaPoly.open(box, using: key, authenticating: aad)
        next = counter + 1
        return plaintext
    }
}
