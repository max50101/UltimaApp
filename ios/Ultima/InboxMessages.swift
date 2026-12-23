import Foundation

struct InboxMessage: Decodable, Identifiable, Sendable {
    let id: UUID
    let senderDeviceId: UUID
    let senderName: String
    let recipientDeviceId: UUID
    let text: String
    let createdAt: Int64
    let expiresAt: Int64
    let sequence: Int64
    let fileId: UUID?

    static let limit = 16_384

    static func canSend(_ text: String) -> Bool {
        text.utf8.count <= limit && text.contains { !$0.isWhitespace } && !text.utf8.contains(0)
    }
}

enum MessageError: String, Error {
    case invalid = "Enter text up to 16 KiB without null characters."
    case mismatch = "Couldn’t verify the message. Refresh your Inbox."
    case quota = "Inbox is full. Try again after older messages expire."
    case unavailable = "Recipient unavailable. Refresh your devices."
}

// The server delivers messages only to their recipient. Keep a draft's ID for
// retries so a lost response never creates a second message.
struct InboxMessages: Sendable {
    let device: UUID
    let request: @Sendable (String, [URLQueryItem], Data?) async throws -> Data

    func send(_ text: String, id: UUID, to target: UUID) async throws -> InboxMessage {
        guard InboxMessage.canSend(text), target != device else { throw MessageError.invalid }
        let body = try JSONEncoder().encode(["id": id.wireID, "recipientDeviceId": target.wireID, "text": text])
        let data = try await request("", [], body)
        let message = try JSONDecoder().decode(InboxMessage.self, from: data)
        guard message.id == id, message.senderDeviceId == device, message.recipientDeviceId == target,
              message.fileId == nil, message.text.utf8.elementsEqual(text.utf8),
              message.sequence > 0, message.expiresAt > message.createdAt else { throw MessageError.mismatch }
        return message
    }

    func incoming(after start: Int64) async throws -> [InboxMessage] {
        struct Page: Decodable {
            let messages: [InboxMessage]
            let cursor: Int64
            let more: Bool
        }
        var cursor = start
        var seen = Set<UUID>()
        var items: [InboxMessage] = []
        while true {
            try Task.checkCancellation()
            let data = try await request("", [URLQueryItem(name: "cursor", value: String(cursor))], nil)
            let page = try JSONDecoder().decode(Page.self, from: data)
            guard page.messages.count <= 100, items.count + page.messages.count <= 1000,
                  !page.more || !page.messages.isEmpty else { throw MessageError.mismatch }
            for item in page.messages {
                guard item.recipientDeviceId == device, item.senderDeviceId != device,
                      item.sequence > cursor, seen.insert(item.id).inserted,
                      item.expiresAt > item.createdAt, item.text.utf8.count <= InboxMessage.limit,
                      item.fileId != nil || InboxMessage.canSend(item.text) else { throw MessageError.mismatch }
                items.append(item)
                cursor = item.sequence
            }
            guard cursor == page.cursor else { throw MessageError.mismatch }
            if !page.more { return items }
        }
    }

    func acknowledge(_ ids: [UUID]) async throws {
        for index in stride(from: 0, to: ids.count, by: 100) {
            try Task.checkCancellation()
            let batch = ids[index...].prefix(100).map(\.wireID)
            let body = try JSONEncoder().encode(["ids": batch])
            _ = try await request("/received", [], body)
        }
    }
}

extension PairingClient {
    func messages(for device: UUID, verifiedRecipient: UUID? = nil) async throws -> InboxMessages {
        guard let saved = try load(), saved.identity.deviceId == device else { throw PairingError.identity }
        let account = try await verify(saved, secret: nil, publish: false)
        if let verifiedRecipient, !account.peers.contains(where: { $0.deviceId == verifiedRecipient }) {
            throw MessageError.unavailable
        }
        return InboxMessages(device: device) { suffix, query, body in
            try await self.request(account.origin, pin: account.pin, path: "v1/inbox/text" + suffix,
                                   token: account.credential, json: body, query: query)
        }
    }
}
