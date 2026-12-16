import CryptoKit
import Foundation

enum TransferError: String, Error {
    case name = "Choose a regular file with a safe name."
    case size = "Choose a file up to 64 MiB."
    case integrity = "The file didn’t match its expected size or checksum."
    case unavailable = "File unavailable. Refresh Inbox and try again."
    case quota = "Account storage is full. Wait for older transfers to expire."
    case permission = "Device access changed. Refresh your devices."
    case uncertain = "Delivery couldn’t be confirmed. Check the recipient’s Inbox before sending again."
    case cleanup = "Upload stopped. The server couldn’t confirm removal of the partial upload."
}

struct InboxFile: Decodable, Identifiable {
    let id: UUID
    let senderDeviceId: UUID
    let senderName: String
    let recipientDeviceId: UUID
    let fileName: String
    let size: Int
    let sha256: String
    let offset: Int
    let state: String

    static let maxBytes = 64 * 1024 * 1024

    static func safeName(_ name: String) -> Bool {
        !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            name != "." && name != ".." && name.utf8.count <= 255 &&
            name.rangeOfCharacter(from: .controlCharacters.union(CharacterSet(charactersIn: "/\\:"))) == nil
    }

    func validate(for device: UUID) throws {
        guard recipientDeviceId == device, state == "READY", size == offset,
              (0...Self.maxBytes).contains(size), Data(hex: sha256) != nil else { throw TransferError.integrity }
        guard Self.safeName(fileName) else { throw TransferError.name }
    }
}

// Staging stays private until the user chooses a destination in Files.
final class StagedFile: Identifiable, Sendable {
    let id = UUID()
    let file: InboxFile
    let url: URL
    private let folder: URL

    fileprivate init(_ file: InboxFile) throws {
        self.file = file
        folder = FileManager.default.temporaryDirectory.appending(component: id.wireID, directoryHint: .isDirectory)
        url = folder.appending(component: file.fileName, directoryHint: .notDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
    }

    deinit { try? FileManager.default.removeItem(at: folder) }
}

actor InboxTransfer {
    typealias Progress = @Sendable @MainActor (Double) -> Void
    private struct Chunk: Codable { let offset: Int; let data: Data }
    private struct Start: Encodable {
        let id: String
        let recipientDeviceId: String
        let fileName: String
        let size: Int
        let sha256: String
    }

    private static let chunkSize = 262_144
    private let device: UUID
    private let send: @Sendable (String, [URLQueryItem], Data?) async throws -> Data

    private let close: @Sendable () -> Void

    init(device: UUID, close: @escaping @Sendable () -> Void = {},
         send: @escaping @Sendable (String, [URLQueryItem], Data?) async throws -> Data) {
        self.device = device
        self.send = send
        self.close = close
    }

    deinit { close() }

    func list() async throws -> [InboxFile] {
        struct Listing: Decodable { let files: [InboxFile] }
        let data = try await send("", [], nil)
        let files = try JSONDecoder().decode(Listing.self, from: data).files
        guard Set(files.map(\.id)).count == files.count else { throw TransferError.integrity }
        for file in files { try file.validate(for: device) }
        return files
    }

    func upload(_ url: URL, to recipient: UUID, progress: Progress) async throws {
        guard recipient != device else { throw TransferError.permission }
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let name = url.lastPathComponent
        let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true, InboxFile.safeName(name)
        else { throw TransferError.name }
        let handle = try FileHandle(forReadingFrom: url)
        defer { try? handle.close() }
        var hash = SHA256()
        var size = 0
        while let part = try handle.read(upToCount: Self.chunkSize), !part.isEmpty {
            try Task.checkCancellation()
            size += part.count
            guard size <= InboxFile.maxBytes else { throw TransferError.size }
            hash.update(data: part)
        }
        try handle.seek(toOffset: 0)
        let id = UUID()
        let digest = Data(hash.finalize()).hex
        let start = Start(id: id.wireID, recipientDeviceId: recipient.wireID, fileName: name, size: size, sha256: digest)

        func check(_ data: Data, offset: Int, state: String) throws {
            let file = try JSONDecoder().decode(InboxFile.self, from: data)
            guard file.id == id, file.senderDeviceId == device, file.recipientDeviceId == recipient,
                  file.size == size, file.fileName == name, file.sha256 == digest,
                  file.offset == offset, file.state == state else { throw TransferError.integrity }
        }

        try Task.checkCancellation()
        var reserved = false
        do {
            let reply = try await send("", [], JSONEncoder().encode(start))
            reserved = true
            try check(reply, offset: 0, state: "UPLOADING")
            var offset = 0
            while offset < size {
                try Task.checkCancellation()
                guard let part = try handle.read(upToCount: min(Self.chunkSize, size - offset)), !part.isEmpty
                else { throw TransferError.integrity }
                let body = try JSONEncoder().encode(Chunk(offset: offset, data: part))
                let ack = try await send("\(id.wireID)/chunks", [], body)
                offset += part.count
                try check(ack, offset: offset, state: "UPLOADING")
                await progress(Double(offset) / Double(size))
            }
            try Task.checkCancellation()
        } catch {
            if reserved || Task.isCancelled {
                // A cancelled parent cannot perform the cleanup request itself.
                let cleanup = Task { [send] in try await send("\(id.wireID)/cancel", [], Data("{}".utf8)) }
                do { _ = try await cleanup.value } catch { throw TransferError.cleanup }
            }
            throw error
        }
        // Cancelling a READY upload would revoke delivery. Never automatically
        // cancel or repeat a finish whose response may have been lost.
        do {
            try check(try await send("\(id.wireID)/finish", [], Data("{}".utf8)), offset: size, state: "READY")
        } catch { throw TransferError.uncertain }
    }

    func download(_ file: InboxFile, progress: Progress) async throws -> StagedFile {
        try file.validate(for: device)
        let staged = try StagedFile(file)
        try Data().write(to: staged.url, options: [.withoutOverwriting, .completeFileProtection])
        let handle = try FileHandle(forWritingTo: staged.url)
        defer { try? handle.close() }
        var hash = SHA256()
        var offset = 0
        while offset < file.size {
            try Task.checkCancellation()
            let count = min(Self.chunkSize, file.size - offset)
            let query = [URLQueryItem(name: "offset", value: String(offset)), URLQueryItem(name: "count", value: String(count))]
            let data = try await send("\(file.id.wireID)/chunks", query, nil)
            let part = try JSONDecoder().decode(Chunk.self, from: data)
            guard part.offset == offset, part.data.count == count else { throw TransferError.integrity }
            try handle.write(contentsOf: part.data)
            hash.update(data: part.data)
            offset += count
            await progress(Double(offset) / Double(file.size))
        }
        try Task.checkCancellation()
        guard Data(hash.finalize()).hex == file.sha256 else { throw TransferError.integrity }
        try handle.synchronize()
        return staged
    }

    func reportSaved(_ file: InboxFile) async throws {
        struct Receipt: Decodable { let id: UUID; let savedAt: Int64 }
        try file.validate(for: device)
        let body = try JSONEncoder().encode(["sha256": file.sha256])
        let data = try await send("\(file.id.wireID)/saved", [], body)
        let receipt = try JSONDecoder().decode(Receipt.self, from: data)
        guard receipt.id == file.id else { throw TransferError.integrity }
    }
}
