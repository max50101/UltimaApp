import CoreMedia
import CryptoKit
import XCTest

final class TerminalTests: XCTestCase {
    func testProjectOverviewRetainsChatsOnlyOnTransientFailures() throws {
        let row = "\(UUID().wireID) \(UUID().wireID) OPEN -"
        var feed = ProjectPulseFeed()
        try feed.receive(row)
        feed.failed(denied: false)
        XCTAssertEqual(feed.rows.count, 1)
        XCTAssertNotNil(feed.notice)
        try feed.receive("")
        XCTAssertTrue(feed.rows.isEmpty)
        XCTAssertNil(feed.notice)
        try feed.receive(row)
        feed.failed(denied: true)
        XCTAssertTrue(feed.rows.isEmpty)
        XCTAssertNotNil(feed.notice)
    }

    func testProjectOverviewGroupsAndRejectsBadActivity() throws {
        let project = UUID().wireID, thread = UUID().wireID, reply = UUID().wireID
        let first = "\(project) \(thread) FAILED -"
        let second = "\(project) \(UUID().wireID) OPEN \(reply)"
        let rows = try ProjectPulse.decode(first + "\n" + second)
        XCTAssertEqual(rows.map(\.section), ["Needs attention", "Completed"])
        XCTAssertEqual(rows.last?.reply, reply)
        XCTAssertThrowsError(try ProjectPulse.decode(first + "\n" + first))
        XCTAssertThrowsError(try ProjectPulse.decode("\(project) \(thread) WORKING invalid"))
    }

    func testRunningChatKeepsTranscriptAcrossEmptyUpdatesWithoutFreezingTheQueue() throws {
        let first = try ChatSnapshot.decode("""
        {"revision":"1","connected":true,"status":"RUNNING","active":"t","earlier":false,"approvals":[],
         "messages":[{"id":"t:0","role":"USER","text":"Hello","images":0}]}
        """)
        XCTAssertNil(first.queueLimit)
        let empty = """
        {"revision":"2","connected":true,"status":"RUNNING","active":"t","earlier":false,"approvals":[],
         "activity":"Thinking","messages":[],"queueLimit":5,"queued":[{"id":"q","text":"Later","images":1}]}
        """
        let waiting = try ChatSnapshot.decode(empty, previous: first)
        XCTAssertEqual(waiting.messages.first?.id, "t:0")
        XCTAssertEqual(waiting.activity, "Thinking")
        XCTAssertEqual(waiting.queued?.first?.text, "Later")
        XCTAssertTrue(try ChatSnapshot.decode(empty).messages.isEmpty)
        let completed = try ChatSnapshot.decode("""
        {"revision":"3","connected":true,"status":"IDLE","earlier":false,"approvals":[],
         "messages":[{"id":"t:1","role":"ASSISTANT","text":"Done","images":0}]}
        """, previous: waiting)
        XCTAssertEqual(completed.messages.map(\.text), ["Done"])
    }

    func testChatAttachmentRequiresTheRightTicketAndRejectsDuplicateRequests() throws {
        let desktop = Curve25519.Signing.PrivateKey(), phone = Curve25519.Signing.PrivateKey()
        func peer(_ key: Curve25519.Signing.PrivateKey) -> PeerKeys {
            PeerKeys(deviceId: UUID(), signingKey: key.publicKey.rawRepresentation,
                     agreementKey: Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation)
        }
        let own = peer(phone), remote = peer(desktop), account = UUID(), ticket = UUID().wireID
        let part = "last \(UUID().wireID) 0 " + String(repeating: "A", count: 240000)
        for token in [UUID().wireID, ticket] {
            var exchange = try StartExchange(action: .terminal, account: account, own: remote, peer: own,
                                             signer: desktop, fileRequest: "chat-fragment " + token)
            var upload = try ChatFragmentReply(host: own.deviceId.wireID, viewer: remote.deviceId.wireID,
                                               ticket: ticket, part: part, grant: UUID())
            XCTAssertThrowsError(try upload.receive(exchange.offer, account: UUID(), own: own, peer: remote, signer: phone))
            let answer = try upload.receive(exchange.offer, account: account, own: own, peer: remote, signer: phone)
            let request = try exchange.request(after: answer)
            if token == ticket {
                let reply = try upload.receive(request, account: account, own: own, peer: remote, signer: phone)
                XCTAssertEqual(try exchange.finish(reply), [part])
            }
            XCTAssertThrowsError(try upload.receive(request, account: account, own: own, peer: remote, signer: phone))
        }
    }

    func testDesktopLockNeedsAnUnambiguousSignedInReport() throws {
        XCTAssertEqual(HostDesktopStatus.rustDeskID(in: ["DESKTOP_GREETER", "RUSTDESK_123456789"]), "123456789")
        XCTAssertNil(HostDesktopStatus.rustDeskID(in: ["RUSTDESK_123456?password=x"]))
        XCTAssertNil(HostDesktopStatus.rustDeskID(in: ["RUSTDESK_123456", "RUSTDESK_654321"]))
        XCTAssertNil(HostDesktopStatus.rustDeskID(in: ["RUSTDESK_１２３４５６"]))
        let flags = ["DESKTOP_SIGNED_IN", "LOCK_DESKTOP"]
        XCTAssertEqual(HostDesktopStatus(capabilities: ["none"]), .unknown)
        XCTAssertEqual(HostDesktopStatus(capabilities: ["DESKTOP_GREETER"]), .greeter)
        XCTAssertEqual(HostDesktopStatus(capabilities: ["DESKTOP_LOCKED"]), .locked)
        XCTAssertTrue(ComputerCommand.lockDesktop.available(in: flags))
        XCTAssertFalse(ComputerCommand.lockDesktop.available(in: flags + ["DESKTOP_LOCKED"]))
        XCTAssertFalse(ComputerCommand.lockDesktop.available(in: ["LOCK_DESKTOP"]))
        let token = UUID().wireID
        let command = StartAction.computer(.lockDesktop, token)
        XCTAssertThrowsError(try command.request())
        XCTAssertEqual(try command.request(password: "example"), "computer\n\(token)\nLOCK_DESKTOP\nexample")
    }

    func testComputerCommandsRequirePasswordAndStatusToken() throws {
        let token = UUID().wireID
        let status = StartAction.computer(.status, ProjectQuery.root)
        XCTAssertEqual(status.purpose, "manage")
        XCTAssertThrowsError(try status.request())
        XCTAssertThrowsError(try StartAction.computer(.reboot, ProjectQuery.root).request(password: "example"))
        let command = StartAction.computer(.app, token)
        XCTAssertEqual(try command.request(password: "example"), "computer\n\(token)\nRESTART_APP\nexample")
        XCTAssertEqual(try command.result("computer/scheduled"), ["scheduled"])
        XCTAssertThrowsError(try command.result("ok/ready"))
        XCTAssertThrowsError(try status.result("computer/scheduled"))
        XCTAssertEqual(try status.result("computer/\(token)|1|3|10|30|40|ok|ok|ok|ok|ok|none").count, 12)
    }

    func testResultFiltersByLastExtension() {
        let files = ["screen.PNG", "figure.webp", "log.txt", "trace.LOG", "report.Md", "notes.markdown",
                     "image.png.zip", "README"]
        func names(_ filter: ResultFilter) -> [String] { files.filter(filter.matches) }
        XCTAssertEqual(names(.all), files)
        XCTAssertEqual(names(.images), ["screen.PNG", "figure.webp"])
        XCTAssertEqual(names(.text), ["log.txt", "trace.LOG"])
        XCTAssertEqual(names(.markdown), ["report.Md", "notes.markdown"])
        XCTAssertEqual(names(.others), ["image.png.zip", "README"])
    }

    func testCodexPublishingRequiresTheAttachedSessionAndExactHelperName() throws {
        let id = UUID().wireID
        let scope = "S:" + id
        let helper = "ultima-apps-18446744073709551615"
        let reply = helper + " " + id
        let prompt = try CodexPublishing.instructions(scope: scope, reply: reply)
        XCTAssertTrue(prompt.contains("/tmp/\(helper)/ultima publish-session \(id) "))
        XCTAssertNotNil(TerminalInput.text(prompt, enter: false))
        for target in ["P:" + id, "F:" + id, "S:" + UUID().wireID, "S:"] {
            XCTAssertThrowsError(try CodexPublishing.instructions(scope: target, reply: reply))
        }
        for invalid in ["", reply + "\n", reply + " extra", "ultima-apps- \(id)",
                        "ultima-apps-123/other \(id)", "ultima-apps-1;echo \(id)", helper + "0 " + id] {
            XCTAssertThrowsError(try CodexPublishing.instructions(scope: scope, reply: invalid))
        }
    }

    @MainActor
    func testProjectsTabOpensWithoutStartingATerminal() {
        let app = XCUIApplication()
        app.launch()
        let projects = app.tabBars.buttons["Projects"]
        XCTAssertTrue(projects.waitForExistence(timeout: 12))
        projects.tap()
        XCTAssertTrue(projects.isSelected)
        XCTAssertTrue(app.tabBars.buttons["Remote"].exists)
        XCTAssertFalse(app.secureTextFields["Remote start password"].exists)
        app.tabBars.buttons["Home"].tap()
        XCTAssertTrue(app.tabBars.buttons["Home"].isSelected)
    }

    @MainActor
    func testNotificationSettings() {
        let app = XCUIApplication()
        app.launch()
        let bell = app.buttons["Notifications"]
        XCTAssertTrue(bell.waitForExistence(timeout: 12))
        bell.tap()
        XCTAssertTrue(app.switches["Watched commands"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.switches["Codex turn completed"].exists)
        XCTAssertTrue(app.switches["Inbox and file transfers"].exists)
        XCTAssertTrue(app.switches["Desktop online or offline"].exists)
        XCTAssertFalse(app.alerts.firstMatch.exists)
        app.buttons["Done"].tap()
        XCTAssertTrue(bell.waitForExistence(timeout: 5))
    }

    func testProjectActivityCountersArePrivateAndOnlyNotifyOnAdvances() throws {
        let start = try ProjectActivity("3 5")
        XCTAssertNil(start.message(since: start, codex: true, images: true))
        let next = try ProjectActivity("4 6")
        XCTAssertEqual(next.message(since: start, codex: true, images: false), "Codex finished a turn.")
        XCTAssertEqual(next.message(since: start, codex: false, images: true), "New screenshots in Results.")
        XCTAssertNil(start.message(since: next, codex: true, images: true))
        for bad in ["-1 0", "1", "1 2 3", "text 3"] { XCTAssertThrowsError(try ProjectActivity(bad)) }
    }

    func testNotificationHistory() throws {
        let phone = UUID(), desktop = UUID(), first = UUID(), second = UUID()
        func directory(_ age: Int64?, verified: Bool = true) throws -> DeviceDirectory {
            try DeviceDirectory(devices: [
                AccountDevice(id: phone, name: "Phone", revoked: false, seenSecondsAgo: 0),
                AccountDevice(id: desktop, name: "Private", revoked: false, seenSecondsAgo: age)
            ], localID: phone, verifiedID: verified ? desktop : nil)
        }
        var state = AlertHistory()
        XCTAssertNil(try state.desktops(directory(1)))
        XCTAssertEqual(state.arrivals([first], device: phone), 0)
        let data = try JSONEncoder().encode(state)
        XCTAssertFalse(String(decoding: data, as: UTF8.self).contains("Private"))
        state = try JSONDecoder().decode(AlertHistory.self, from: data)
        XCTAssertNil(try state.desktops(directory(nil)))
        XCTAssertEqual(try state.desktops(directory(45)), "A paired desktop is offline.")
        XCTAssertNil(try state.desktops(directory(50)))
        XCTAssertEqual(try state.desktops(directory(1)), "A paired desktop is online.")
        XCTAssertNil(try state.desktops(directory(60, verified: false)))
        XCTAssertNil(try state.desktops(directory(60)))
        XCTAssertEqual(state.arrivals([first, second], device: phone), 1)
        XCTAssertEqual(state.arrivals([second, first], device: phone), 0)
        XCTAssertEqual(state.arrivals([second], device: phone), 0)
        XCTAssertEqual(state.arrivals([first], device: UUID()), 0)
    }

    func testTurnSignalIgnoresSnapshotsProgressAndReplayedOutput() throws {
        var screen = try TerminalScreen(cols: 80, rows: 24)
        func apply(_ value: String, snapshot: Bool = false) throws {
            let seq = screen.expected ?? 0
            try screen.apply(Data(value.utf8), seq: seq, snapshot: snapshot)
        }
        let osc = "\u{1b}]9;"
        try apply(osc + "old\u{7}" + osc + "partial", snapshot: true)
        try apply("\u{7}\u{7}" + osc + "4;1;20\u{7}\u{1b}]0;title\u{7}")
        XCTAssertEqual(screen.notificationCount, 0)
        try apply("\u{1b}]9")
        let seq = try XCTUnwrap(screen.expected)
        let tail = ";private text\u{7}"
        try apply(tail)
        try screen.apply(Data(tail.utf8), seq: seq, snapshot: false)
        XCTAssertEqual(screen.notificationCount, 1)
        XCTAssertFalse(screen.transcript.contains("private text"))
        try apply(osc + "next\u{1b}")
        try apply("\\")
        XCTAssertEqual(screen.notificationCount, 2)
        try apply("\u{1b}", snapshot: true)
        try apply("]9;replayed\u{7}")
        XCTAssertEqual(screen.notificationCount, 0)
    }

    func testWatchedCommand() throws {
        let command = WatchedCommand()
        let sh = try XCTUnwrap(command.input("echo 'привет'", powerShell: false))
        let ps = try XCTUnwrap(command.input("echo 'привет'", powerShell: true))
        XCTAssertTrue(String(decoding: sh, as: UTF8.self).contains("'\\''привет'\\''"))
        XCTAssertTrue(String(decoding: ps, as: UTF8.self).contains("echo ''привет''"))
        XCTAssertNil(command.input("echo ‘test’", powerShell: true))
        XCTAssertNil(command.input("a\nb", powerShell: false))
        XCTAssertNil(command.input(String(repeating: "a", count: 4096), powerShell: true))
        XCTAssertNil(command.result(in: [String(decoding: sh, as: UTF8.self), "[Ultima \(command.token) %d]"]))
        let marker = "[Ultima \(command.token) 0]"
        XCTAssertNil(WatchedCommand().result(in: [marker]))
        XCTAssertEqual(command.result(in: ["[Ultima \(command.token) 42]"]), false)
        var screen = try TerminalScreen(cols: 18, rows: 8)
        try screen.apply(Data((marker + "\r\n$ ").utf8), seq: 1, snapshot: true)
        XCTAssertEqual(command.result(in: screen.recentLines), true)
    }

    // Fixed inputs and SHA-256 digests from SecureHandshakeTest.kt.
    func testDesktopHandshake() throws {
        func seed(_ n: UInt8) -> Data { Data(repeating: n, count: 32) }
        func hash(_ data: Data) -> Data { Data(SHA256.hash(data: data)) }
        let viewer = try Curve25519.Signing.PrivateKey(rawRepresentation: seed(1))
        let source = try Curve25519.Signing.PrivateKey(rawRepresentation: seed(2))
        let context = Data("account,viewer,source,terminal,t1".utf8)
            + viewer.publicKey.rawRepresentation + source.publicKey.rawRepresentation
        // CryptoKit may randomize Ed25519 signatures. Verify the JVM's exact
        // fixture signatures against the Swift transcript before using them.
        let fixed = try XCTUnwrap(Data(hex:
            "e0ea92c4f9b779078c16f49f5ec1e4f96ac9ecf3cde08add0a4d2f99ea4642e2" +
            "b6b24c7221de6dd47db7f465fff92d364bbc75f76ff9252037db43018a4c840c", bytes: 64))
        var handshake = try ViewerHandshake(context: context, peer: source.publicKey.rawRepresentation,
                                            ephemeral: .init(rawRepresentation: seed(3))) { message in
            XCTAssertTrue(viewer.publicKey.isValidSignature(fixed, for: message))
            return fixed
        }
        XCTAssertEqual(hash(handshake.offer).hex, "64cc5da45a7a7ba62ec182c7b05116846fb80f6986c46e46a1c5761ad442fc95")
        let name = Data("Noise_NN_25519_ChaChaPoly_SHA256".utf8)
        let eph = try Curve25519.KeyAgreement.PrivateKey(rawRepresentation: seed(4))
        let remote = try Curve25519.KeyAgreement.PublicKey(rawRepresentation: handshake.offer.prefix(32))
        let transcript = hash(hash(hash(hash(name + context) + remote.rawRepresentation)
                                   + handshake.offer.suffix(64)) + eph.publicKey.rawRepresentation)
        let shared = try eph.sharedSecretFromKeyAgreement(with: remote)
        let mixed = shared.hkdfDerivedSymmetricKey(using: SHA256.self, salt: name, sharedInfo: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        let signature = try XCTUnwrap(Data(hex:
            "d8b88f2ca34fa095ce3586d7d8d641ca1501494a40a3478f32e699566de92f8f" +
            "6ea16bf08b334cef6d112c77ea36bf0f27db9e6da46cc4a864fb95aa42391206", bytes: 64))
        XCTAssertTrue(source.publicKey.isValidSignature(signature, for: Data("Ultima-v4-source".utf8) + transcript))
        let zero = try ChaChaPoly.Nonce(data: Data(repeating: 0, count: 12))
        let sealed = try ChaChaPoly.seal(signature, using: SymmetricKey(data: mixed.suffix(32)),
                                         nonce: zero, authenticating: transcript)
        let answer = eph.publicKey.rawRepresentation + sealed.ciphertext + sealed.tag
        XCTAssertEqual(hash(answer).hex, "63804d3845e71f0508b1025c2fba67d25092e262669fbbac91c24752cce0a3dc")
        var corrupted = handshake
        var tampered = answer
        tampered[40] ^= 1
        XCTAssertThrowsError(try corrupted.finish(tampered))
        var result = try handshake.finish(answer)
        XCTAssertThrowsError(try handshake.finish(answer))
        let toSource = try XCTUnwrap(Data(hex: "04c8207adda951fb732b0c1d37ac5646bc784a5c0ec6995ad7ac3b922b1161a5"))
        let toViewer = try XCTUnwrap(Data(hex: "ecdf66378e00e635e03b915b9d1297fa3cc12a93e9576e60e294c13e50c5dee3"))
        let ready = try ChaChaPoly.seal(Data(), using: SymmetricKey(data: toSource),
                                        nonce: zero, authenticating: Data("ready".utf8))
        XCTAssertEqual(result.ready, ready.tag)
        let aad = Data("key".utf8)
        let box = try ChaChaPoly.seal(seed(5), using: SymmetricKey(data: toViewer), nonce: zero, authenticating: aad)
        let wrapped = box.ciphertext + box.tag
        XCTAssertThrowsError(try result.wrapping.open(wrapped, counter: 1, aad: aad))
        XCTAssertThrowsError(try result.wrapping.open(wrapped, counter: 0, aad: Data()))
        XCTAssertEqual(try result.wrapping.open(wrapped, counter: 0, aad: aad), seed(5))
        XCTAssertThrowsError(try result.wrapping.open(wrapped, counter: 0, aad: aad))
    }

    func testEmulatorCommandsAndResponses() throws {
        let list = StartAction.list
        XCTAssertEqual(try list.request(), "list")
        XCTAssertEqual(try list.result("ok/Pixel_8\nTablet.2"), ["Pixel_8", "Tablet.2"])
        XCTAssertTrue(try list.result("ok/").isEmpty)
        for value in ["denied", "unavailable", "ok/Pixel\nPixel", "ok/../Device", "ok/Pixel 2"] {
            XCTAssertThrowsError(try list.result(value))
        }
        let start = StartAction.start("Tablet-2", headless: true)
        XCTAssertEqual(try start.request(), "headless/Tablet-2")
        XCTAssertEqual(try StartAction.start("Pixel_8", headless: false).request(), "start/Pixel_8")
        XCTAssertThrowsError(try start.result("ok/stopped"))
        for name in ["", "-flag", "a/b", "a\n", String(repeating: "a", count: 61)] {
            XCTAssertThrowsError(try StartAction.start(name, headless: false).request())
        }
        func stop(_ id: String, _ allowed: Bool?) -> StartAction {
            .stop(SharedApp(sourceDeviceId: "host", screenId: id, title: "Pixel_8",
                            width: 720, height: 1600, control: allowed), epoch: UUID())
        }
        XCTAssertEqual(try stop("emulator-5554", true).request(), "stop/emulator-5554/Pixel_8")
        XCTAssertThrowsError(try stop("app-5554", true).request())
        XCTAssertThrowsError(try stop("emulator-5554", false).request())
        XCTAssertThrowsError(try stop("emulator-5554", nil).request())
    }

    func testStartExchangeIsBoundToOneHostAndAction() throws {
        try checkStart(.list, password: "", expected: "list")
        try checkStart(.terminal, password: "", expected: "S:" + UUID().wireID + " list", files: true)
        try checkStart(.terminal, password: "", expected: "")
        let unicode = String(repeating: "界", count: 256)
        try checkStart(.terminal, password: unicode, expected: unicode)
    }

    func testViewerRecovery() {
        XCTAssertTrue(NetworkRoute.offline.offline)
        XCTAssertNotEqual(NetworkRoute.available([3]), NetworkRoute.available([7]))
        XCTAssertTrue(ViewerRecovery.transient(URLError(.notConnectedToInternet)))
        XCTAssertFalse(ViewerRecovery.transient(URLError(.secureConnectionFailed)))
        var recovery = ViewerRecovery()
        let loss = URLError(.networkConnectionLost)
        XCTAssertNil(recovery.nextDelay(for: loss, operationPending: true))
        for error: Error in [StreamError.unverified, StreamError.withdrawn, StreamError.inputRefused,
                             StreamError.authentication, URLError(.serverCertificateUntrusted), URLError(.cancelled)] {
            XCTAssertNil(recovery.nextDelay(for: error, operationPending: false))
        }
        XCTAssertEqual(recovery.nextDelay(for: loss, operationPending: false), .seconds(1))
        XCTAssertEqual(recovery.nextDelay(for: URLError(.timedOut), operationPending: false), .seconds(3))
        XCTAssertEqual(recovery.nextDelay(for: StreamError.timeout, operationPending: false), .seconds(7))
        for _ in 0..<8 {
            XCTAssertEqual(recovery.nextDelay(for: loss, operationPending: false), .seconds(15))
        }
        recovery.connected()
        XCTAssertEqual(recovery.failures, 0)
        XCTAssertEqual(recovery.nextDelay(for: loss, operationPending: false), .seconds(1))
        XCTAssertNil(recovery.nextDelay(for: loss, operationPending: true))
    }

    func testRelayLatency() {
        XCTAssertEqual(RelayLatency(.microseconds(20)).milliseconds, 1)
        XCTAssertEqual(RelayLatency(.milliseconds(99)).quality, "Good")
        XCTAssertEqual(RelayLatency(.milliseconds(100)).quality, "Fair")
        XCTAssertEqual(RelayLatency(.milliseconds(250)).quality, "Slow")
        XCTAssertEqual(RelayLatency(.milliseconds(1234)).milliseconds, 1234)
    }

    func testRecentSessionsIsolateHostsAndStreamTypes() throws {
        let phone = UUID(), first = UUID(), second = UUID()
        let app = SharedApp(sourceDeviceId: first.wireID, screenId: "same", title: "Video", width: 800, height: 600)
        let shell = SharedTerminal(sourceDeviceId: first.wireID, sessionId: "same", sourceName: "One",
                                   title: "Shell", cols: 80, rows: 24)
        let other = SharedTerminal(sourceDeviceId: second.wireID, sessionId: "same", sourceName: "Two",
                                   title: "Other", cols: 80, rows: 24)
        let directory = try DeviceDirectory(devices: [phone, first, second].map {
            AccountDevice(id: $0, name: "Device", revoked: false, seenSecondsAgo: 0)
        }, localID: phone, verifiedID: first)
        var history = TerminalHistory()
        history.viewed(other, verifiedID: second)
        history.viewed(shell, verifiedID: first)
        history.viewed(app, verifiedID: first)
        XCTAssertEqual(history.sessions, [.app(app), .terminal(shell), .terminal(other)])
        XCTAssertEqual(Set(history.sessions.map(\.id)).count, 3)
        XCTAssertNil(history.verifiedSession(.terminal(other), in: directory))
        history.forget(.app(app))
        XCTAssertNil(history.verifiedSession(.app(app), in: directory))
        XCTAssertEqual(history.verifiedSession(.terminal(shell), in: directory), .terminal(shell))
        history.viewed(app, verifiedID: first)
        history.forgetComputer(first)
        XCTAssertEqual(history.sessions, [.terminal(other)])
        history.retainVerified(directory.verifiedIDs)
        XCTAssertTrue(history.sessions.isEmpty)
    }

    func testRecentAppRequiresSameVerifiedDeviceAndShare() {
        let host = UUID()
        let other = UUID()
        let app = SharedApp(sourceDeviceId: host.wireID, screenId: "app-original", title: "Test", width: 400, height: 800)
        let replacement = SharedApp(sourceDeviceId: host.wireID, screenId: "app-new", title: "Test", width: 400, height: 800)
        let terminal = SharedTerminal(sourceDeviceId: host.wireID, sessionId: app.screenId,
                                      sourceName: "Computer", title: "Work", cols: 80, rows: 24)
        var history = TerminalHistory()
        history.viewed(app, verifiedID: other)
        XCTAssertNil(history.recent)
        history.viewed(terminal, verifiedID: host)
        history.viewed(app, verifiedID: host)
        history.reconcileApps([], computer: other)
        XCTAssertEqual(history.recent, .app(app))
        history.reconcileApps([replacement], computer: host)
        XCTAssertEqual(history.recent, .terminal(terminal))
        history.viewed(replacement, verifiedID: host)
        history.withdrawnApp(app)
        XCTAssertEqual(history.recent, .app(replacement))
        history.retainVerified([other])
        XCTAssertNil(history.recent)
    }

    func testProjectVisitRequiresCurrentSessionOnSameComputer() {
        let host = UUID()
        let terminal = SharedTerminal(sourceDeviceId: host.wireID, sessionId: UUID().wireID,
                                      sourceName: "Desktop", title: "Work", cols: 80, rows: 24)
        let visit = ProjectVisit(project: UUID().wireID, session: terminal.sessionId,
                                 chat: UUID().wireID, title: "Work", shell: false)
        XCTAssertEqual(visit.terminal(on: host, in: [terminal]), terminal)
        XCTAssertNil(visit.terminal(on: UUID(), in: [terminal]))
        XCTAssertNil(visit.terminal(on: host, in: []))
    }

    func testProjectOverviewIsScopedAndHandlesUnavailableChats() throws {
        let host = UUID(), project = UUID().wireID, session = UUID().wireID, chat = UUID().wireID
        let terminal = SharedTerminal(sourceDeviceId: host.wireID, sessionId: session,
                                      sourceName: "Desktop", title: "Work", cols: 80, rows: 24)
        func read(_ lines: [String]) throws -> ProjectOverview {
            try ProjectOverview(lines, project: project, on: host, sources: [terminal], previous: [])
        }
        let status = "\(project)\tmain\t- Clean"
        let marker = "\(ProjectQuery.root)\tCHATS\t"
        let result = try read(["more", status, "\(session)\tCodex\t\(chat)", "\(UUID().wireID)\tShell\tshell",
                               marker + "available", "\(chat)\tLatest\t123"])
        XCTAssertEqual(result.git.summary, "Clean")
        XCTAssertEqual(result.visits.map(\.session), [session])
        XCTAssertTrue(result.chats.more)
        XCTAssertEqual(result.chats.rows.first?.id, chat)
        XCTAssertFalse(try read(["done", status, marker + "unavailable"]).chats.loaded)
        XCTAssertThrowsError(try read(["done", "\(UUID().wireID)\tmain\t- Clean", marker + "available"]))
        XCTAssertThrowsError(try read(["done", status, marker + "unavailable", "\(chat)\tLatest\t123"]))
        XCTAssertThrowsError(try read(["done", status, marker + "available", "\(session)\tShell\tshell"]))
        XCTAssertThrowsError(try ProjectQuery(.overview, project, argument: "other").encode(password: ""))
    }

    func testOnlySharedProjectSessionsCanBeOpened() throws {
        let host = UUID(), project = UUID().wireID, session = UUID().wireID, chat = UUID().wireID
        let terminal = SharedTerminal(sourceDeviceId: host.wireID, sessionId: session,
                                      sourceName: "Desktop", title: "Work", cols: 80, rows: 24)
        let result = ["done", "\(session)\tTerminal 2\t\(chat)", "\(UUID().wireID)\tHidden\tnew"]
        let visits = try ProjectVisit.refreshed(result, project: project, on: host, sources: [terminal], previous: [])
        XCTAssertEqual(visits.count, 1)
        XCTAssertEqual(visits.first?.chat, chat)
        XCTAssertTrue(try ProjectVisit.refreshed(result, project: project, on: UUID(), sources: [terminal], previous: []).isEmpty)
        let changes = ProjectQuery(.gitSession, project, argument: session)
        XCTAssertEqual(try changes.encode(password: "p"), "project\n\(project)\nGIT_SESSION\t\(session)\np")
        XCTAssertThrowsError(try ProjectQuery(.gitSession, project, argument: "other").encode(password: ""))
        let patch = Data("Working tree  song.txt".utf8).base64EncodedString()
        let rows = ["done", "\(project)\tChanges since launch\t- 1 path", "\(project)\tPATCH\t\(patch)"]
        XCTAssertEqual(try ProjectGitReport(rows, for: changes).patch, "Working tree  song.txt")
    }

    func testGitActionsAndLinkedProjectHistory() throws {
        let project = UUID().wireID
        let token = UUID().wireID
        let detail = "\(project)\tmain\t- 1 staged"
        let files = try ProjectGitReport(["done", detail, "\(token)\tGIT_COMMIT\tCommit staged changes"],
                                         for: ProjectQuery(.gitChanges, project))
        XCTAssertEqual(files.actions.first?.op, .gitCommit)
        XCTAssertEqual(files.actions.first?.argument, token)
        let commit = ProjectQuery(.gitCommit, project, argument: token + " Fix playback")
        XCTAssertEqual(try commit.encode(password: "p"), "project\n\(project)\nGIT_COMMIT\t\(token) Fix playback\np")
        XCTAssertThrowsError(try ProjectQuery(.gitSwitch, project, argument: "main").encode(password: ""))
        XCTAssertThrowsError(try ProjectQuery(.gitCreate, project, argument: token + " --force").encode(password: ""))
        let patch = Data("+music\n".utf8).base64EncodedString()
        let diff = try ProjectGitReport(["done", detail, "\(project)\tPATCH\t\(patch)"],
                                        for: ProjectQuery(.gitDiff, project, argument: token))
        XCTAssertEqual(diff.patch, "+music\n")
        let repository = String(repeating: "a", count: 64)
        let old = String(repeating: "b", count: 40)
        let new = String(repeating: "c", count: 40)
        let sync = ProjectQuery(.gitSync, project)
        let pc = try ProjectGitReport(["done", detail, "\(project)\tLINK\t\(repository) \(new) \(old)"], for: sync)
        let mac = try ProjectGitReport(["done", detail, "\(project)\tLINK\t\(repository) \(old)"], for: sync)
        XCTAssertEqual(try XCTUnwrap(mac.link).comparison(XCTUnwrap(pc.link)), "Other computer is ahead")
    }

    func testGitPreviewIsScopedToTheFetchedProject() throws {
        let project = UUID().wireID
        let token = UUID().wireID
        let fetch = ProjectQuery(.gitFetch, project)
        let response = ["done", "\(project)\tmain\t\(token) Clean · 1 behind"]
        let report = try ProjectGitReport(response, for: fetch)
        XCTAssertEqual(report.pull, token)
        XCTAssertEqual(report.title, "main")
        XCTAssertThrowsError(try ProjectGitReport(response, for: ProjectQuery(.gitFetch, UUID().wireID)))
        XCTAssertThrowsError(try ProjectGitReport(response, for: ProjectQuery(.gitStatus, project)))
        XCTAssertThrowsError(try ProjectQuery(.gitPull, project, argument: "main").encode(password: ""))
        XCTAssertThrowsError(try ProjectQuery(.gitFetch, project, argument: "origin").encode(password: ""))
        let pull = StartAction.project(ProjectQuery(.gitPull, project, argument: token))
        XCTAssertEqual(try pull.request(), "project\n\(project)\nGIT_PULL\t\(token)\n")
    }

    func testRemoteStartPasswordIsScopedToTheVerifiedComputerAndAppSession() throws {
        let account = UUID(), viewer = UUID(), host = UUID()
        func offer(_ id: UUID, key: UInt8 = 1, protected: Bool = true) -> TerminalStartGrant {
            let peer = PeerKeys(deviceId: id, signingKey: Data(repeating: key, count: 32),
                                agreementKey: Data(repeating: 2, count: 32))
            return TerminalStartGrant(account: account, viewer: viewer, peer: peer, password: protected)
        }
        let first = offer(host), reconnected = offer(host), other = offer(UUID())
        var session = RemoteStartPasswords()
        XCTAssertTrue(session.needsEntry(first))
        XCTAssertEqual(try session.password(for: first, entered: "test"), "test")
        XCTAssertTrue(session.needsEntry(first))
        session.accepted(first, entered: "test")
        XCTAssertNotEqual(first.id, reconnected.id)
        XCTAssertFalse(session.needsEntry(reconnected))
        XCTAssertEqual(try session.password(for: reconnected, entered: ""), "test")
        XCTAssertThrowsError(try session.password(for: other, entered: ""))
        XCTAssertThrowsError(try session.password(for: offer(host, key: 3), entered: ""))
        let differentUser = TerminalStartGrant(account: UUID(), viewer: viewer, peer: first.peer, password: true)
        XCTAssertThrowsError(try session.password(for: differentUser, entered: ""))
        session.accepted(other, entered: "second")
        session.forget(first)
        XCTAssertTrue(session.needsEntry(reconnected))
        XCTAssertFalse(session.needsEntry(other))
        session.accepted(first, entered: "test")
        session.update(from: first, to: nil)
        XCTAssertTrue(session.needsEntry(first))
        session.accepted(first, entered: "test")
        session.update(from: first, to: offer(host, protected: false))
        XCTAssertTrue(session.needsEntry(first))
        session.retainVerified([host])
        XCTAssertTrue(session.needsEntry(other))
        XCTAssertTrue(RemoteStartPasswords().needsEntry(reconnected))
    }

    func testProjectQueriesAndChatPicker() throws {
        let project = UUID().wireID
        let chat = UUID().wireID
        let catalog = ProjectQuery(.list)
        let load = StartAction.project(catalog)
        XCTAssertEqual(try load.request(password: "example"), "project\n\(ProjectQuery.root)\nLIST\t\nexample")
        var projects = ProjectResults()
        try projects.apply(load.result("page/done\n\(project)\tAiMusic\tmain"), catalog)
        XCTAssertEqual(projects.rows.first?.title, "AiMusic")
        XCTAssertEqual(projects.rows.first?.id, project)
        let list = ProjectQuery(.chats, project)
        let action = StartAction.project(list)
        XCTAssertEqual(action.purpose, "manage")
        XCTAssertFalse(action.emulator)
        XCTAssertEqual(try action.request(password: "p\nw"), "project\n\(project)\nCHATS\t\np\nw")
        let page = try action.result("page/done\n\(chat)\tBuild\t123")
        var state = ProjectResults()
        try state.apply(page, list)
        XCTAssertEqual(state.rows.first?.id, chat)
        XCTAssertEqual(state.scope, project)
        XCTAssertThrowsError(try action.result("ok/\(chat)"))
        XCTAssertThrowsError(try ProjectQuery(.resume, project, argument: "/tmp").encode(password: ""))
        XCTAssertThrowsError(try ProjectQuery(.create, argument: "../path").encode(password: ""))
        let resume = StartAction.project(ProjectQuery(.resume, project, argument: chat))
        XCTAssertEqual(try resume.request(), "project\n\(project)\nRESUME\t\(chat)\n")
        XCTAssertThrowsError(try resume.result("page/done"))
        XCTAssertEqual(try resume.result("ok/\(chat)"), [chat])
    }

    func testTerminalStartPolicy() throws {
        XCTAssertThrowsError(try StartAction.terminal.request(password: String(repeating: "a", count: 257)))
        XCTAssertThrowsError(try StartAction.list.request(password: "unexpected"))
        for response in ["ok/", "ok/" + String(repeating: "x", count: 65), "ok", "unknown"] {
            XCTAssertThrowsError(try StartAction.terminal.result(response))
        }
        for (response, reason) in [("limit", StartError.limit), ("busy", .busy), ("not_allowed", .denied),
                                   ("start_locked", .denied), ("start_unavailable", .denied)] {
            XCTAssertThrowsError(try StartAction.terminal.result(response)) { XCTAssertEqual($0 as? StartError, reason) }
        }
    }

    func testSessionManagement() throws {
        let session = UUID().wireID
        try checkStart(.terminal, password: "p", expected: "rename\n\(session)\nWork / тест\np", editID: session, title: "Work / тест")
        try checkStart(.terminal, password: "", expected: "close\n\(session)\n\n", editID: session)
        XCTAssertFalse(TerminalHistory.validTitle("   "))
        XCTAssertFalse(TerminalHistory.validTitle("name\nother"))
        XCTAssertFalse(TerminalHistory.validTitle(String(repeating: "🙂", count: 41)))
        XCTAssertTrue(TerminalHistory.validTitle("Build · тест"))
    }

    private func checkStart(_ basic: StartAction, password: String, expected: String,
                            editID: String? = nil, title: String? = nil, files: Bool = false) throws {
        let signer = Curve25519.Signing.PrivateKey()
        let host = Curve25519.Signing.PrivateKey()
        func peer(_ key: Curve25519.Signing.PrivateKey) -> PeerKeys {
            PeerKeys(deviceId: UUID(), signingKey: key.publicKey.rawRepresentation,
                     agreementKey: Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation)
        }
        let own = peer(signer), source = peer(host), account = UUID()
        let action: StartAction
        if let editID {
            let item = SharedTerminal(sourceDeviceId: source.deviceId.wireID, sessionId: editID,
                                      sourceName: "Desktop", title: "Build", cols: 80, rows: 24, input: true)
            action = .manage(item, title: title, epoch: UUID())
            XCTAssertThrowsError(try action.result("ok/other"))
        } else { action = basic }
        var exchange = try StartExchange(action: action, account: account, own: own, peer: source, signer: signer, fileRequest: files ? expected : nil)
        var frame = exchange.offer
        XCTAssertEqual(frame.emulator, action.emulator)
        let purpose = files ? "results" : editID != nil ? "manage" : action == .terminal ? "start" : "avd"
        XCTAssertEqual(frame.type, "start_exchange")
        let viewer = own.deviceId.wireID, computer = source.deviceId.wireID
        let context = Data("Ultima/4/\(purpose)/\(account.wireID)/\(computer)/\(viewer)/\(exchange.id)".utf8)
            + source.signingKey + source.agreementKey + own.signingKey + own.agreementKey
        var offer = try XCTUnwrap(frame.data)
        if editID != nil {
            XCTAssertEqual(offer.count, 97)
            XCTAssertEqual(offer.removeFirst(), 1)
        }
        let name = Data("Noise_NN_25519_ChaChaPoly_SHA256".utf8)
        func hash(_ bytes: Data) -> Data { Data(SHA256.hash(data: bytes)) }
        let eph = Curve25519.KeyAgreement.PrivateKey()
        let transcript = hash(hash(hash(hash(name + context) + offer.prefix(32))
                                   + offer.suffix(64)) + eph.publicKey.rawRepresentation)
        let secret = try eph.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: offer.prefix(32)))
        let mixed = secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: name, sharedInfo: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        let signature = try host.signature(for: Data("Ultima-v4-source".utf8) + transcript)
        let answer = try ChaChaPoly.seal(signature, using: SymmetricKey(data: mixed.suffix(32)),
                                        nonce: RecordReader.nonce(0), authenticating: transcript)
        frame.kind = files ? "files_answer" : "answer"
        frame.data = eph.publicKey.rawRepresentation + answer.ciphertext + answer.tag
        var wrong = frame
        wrong.requestId = UUID().wireID
        XCTAssertThrowsError(try exchange.request(after: wrong))
        wrong = frame
        wrong.emulator = !action.emulator
        XCTAssertThrowsError(try exchange.request(after: wrong))
        if action == .terminal { frame.emulator = nil }
        let request = try exchange.request(after: frame, password: password)
        XCTAssertThrowsError(try exchange.request(after: frame))
        let keys = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data()),
                                           salt: mixed.prefix(32), info: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        var reader = RecordReader(key: SymmetricKey(data: keys.prefix(32)))
        let data = try XCTUnwrap(request.data)
        let capacity = editID == nil ? 1024 : 1280
        XCTAssertEqual(data.count, capacity + 18)
        let block = try reader.open(data, counter: 0, aad: Data("start-request".utf8))
        let length = expected.utf8.count
        let header = Data([UInt8(length >> 8), UInt8(length & 255)])
        XCTAssertEqual(block, header + Data(expected.utf8) + Data(count: capacity - length))
        let response = files ? String(repeating: "A", count: 262144) : (editID ?? "Pixel")
        let result = try ChaChaPoly.seal(Data(("ok/" + response).utf8), using: SymmetricKey(data: keys.suffix(32)),
                                        nonce: RecordReader.nonce(0), authenticating: Data("start-result".utf8))
        frame.kind = files ? "files_result" : "result"
        frame.data = result.ciphertext + result.tag
        var corrupt = exchange
        var altered = frame
        var bytes = try XCTUnwrap(frame.data)
        bytes[bytes.startIndex] ^= 1
        altered.data = bytes
        XCTAssertThrowsError(try corrupt.finish(altered))
        XCTAssertEqual(try exchange.finish(frame), [response])
        XCTAssertThrowsError(try exchange.finish(frame))
    }

    func testScreenEnvelopeIsBoundToOneShare() throws {
        let app = SharedApp(sourceDeviceId: "host", screenId: "a", title: "Test", width: 720, height: 1600)
        var bytes = Data([1, 1, 0, 0, 0, 0, 0, 0, 1, 2, 4])
        bytes.append(Data("host".utf8))
        bytes.append(contentsOf: [1, 97, 0, 0, 0, 0, 0, 0, 0, 9])
        bytes.append(Data(count: 17))
        let packet = try VideoPacket(envelope: bytes, app: app)
        XCTAssertEqual(packet.sequence, 258)
        XCTAssertTrue(packet.keyFrame)
        XCTAssertEqual(packet.counter, 9)
        for end in bytes.indices {
            XCTAssertThrowsError(try VideoPacket(envelope: bytes.prefix(end), app: app))
        }
        for index in [0, 1, 2, 10, 11, 15, 16, 17] {
            var invalid = bytes
            invalid[index] = 255
            XCTAssertThrowsError(try VideoPacket(envelope: invalid, app: app))
        }
        bytes.append(Data(count: 400 * 1024))
        XCTAssertThrowsError(try VideoPacket(envelope: bytes, app: app))
    }

    func testH264SampleFraming() throws {
        // Parameter sets from the desktop emulator-720x1600.h264 regression recording.
        let parameters = try XCTUnwrap(Data(hex: "000000016742c02a8d680b40c9a420202020f08846a00000000168ce01a835c8"))
        let picture = Data([0, 0, 1, 0x65, 0x80])
        let delta = Data([0, 0, 0, 1, 0x41, 0x80])
        var video = SharedAppVideo()
        XCTAssertThrowsError(try video.sample(delta, keyFrame: false))
        XCTAssertThrowsError(try video.sample(parameters, keyFrame: true))
        XCTAssertThrowsError(try video.sample(parameters + picture, keyFrame: false))
        XCTAssertThrowsError(try SharedAppVideo.units(Data([0, 0, 1])))
        XCTAssertThrowsError(try SharedAppVideo.units(Data([7, 0, 0, 1, 5])))
        let sample = try video.sample(parameters + picture, keyFrame: true)
        let size = CMVideoFormatDescriptionGetDimensions(try XCTUnwrap(CMSampleBufferGetFormatDescription(sample)))
        XCTAssertEqual(size.width, 720)
        XCTAssertEqual(size.height, 1600)
        XCTAssertEqual(CMSampleBufferGetTotalSampleSize(sample), 6)
        XCTAssertEqual(try CMSampleBufferGetTotalSampleSize(video.sample(delta, keyFrame: false)), 6)
    }

    func testDirectInput() {
        XCTAssertEqual(TerminalInput.direct("ё"), Data("ё".utf8))
        XCTAssertEqual(TerminalInput.direct("\n"), Data([13]))
        XCTAssertEqual(TerminalInput.direct("\r"), Data([13]))
        XCTAssertEqual(TerminalInput.direct("abc"), Data("abc".utf8))
        for key in ["", "\u{7f}", "\u{1b}", "one\ntwo", "cmd\r", String(repeating: "a", count: 4097)] {
            XCTAssertNil(TerminalInput.direct(key))
        }
    }

    func testInputTextAndEnter() {
        XCTAssertNil(TerminalInput.text("", enter: false))
        XCTAssertEqual(TerminalInput.text("", enter: true), Data([13]))
        XCTAssertEqual(TerminalInput.text("✓", enter: true), Data("✓\r".utf8))
        for value in ["a\nb", "a\rb", "a\u{1b}[A", "a\u{0}"] {
            XCTAssertNil(TerminalInput.text(value, enter: true))
        }
        let limit = String(repeating: "é", count: 2048)
        XCTAssertEqual(TerminalInput.text(limit, enter: false)?.count, 4096)
        XCTAssertNil(TerminalInput.text(limit, enter: true))
    }

    func testSharedAppZoomAndPan() {
        let size = CGSize(width: 400, height: 400)
        let picture = CGSize(width: 100, height: 200)
        let far = CGSize(width: 900, height: -900)
        let fit = SharedAppViewport(picture: picture, size: size, zoom: 0.5, pan: far)
        XCTAssertEqual(fit.frame, CGRect(x: 100, y: 0, width: 200, height: 400))
        let zoom = SharedAppViewport(picture: picture, size: size, zoom: 3, pan: far)
        XCTAssertEqual(zoom.frame, CGRect(x: 0, y: -800, width: 600, height: 1200))
        let local = CGPoint(x: 300 - zoom.frame.minX, y: 100 - zoom.frame.minY)
        XCTAssertEqual(SharedAppVideo.position(local, in: CGRect(origin: .zero, size: zoom.frame.size),
            picture: picture, starting: true), CGPoint(x: 0.5, y: 0.75))
        XCTAssertEqual(SharedAppViewport(picture: picture, size: size, zoom: 10).scale, 5)
        XCTAssertEqual(SharedAppViewport(picture: picture, size: .zero).frame, .zero)
    }

    func testSharedAppCoordinatesAndText() throws {
        let bounds = CGRect(x: 0, y: 0, width: 400, height: 400)
        let portrait = CGSize(width: 100, height: 200)
        let landscape = CGSize(width: 200, height: 100)
        let left = CGPoint(x: 50, y: 200)
        XCTAssertNil(SharedAppVideo.position(left, in: bounds, picture: portrait, starting: true))
        XCTAssertEqual(SharedAppVideo.position(left, in: bounds, picture: portrait, starting: false),
                       CGPoint(x: 0, y: 0.5))
        XCTAssertEqual(SharedAppVideo.position(left, in: bounds, picture: landscape, starting: true),
                       CGPoint(x: 0.125, y: 0.5))
        XCTAssertNil(SharedAppVideo.position(.zero, in: .zero, picture: portrait, starting: true))
        let app = SharedApp(sourceDeviceId: "host", screenId: "app", title: "Test", width: 100, height: 200)
        let limit = String(repeating: "🙂", count: 250)
        XCTAssertNoThrow(try ScreenInput.text(limit).encode(for: app))
        XCTAssertThrowsError(try ScreenInput.text(limit + "x").encode(for: app))
        XCTAssertThrowsError(try ScreenInput.text("").encode(for: app))
        XCTAssertThrowsError(try ScreenInput.touch(.down, left).encode(for: app))
        XCTAssertThrowsError(try ScreenInput.touch(.up, CGPoint(x: CGFloat.nan, y: 0)).encode(for: app))
    }

    func testChannelRequiresCurrentGrantAndAuthenticatedScreen() throws {
        try verifyChannel(video: false)
    }

    func testSharedAppControlRequiresFreshGrant() throws {
        try verifyChannel(video: true)
    }

    private func verifyChannel(video: Bool) throws {
        let account = UUID()
        let signer = Curve25519.Signing.PrivateKey()
        let host = Curve25519.Signing.PrivateKey()
        func peer(_ key: Curve25519.Signing.PrivateKey) -> PeerKeys {
            PeerKeys(deviceId: UUID(), signingKey: key.publicKey.rawRepresentation,
                     agreementKey: Curve25519.KeyAgreement.PrivateKey().publicKey.rawRepresentation)
        }
        let own = peer(signer), source = peer(host)
        let viewer = own.deviceId.wireID, computer = source.deviceId.wireID
        let target = SharedTerminal(sourceDeviceId: computer, sessionId: "t1", sourceName: "Computer",
                                    title: "Test", cols: 80, rows: 24)
        let app = SharedApp(sourceDeviceId: computer, screenId: "t1", title: "Test", width: 720, height: 1600)
        var channel = try TerminalChannel(source: video ? .app(app) : .terminal(target), account: account,
                                          own: own, peer: source, signer: signer)
        var reply = try XCTUnwrap(channel.offer)
        let offer = try XCTUnwrap(reply.data)
        let context = Data("Ultima/4/\(account.wireID)/\(computer)/\(viewer)/\(video)/t1".utf8)
            + source.signingKey + source.agreementKey + own.signingKey + own.agreementKey
        let name = Data("Noise_NN_25519_ChaChaPoly_SHA256".utf8)
        func hash(_ bytes: Data) -> Data { Data(SHA256.hash(data: bytes)) }
        let eph = Curve25519.KeyAgreement.PrivateKey()
        let transcript = hash(hash(hash(hash(name + context) + offer.prefix(32))
                                   + offer.suffix(64)) + eph.publicKey.rawRepresentation)
        let secret = try eph.sharedSecretFromKeyAgreement(with: .init(rawRepresentation: offer.prefix(32)))
        let mixed = secret.hkdfDerivedSymmetricKey(using: SHA256.self, salt: name, sharedInfo: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        func seal(_ data: Data, _ key: Data, _ aad: Data, counter: Int64 = 0) throws -> Data {
            let box = try ChaChaPoly.seal(data, using: SymmetricKey(data: key),
                                          nonce: RecordReader.nonce(counter), authenticating: aad)
            return box.ciphertext + box.tag
        }
        let signature = try host.signature(for: Data("Ultima-v4-source".utf8) + transcript)
        reply.kind = "answer"
        reply.data = try eph.publicKey.rawRepresentation + seal(signature, mixed.suffix(32), transcript)
        XCTAssertEqual(try channel.receiveExchange(reply)?.kind, "ready")
        let keys = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: Data()),
                                           salt: mixed.prefix(32), info: Data(), outputByteCount: 64)
            .withUnsafeBytes { Data($0) }
        let group = Data(repeating: 5, count: 32)
        reply.kind = "key"
        reply.data = try Data(repeating: 0, count: 8) + seal(group, keys.suffix(32), Data("key".utf8))
        _ = try channel.receiveExchange(reply)
        channel.permission(true)
        XCTAssertNil(channel.inputEpoch)
        channel.permission(false)
        if video {
            var bytes = Data([1, 1]) + Data(count: 8) + Data([UInt8(computer.utf8.count)])
            bytes.append(Data(computer.utf8))
            bytes.append(contentsOf: [2, 116, 49])
            bytes.append(Data(count: 8))
            bytes.append(try seal(Data([5]), group, Data("video/0/true".utf8)))
            _ = try channel.video(bytes)
            XCTAssertNil(channel.inputEpoch)
            channel.permission(true)
            let grant = try XCTUnwrap(channel.inputEpoch)
            XCTAssertThrowsError(try channel.input(Data([13]), epoch: grant))
            let frame = try channel.control(.touch(.down, CGPoint(x: 0.3, y: 0.5)), epoch: grant)
            XCTAssertEqual(frame.type, "screen_input")
            XCTAssertEqual(frame.kind, "sealed")
            XCTAssertEqual(frame.counter, 0)
            let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: keys.prefix(32)), salt: group,
                                             info: Data("Ultima-v4-input".utf8), outputByteCount: 32)
            var reader = RecordReader(key: key)
            let raw = try reader.open(XCTUnwrap(frame.data), counter: 0, aad: Data("event".utf8))
            let input = try XCTUnwrap(JSONSerialization.jsonObject(with: raw) as? [String: Any])
            XCTAssertEqual(input["phase"] as? String, "down")
            XCTAssertEqual(input["screenId"] as? String, "t1")
            XCTAssertEqual(input["x"] as? Double, 0.3)
            let message = "Привет, Ёж! Как дела? 🙂"
            let text = try channel.control(.text(message), epoch: grant)
            let decrypted = try reader.open(XCTUnwrap(text.data), counter: 1, aad: Data("event".utf8))
            let event = try XCTUnwrap(JSONSerialization.jsonObject(with: decrypted) as? [String: Any])
            XCTAssertEqual(event["kind"] as? String, "text")
            XCTAssertEqual(event["text"] as? String, message)
            var interrupted = channel
            var delta = Data([1, 0]) + Data(count: 7) + Data([2, UInt8(computer.utf8.count)])
            delta.append(Data(computer.utf8))
            delta.append(contentsOf: [2, 116, 49])
            delta.append(Data(count: 7) + Data([1]))
            delta.append(try seal(Data([1]), group, Data("video/2/false".utf8), counter: 1))
            XCTAssertThrowsError(try interrupted.video(delta)) { error in
                guard case StreamError.gap = error else { return XCTFail("Expected a reconnect") }
            }
            _ = try channel.control(.touch(.cancel, .zero), epoch: grant)
            channel.permission(false)
            XCTAssertThrowsError(try channel.control(.key(.enter), epoch: grant))
            channel.permission(true)
            XCTAssertThrowsError(try channel.control(.text("stale"), epoch: grant))
            let fresh = try XCTUnwrap(channel.inputEpoch)
            XCTAssertEqual(try channel.control(.key(.home), epoch: fresh).counter, 3)
            let rotated = try seal(Data(repeating: 6, count: 32), keys.suffix(32), Data("key".utf8), counter: 1)
            reply.data = Data(repeating: 0, count: 7) + Data([1]) + rotated
            _ = try channel.receiveExchange(reply)
            XCTAssertNil(channel.inputEpoch)
            XCTAssertThrowsError(try channel.control(.key(.back), epoch: fresh))
            return
        }
        let snapshot = try seal(Data("x".utf8), group, Data("snapshot/\(viewer)/1/80/24".utf8))
        try channel.apply(RelayFrame(type: "snapshot", sourceDeviceId: computer, sessionId: "t1",
                                     viewerDeviceId: viewer, data: snapshot, counter: 0, seq: 1, cols: 80, rows: 24))
        XCTAssertNil(channel.inputEpoch)
        channel.permission(true)
        let grant = try XCTUnwrap(channel.inputEpoch)
        XCTAssertThrowsError(try channel.control(.key(.enter), epoch: grant))
        let resize = try channel.resize(cols: 300, rows: 20, epoch: grant)
        let resizeKey = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: keys.prefix(32)), salt: group,
                                               info: Data("Ultima-v4-resize".utf8), outputByteCount: 32)
        var resizeReader = RecordReader(key: resizeKey)
        XCTAssertEqual(resize.counter, 0)
        XCTAssertEqual(try resizeReader.open(XCTUnwrap(resize.data), counter: 0, aad: Data("resize".utf8)), Data([1, 44, 0, 20]))
        XCTAssertThrowsError(try channel.resize(cols: 0, rows: 24, epoch: grant))
        XCTAssertThrowsError(try channel.resize(cols: 80, rows: 24, epoch: UUID()))
        let size = try seal(Data(), group, Data("size/300/20".utf8), counter: 1)
        try channel.apply(RelayFrame(type: "resized", sourceDeviceId: computer, sessionId: "t1",
                                     data: size, counter: 1, cols: 300, rows: 20))
        let interim = try seal(Data("y".utf8), group, Data("output/2".utf8), counter: 2)
        try channel.apply(RelayFrame(type: "output", sourceDeviceId: computer, sessionId: "t1",
                                     data: interim, counter: 2, seq: 2))
        XCTAssertTrue(channel.awaitingSnapshot)
        let fresh = try seal(Data("xy".utf8), group, Data("snapshot/\(viewer)/1/300/20".utf8), counter: 3)
        try channel.apply(RelayFrame(type: "snapshot", sourceDeviceId: computer, sessionId: "t1",
                                     viewerDeviceId: viewer, data: fresh, counter: 3, seq: 1, cols: 300, rows: 20))
        XCTAssertFalse(channel.awaitingSnapshot)
        XCTAssertEqual(channel.screen?.width, 300)
        XCTAssertEqual(channel.screen?.plainText, "xy")
        let enter = Data([13])
        XCTAssertThrowsError(try channel.input(Data(count: 4097), epoch: grant))
        let frame = try channel.input(enter, epoch: grant)
        XCTAssertEqual(frame.counter, 0)
        let key = HKDF<SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: keys.prefix(32)), salt: group,
                                         info: Data("Ultima-v4-input".utf8), outputByteCount: 32)
        var reader = RecordReader(key: key)
        let encrypted = try XCTUnwrap(frame.data)
        XCTAssertEqual(try reader.open(encrypted, counter: 0, aad: Data("input".utf8)), enter)
        channel.permission(false)
        XCTAssertThrowsError(try channel.input(enter, epoch: grant))
        channel.permission(true)
        XCTAssertThrowsError(try channel.input(enter, epoch: grant))
        let next = try XCTUnwrap(channel.inputEpoch)
        XCTAssertEqual(try channel.input(enter, epoch: next).counter, 1)
        let rotated = try seal(Data(repeating: 6, count: 32), keys.suffix(32), Data("key".utf8), counter: 1)
        reply.data = Data(repeating: 0, count: 7) + Data([1]) + rotated
        _ = try channel.receiveExchange(reply)
        XCTAssertThrowsError(try channel.input(enter, epoch: next))
        XCTAssertEqual(try channel.input(enter, epoch: XCTUnwrap(channel.inputEpoch)).counter, 0)
    }

    func testResumeIsBoundToDeviceAndSession() {
        let host = UUID()
        func terminal(_ device: UUID, _ id: String, _ title: String = "Work") -> SharedTerminal {
            SharedTerminal(sourceDeviceId: device.wireID, sessionId: id, sourceName: "Computer",
                           title: title, cols: 80, rows: 24)
        }
        let original = terminal(host, "one")
        let otherHost = terminal(UUID(), "one")
        let otherSession = terminal(host, "two")
        var history = TerminalHistory()
        history.viewed(otherHost, verifiedID: host)
        XCTAssertNil(history.last)
        history.viewed(original, verifiedID: host)
        history.viewed(otherSession, verifiedID: host)
        history.viewed(original, verifiedID: host)
        XCTAssertEqual(history.tabs, [otherSession, original])
        history.reconcile([], computer: UUID())
        XCTAssertEqual(history.tabs.count, 2)
        var afterRefresh = history
        afterRefresh.retainVerified([host])
        XCTAssertEqual(afterRefresh.last, original)
        afterRefresh.retainVerified([UUID()])
        XCTAssertTrue(afterRefresh.tabs.isEmpty)
        history.withdrawn(otherSession)
        XCTAssertEqual(history.last, original)
        let renamed = terminal(host, "one", "Updated")
        history.reconcile([otherSession, renamed])
        XCTAssertEqual(history.last, renamed)
        history.reconcile([otherHost, otherSession])
        XCTAssertNil(history.last)
        history.viewed(original, verifiedID: host)
        history.withdrawn(original)
        XCTAssertNil(history.last)
    }

    func testDesktopFilesOnNarrowTerminal() throws {
        let listing = "\r\n\u{1b}[1;36mUltima Files\u{1b}[0m /work · write · page 1\r\n" +
            "   1      folder  Проекты\r\n   2        17 B  a; $(test) файл.txt\r\n" +
            "Number opens · d N downloads via Inbox · .. up · [ ] pages · Enter refresh · q quit\r\n" +
            "u receive upload · n new folder · m N move/rename · x N delete\r\nFiles > "
        var screen = try TerminalScreen(cols: 17, rows: 4)
        try screen.apply(Data(listing.utf8), seq: 0, snapshot: true)
        let lines = screen.promptLines
        XCTAssertEqual(DesktopFilePage.parse(lines), .listing(path: "/work", writable: true, page: 1, entries: [
            .init(id: 1, name: "Проекты", bytes: nil), .init(id: 2, name: "a; $(test) файл.txt", bytes: 17)
        ]))
        XCTAssertEqual(DesktopFilePage.input(.download(2), lines: lines), Data("d 2\r".utf8))
        XCTAssertNil(DesktopFilePage.input(.download(1), lines: lines))
        XCTAssertNil(DesktopFilePage.input(.open(3), lines: lines))
        XCTAssertNil(DesktopFilePage.input(.start, lines: lines))
        XCTAssertEqual(DesktopFilePage.input(.uploads, lines: lines), Data("u\r".utf8))
        try screen.apply(Data("u\r\n1 photo.png 122 bytes\r\nSave number here (Enter cancels) > ".utf8),
                         seq: Int64(listing.utf8.count), snapshot: false)
        XCTAssertEqual(DesktopFilePage.input(.save(1), lines: screen.promptLines), Data("1\r".utf8))
        XCTAssertNil(DesktopFilePage.input(.save(2), lines: screen.promptLines))
        XCTAssertNil(DesktopFilePage.input(.download(2), lines: screen.promptLines))
    }

    func testDesktopFilesRejectUnexpectedPrompts() {
        let lines = ["Ultima Files /work · read · page 1", "   1       100 B  report.pdf",
                     "Number opens · d N downloads via Inbox · .. up · [ ] pages · Enter refresh · q quit", "Files > "]
        XCTAssertNil(DesktopFilePage.input(.uploads, lines: lines))
        XCTAssertNil(DesktopFilePage.input(.download(1), lines: lines + ["$ "]))
        XCTAssertNil(DesktopFilePage.input(.open(1), lines: [lines[0], lines[1], lines[1], lines[2], lines[3]]))
        XCTAssertNil(DesktopFilePage.input(.start, lines: []))
        XCTAssertEqual(DesktopFilePage.input(.start, lines: ["$ "]), Data("ultima files\r".utf8))
        XCTAssertEqual(DesktopFilePage.parse(["Files > 1", "hello", "Enter to return > "]), .preview("hello"))
    }

    func testCodexWheelRequiresAlternateScreenAndSGRTracking() throws {
        var grid = try TerminalScreen(cols: 80, rows: 24)
        var seq: Int64 = 0
        func apply(_ value: String) throws {
            let bytes = Data(value.utf8)
            try grid.apply(bytes, seq: seq, snapshot: seq == 0)
            seq += Int64(bytes.count)
        }
        try apply("\u{1B}[?1049h\u{1B}[?1002h")
        XCTAssertFalse(grid.acceptsWheel)
        try apply("\u{1B}[?1006h")
        XCTAssertEqual(grid.wheelInput(steps: 2, column: 3, row: 4), Data("\u{1B}[<64;3;4M\u{1B}[<64;3;4M".utf8))
        XCTAssertEqual(grid.wheelInput(steps: -1, column: 3, row: 4), Data("\u{1B}[<65;3;4M".utf8))
        XCTAssertNil(grid.wheelInput(steps: 1, column: 81, row: 4))
        try apply("\u{1B}[?1002l")
        XCTAssertFalse(grid.acceptsWheel)
        try apply("\u{1B}[?1000;1006h\u{1B}[?1049l")
        XCTAssertNil(grid.wheelInput(steps: 1, column: 1, row: 1))
    }

    func testScrollback() throws {
        var grid = try TerminalScreen(cols: 20, rows: 2)
        var seq: Int64 = 0
        func apply(_ value: String) throws {
            let bytes = Data(value.utf8)
            try grid.apply(bytes, seq: seq, snapshot: seq == 0)
            seq += Int64(bytes.count)
        }
        try apply("Привет\r\nsecond\r\nthird")
        XCTAssertEqual(grid.transcript, "Привет\nsecond\nthird")
        XCTAssertEqual(grid.plainText, "second\nthird")
        try apply("\u{1B}[?1049ha\r\nb\r\nc\u{1B}[?1049l")
        XCTAssertEqual(grid.history, ["Привет"])
        try apply(String(repeating: "row\r\n", count: 1100))
        XCTAssertLessThanOrEqual(grid.history.count, 1000)
        XCTAssertGreaterThan(grid.discarded, 0)
        try apply("\u{1B}[3J")
        XCTAssertTrue(grid.history.isEmpty)
    }

    func testOneFingerScroll() {
        let frame = CGRect(x: -50, y: 100, width: 400, height: 200)
        let anchor = SharedAppViewport.scrollAnchor(location: CGPoint(x: 260, y: 170),
                                                   translation: CGPoint(x: 10, y: -30), frame: frame)
        XCTAssertEqual(anchor, CGPoint(x: 0.75, y: 0.5))
        XCTAssertNil(SharedAppViewport.scrollAnchor(location: .zero, translation: .zero, frame: frame))
        let swipe = SharedAppViewport.wheelDelta(CGPoint(x: 3, y: -40))
        XCTAssertEqual(swipe.steps, CGSize(width: 0, height: 2))
        XCTAssertEqual(swipe.remainder, CGPoint(x: 3, y: -4))
        XCTAssertEqual(SharedAppViewport.wheelDelta(swipe.remainder).steps, .zero)
        XCTAssertEqual(SharedAppViewport.wheelDelta(CGPoint(x: 0, y: 450)).steps.height, -10)
    }

    func testTrackpad() throws {
        let app = SharedApp(sourceDeviceId: "host", screenId: "app-test", title: "Test", width: 100, height: 200)
        let point = SharedAppViewport.moved(CGPoint(x: 0.5, y: 0.5), by: CGPoint(x: 200, y: -300),
            frame: CGRect(x: -50, y: -50, width: 200, height: 200), bounds: CGRect(x: 0, y: 0, width: 100, height: 100))
        XCTAssertEqual(point, CGPoint(x: 0.75, y: 0.25))
        let click = try ScreenInput.rightClick(point).encode(for: app)
        XCTAssertEqual((try JSONSerialization.jsonObject(with: click) as? [String: Any])?["kind"] as? String, "right_click")
        XCTAssertThrowsError(try ScreenInput.rightClick(CGPoint(x: 2, y: 0)).encode(for: app))
        XCTAssertThrowsError(try ScreenInput.scroll(point, .zero).encode(for: app))
        XCTAssertNoThrow(try ScreenInput.scroll(point, CGSize(width: 0, height: -2)).encode(for: app))
    }

    func testOutput() throws {
        var grid = try TerminalScreen(cols: 30, rows: 4)
        let text = Data("old\r\u{1b}[32mПривет".utf8)
        try grid.apply(text.dropLast(), seq: 0, snapshot: true)
        try grid.apply(text.suffix(2), seq: Int64(text.count - 2), snapshot: false)
        XCTAssertEqual(grid.lines[0].map(\.scalar), Array("Привет".unicodeScalars))
        XCTAssertEqual(grid.lines[0].first?.color, 2)
        XCTAssertEqual(grid.plainText, "Привет")
        XCTAssertThrowsError(try grid.apply(Data([65]), seq: 100, snapshot: false))
        let redraw = Data("\u{1b}[1;2H!\u{1b}[K\u{1b}]52;c;ignored\u{7}".utf8)
        try grid.apply(redraw, seq: Int64(text.count), snapshot: false)
        XCTAssertEqual(grid.lines[0].map(\.scalar), Array("П!".unicodeScalars))
        try grid.apply(Data("new".utf8), seq: 100, snapshot: true)
        XCTAssertEqual(grid.lines[0].map(\.scalar), Array("new".unicodeScalars))
        XCTAssertThrowsError(try TerminalScreen(cols: 1001, rows: 1))
    }

    @MainActor
    func testLiveDirectory() throws {
        let app = XCUIApplication()
        app.launch()
        app.buttons["Pair device"].tap()
        let paired = app.buttons["Check identity"].waitForExistence(timeout: 3)
        if !paired { XCTAssertTrue(app.secureTextFields.firstMatch.exists) }
        app.buttons["Done"].tap()
        if paired {
            XCTAssertTrue(app.buttons["localDevice"].waitForExistence(timeout: 18))
            XCTAssertFalse(app.buttons["resume"].exists)
            XCTAssertFalse(app.buttons["Demo controls"].exists)
            app.buttons.matching(identifier: "verifiedDevice").firstMatch.tap()
            XCTAssertTrue(app.staticTexts["Paired computer"].waitForExistence(timeout: 18))
            XCTAssertTrue(app.staticTexts["Relay connected"].waitForExistence(timeout: 5))
            XCUIDevice.shared.press(.home)
            XCTAssertTrue(app.wait(for: .runningBackground, timeout: 10))
            app.activate()
            XCTAssertTrue(app.staticTexts["Relay connected"].waitForExistence(timeout: 25))
            if app.staticTexts["No shared terminals"].exists {
                XCTContext.runActivity(named: "Verified empty directory") { _ in
                    XCTAssertFalse(app.buttons["sharedTerminal"].exists)
                }
            } else {
                XCTContext.runActivity(named: "Verified available shares") { _ in
                    XCTAssertTrue(app.buttons["sharedTerminal"].exists || app.buttons["sharedApp"].exists)
                }
            }
        } else {
            app.tabBars.buttons["Remote"].tap()
            app.buttons["Live terminals"].tap()
            XCTAssertTrue(app.staticTexts["Pair and verify a computer using + on Home first."].waitForExistence(timeout: 5))
        }
        XCTAssertFalse(app.buttons["shell"].exists && app.buttons["shell"].isHittable)
    }
}
