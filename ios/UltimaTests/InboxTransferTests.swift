import CryptoKit
import XCTest

private actor FileFixture {
    let source = UUID()
    let destination = UUID()
    private var id = UUID()
    private var name = ""
    private var digest = ""
    private var size = 0
    private var contents = Data()
    private var state = "UPLOADING"
    private(set) var receipt = false
    private(set) var cancelled = false
    private(set) var chunks = 0

    enum Fault { case none, corrupt, offset, interrupt, lostFinish }
    let fault: Fault
    init(_ fault: Fault = .none) { self.fault = fault }

    nonisolated func client(for device: UUID) -> InboxTransfer {
        InboxTransfer(device: device) { path, query, body in
            try await self.request(path, query, body)
        }
    }

    private func request(_ path: String, _ query: [URLQueryItem], _ body: Data?) throws -> Data {
        func json(_ value: Any) throws -> Data { try JSONSerialization.data(withJSONObject: value) }
        func metadata() -> [String: Any] {
            ["id": id.wireID, "senderDeviceId": source.wireID, "senderName": "Test",
             "recipientDeviceId": destination.wireID, "fileName": name, "size": size,
             "sha256": digest, "offset": contents.count, "state": state]
        }
        let fields = try body.map { try JSONSerialization.jsonObject(with: $0) as? [String: Any] } ?? nil
        if path.isEmpty {
            guard let fields else { return try json(["files": [metadata()]]) }
            guard fields["recipientDeviceId"] as? String == destination.wireID,
                  let key = fields["id"] as? String, let uuid = UUID(uuidString: key),
                  let fileName = fields["fileName"] as? String, let hash = fields["sha256"] as? String,
                  let length = fields["size"] as? Int else { throw TransferError.integrity }
            id = uuid
            name = fileName
            digest = hash
            size = length
            return try json(metadata())
        }
        guard path.hasPrefix(id.wireID + "/") else { throw TransferError.integrity }
        switch path.split(separator: "/").last {
        case "chunks":
            if let fields {
                guard fields["offset"] as? Int == contents.count,
                      let raw = fields["data"] as? String, let bytes = Data(base64Encoded: raw),
                      (1...262144).contains(bytes.count) else { throw TransferError.integrity }
                contents.append(bytes)
                chunks += 1
                if fault == .interrupt { throw CancellationError() }
                return try json(metadata())
            }
            guard query.count == 2, query[0].name == "offset", query[1].name == "count",
                  let offset = Int(query[0].value ?? ""), let count = Int(query[1].value ?? ""),
                  offset >= 0, count <= 262144, offset + count <= contents.count else { throw TransferError.integrity }
            var part = Data(contents[offset..<(offset + count)])
            if fault == .corrupt { part[0] ^= 1 }
            return try json(["offset": fault == .offset ? offset + 1 : offset, "data": part.base64EncodedString()])
        case "finish":
            guard size == contents.count, Data(SHA256.hash(data: contents)).hex == digest else { throw TransferError.integrity }
            state = "READY"
            if fault == .lostFinish { throw URLError(.timedOut) }
            return try json(metadata())
        case "saved":
            guard fields?["sha256"] as? String == digest else { throw TransferError.integrity }
            receipt = true
            return try json(["id": id.wireID, "savedAt": 1234])
        case "cancel":
            cancelled = true
            return try json(["accepted": true])
        default: throw TransferError.unavailable
        }
    }
}

@MainActor
final class InboxTransferTests: XCTestCase {
    private func upload(_ bytes: Data, to fixture: FileFixture) async throws {
        let url = FileManager.default.temporaryDirectory.appending(component: UUID().wireID + ".txt")
        try bytes.write(to: url)
        defer { try? FileManager.default.removeItem(at: url) }
        try await fixture.client(for: fixture.source).upload(url, to: fixture.destination) { _ in }
    }

    func testMultiChunkAndEmptyFiles() async throws {
        for bytes in [Data(), Data(repeating: 91, count: 524289)] {
            let fixture = FileFixture()
            try await upload(bytes, to: fixture)
            let chunks = await fixture.chunks
            XCTAssertEqual(chunks, bytes.isEmpty ? 0 : 3)
            let client = fixture.client(for: fixture.destination)
            let files = try await client.list()
            let file = try XCTUnwrap(files.first)
            XCTAssertThrowsError(try file.validate(for: fixture.source))
            let staged = try await client.download(file) { _ in }
            XCTAssertEqual(try Data(contentsOf: staged.url), bytes)
            let before = await fixture.receipt
            XCTAssertFalse(before)
            try await client.reportSaved(file)
            let after = await fixture.receipt
            XCTAssertTrue(after)
        }
    }

    func testRejectsCorruptOrMisorderedChunks() async throws {
        for fault in [FileFixture.Fault.corrupt, .offset] {
            let fixture = FileFixture(fault)
            try await upload(Data("sample".utf8), to: fixture)
            let client = fixture.client(for: fixture.destination)
            let files = try await client.list()
            let file = try XCTUnwrap(files.first)
            do {
                _ = try await client.download(file) { _ in }
                XCTFail("Unverified file was offered for export")
            } catch TransferError.integrity {}
            let saved = await fixture.receipt
            XCTAssertFalse(saved)
        }
    }

    func testCancelPartialUploadAndPreserveUncertainFinish() async throws {
        let interrupted = FileFixture(.interrupt)
        do {
            try await upload(Data([1]), to: interrupted)
            XCTFail("Expected interruption")
        } catch is CancellationError {}
        let cleaned = await interrupted.cancelled
        XCTAssertTrue(cleaned)
        let finished = FileFixture(.lostFinish)
        do {
            try await upload(Data([1]), to: finished)
            XCTFail("Expected ambiguous completion")
        } catch TransferError.uncertain {}
        let revoked = await finished.cancelled
        XCTAssertFalse(revoked)
    }

    func testFileNamesAndLimits() {
        for name in ["", " ", ".", "..", "../notes", "a\\b", "a\0b", String(repeating: "é", count: 128)] {
            XCTAssertFalse(InboxFile.safeName(name))
        }
        XCTAssertTrue(InboxFile.safeName("Документ 1.pdf"))
        XCTAssertEqual(InboxFile.maxBytes, 67108864)
    }

    func testTextLimitUsesUTF8Bytes() {
        let maximum = String(repeating: "я", count: 8192)
        XCTAssertTrue(InboxMessage.canSend(maximum))
        for value in ["", " \t\n", "a\0b", maximum + "x"] {
            XCTAssertFalse(InboxMessage.canSend(value))
        }
    }

    func testSendTextKeepsWhitespaceAndRetryIdentity() async throws {
        let sender = UUID(), recipient = UUID(), id = UUID()
        let text = "  Привет 👋\nhttps://example.org  "
        let client = InboxMessages(device: sender) { path, query, body in
            XCTAssertEqual(path, "")
            XCTAssertTrue(query.isEmpty)
            let fields = try JSONDecoder().decode([String: String].self, from: XCTUnwrap(body))
            XCTAssertEqual(fields, ["id": id.wireID, "recipientDeviceId": recipient.wireID, "text": text])
            return try JSONSerialization.data(withJSONObject: [
                "id": id.wireID, "senderDeviceId": sender.wireID, "senderName": "iPhone",
                "recipientDeviceId": recipient.wireID, "text": text, "createdAt": 1, "expiresAt": 2, "sequence": 3
            ])
        }
        for _ in 0..<2 {
            let item = try await client.send(text, id: id, to: recipient)
            XCTAssertEqual(item.text, text)
        }
        do {
            _ = try await client.send(text, id: id, to: sender)
            XCTFail("Self delivery must be rejected")
        } catch MessageError.invalid {}
    }

    func testDesktopTextPagesAndReceipt() async throws {
        let phone = UUID(), computer = UUID(), first = UUID(), second = UUID()
        let client = InboxMessages(device: phone) { path, query, body in
            if path == "/received" {
                let report = try JSONDecoder().decode([String: [String]].self, from: XCTUnwrap(body))
                XCTAssertEqual(report, ["ids": [first.wireID, second.wireID]])
                return Data()
            }
            XCTAssertNil(body)
            XCTAssertEqual(query.first?.name, "cursor")
            guard let cursor = query.first?.value, ["0", "7"].contains(cursor) else { throw MessageError.mismatch }
            let more = cursor == "0"
            let sequence = more ? 7 : 12
            var item: [String: Any] = [
                "id": (more ? first : second).wireID, "senderDeviceId": computer.wireID,
                "senderName": "Desktop", "recipientDeviceId": phone.wireID, "text": more ? "Hello" : "",
                "createdAt": 1, "expiresAt": 2, "sequence": sequence
            ]
            if !more { item["fileId"] = UUID().wireID }
            return try JSONSerialization.data(withJSONObject: ["messages": [item], "cursor": sequence, "more": more])
        }
        let items = try await client.incoming(after: 0)
        XCTAssertEqual(items.map(\.id), [first, second])
        XCTAssertNotNil(items.last?.fileId)
        try await client.acknowledge(items.map(\.id))
    }

    func testRejectsWrongRecipientAndStalledCursor() async throws {
        let device = UUID()
        for badRecipient in [true, false] {
            let client = InboxMessages(device: device) { _, _, _ in
                let item: [String: Any] = [
                    "id": UUID().wireID, "senderDeviceId": UUID().wireID, "senderName": "Desktop",
                    "recipientDeviceId": badRecipient ? UUID().wireID : device.wireID,
                    "text": "Hi", "createdAt": 1, "expiresAt": 2, "sequence": 2
                ]
                return try JSONSerialization.data(withJSONObject: [
                    "messages": [item], "cursor": badRecipient ? 2 : 1, "more": false
                ])
            }
            do {
                _ = try await client.incoming(after: 1)
                XCTFail("Accepted invalid delivery")
            } catch MessageError.mismatch {}
        }
    }

    func testInboxTab() {
        let app = XCUIApplication()
        app.launch()
        app.tabBars.buttons["Files"].tap()
        if app.staticTexts["Pair a device"].waitForExistence(timeout: 3) { return }
        let transfers = app.buttons["fileTransfers"]
        XCTAssertTrue(transfers.waitForExistence(timeout: 15))
        transfers.tap()
        XCTAssertTrue(app.buttons["Refresh Inbox"].waitForExistence(timeout: 15))
        let ready = app.buttons["Refresh Inbox"]
        let predicate = NSPredicate(format: "enabled == true")
        let loaded = expectation(for: predicate, evaluatedWith: ready)
        wait(for: [loaded], timeout: 25)
        XCTAssertFalse(app.staticTexts["transferMessage"].exists)
    }
}
