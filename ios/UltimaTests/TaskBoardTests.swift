import XCTest

final class TaskBoardTests: XCTestCase {
    let owner = UUID().wireID
    let phone = UUID().wireID

    func testRefreshCadencePreservesPendingWork() throws {
        var ledger = TaskLedger(account: owner, device: phone)
        XCTAssertEqual(ledger.refreshInterval(visible: false, lowPower: false), .seconds(60))
        XCTAssertEqual(ledger.refreshInterval(visible: false, lowPower: true), .seconds(120))
        XCTAssertEqual(ledger.refreshInterval(visible: true, lowPower: false), .seconds(15))
        XCTAssertEqual(ledger.refreshInterval(visible: true, lowPower: true), .seconds(30))
        let task = BoardTask(ownerId: owner, title: "Work")
        try ledger.save(task)
        XCTAssertEqual(ledger.refreshInterval(visible: false, lowPower: true), .seconds(15))
        ledger.conflicts.insert(task.id)
        XCTAssertEqual(ledger.refreshInterval(visible: false, lowPower: true), .seconds(120))
        try ledger.timer.start(task)
        XCTAssertEqual(ledger.refreshInterval(visible: false, lowPower: true), .seconds(15))
    }

    func testUnchangedTimerPollingSkipsCheckpoint() throws {
        var timer = TimerLedger()
        let idle = TimeOverview(authority: AccountTimer(), provisionalMillis: 0)
        XCTAssertFalse(timer.needsCheckpoint(idle))
        XCTAssertTrue(timer.needsCheckpoint(TimeOverview(authority: AccountTimer(generation: 1), provisionalMillis: 0)))
        XCTAssertTrue(timer.needsCheckpoint(TimeOverview(authority: AccountTimer(), provisionalMillis: 1200)))
        try timer.start(BoardTask(ownerId: owner, title: "Work"))
        XCTAssertTrue(timer.needsCheckpoint(idle))
    }

    func testOfflineOrderAndStableRetry() throws {
        var ledger = TaskLedger(account: owner, device: phone)
        let a = BoardTask(ownerId: owner, title: "Тест")
        let b = BoardTask(ownerId: owner, title: "Another")
        try ledger.save(a)
        try ledger.save(b)
        try ledger.save(ledger.tasks[1], before: a.id, moving: true)
        XCTAssertEqual(ledger.tasks.map(\.title), ["Another", "Тест"])
        let restored = try JSONDecoder().decode(TaskLedger.self, from: JSONEncoder().encode(ledger))
        XCTAssertEqual(try ledger.pending.map { try $0.request() }, try restored.pending.map { try $0.request() })
        let json = String(decoding: try restored.pending[2].request(), as: UTF8.self)
        XCTAssertTrue(json.contains("\"beforeId\":\"\(a.id)\""))
        XCTAssertTrue(json.contains("\"expectedRevision\":1"))
        XCTAssertTrue(json.contains("\"plannedDate\":null"))
        XCTAssertTrue(json.contains("\"estimateMinutes\":null"))
        XCTAssertThrowsError(try ledger.save(b))
        var complete = ledger.tasks[0]
        complete.status = .done
        try ledger.save(complete)
        XCTAssertEqual(ledger.tasks.last?.status, .done)
    }

    func testPullConflictAndScope() throws {
        var ledger = TaskLedger(account: owner, device: phone)
        var task = BoardTask(ownerId: owner, title: "Desktop", revision: 1)
        func record(_ task: BoardTask) throws -> [String: Any] {
            ["id": task.id, "kind": "task", "cursor": task.revision, "revision": task.revision,
             "deleted": false, "payload": try wireJSON(task)]
        }
        let page: [String: Any] = ["changes": [try record(task)], "cursor": 1, "latestCursor": 1, "resetRequired": false]
        let data = try JSONSerialization.data(withJSONObject: page)
        let decoded = try JSONDecoder().decode(BoardPage.self, from: data)
        try ledger.apply(decoded)
        var foreign = TaskLedger(account: UUID().wireID, device: phone)
        XCTAssertThrowsError(try foreign.apply(decoded))
        task.title = "Phone draft"
        try ledger.save(task)
        let edit = ledger.pending[0]
        task.title = "Desktop edit"
        task.revision = 2
        let result: [String: Any] = ["operationId": edit.id, "accepted": false, "record": try record(task)]
        let reply = try JSONSerialization.data(withJSONObject: ["results": [result]])
        try ledger.acknowledge(JSONDecoder().decode(BoardReply.self, from: reply), edit: edit)
        XCTAssertEqual(ledger.tasks.first?.title, "Phone draft")
        XCTAssertEqual(ledger.base[task.id]?.title, "Desktop edit")
        XCTAssertTrue(ledger.conflicts.contains(task.id))
    }

    func testReconnectAcceptsCreateBeforeOfflineEdit() throws {
        var ledger = TaskLedger(account: owner, device: phone)
        try ledger.save(BoardTask(ownerId: owner, title: "Initial"))
        var task = ledger.tasks[0]
        task.title = "Offline edit"
        try ledger.save(task)
        for revision in 1...2 {
            let edit = ledger.pending[0]
            guard case .task(var canonical) = edit.value else { return XCTFail("Missing task edit") }
            canonical.order = 1024
            canonical.placement = false
            let record: [String: Any] = ["id": canonical.id, "kind": "task", "cursor": revision,
                "revision": revision, "deleted": false, "payload": try wireJSON(canonical)]
            let result: [String: Any] = ["operationId": edit.id, "accepted": true, "record": record]
            let data = try JSONSerialization.data(withJSONObject: ["results": [result]])
            try ledger.acknowledge(JSONDecoder().decode(BoardReply.self, from: data), edit: edit)
            XCTAssertEqual(ledger.tasks.first?.title, "Offline edit")
        }
        XCTAssertEqual(ledger.tasks.first?.order, 1024)
        XCTAssertTrue(ledger.pending.isEmpty)
        XCTAssertEqual(ledger.cursor, 0, "A push receipt cannot skip other devices’ changes.")
    }

    func testReminderCancellationSurvivesRelaunch() throws {
        var ledger = TaskLedger(account: owner, device: phone)
        let reminder = TaskReminder(ownerId: owner, targetDeviceId: phone, taskId: UUID().wireID,
            title: "Call", dueAt: 1_800_000_000_000, localDateTime: "2027-01-15T08:00:00",
            zoneId: "UTC", senderDeviceId: phone)
        ledger.queue(reminder)
        var saved = try JSONDecoder().decode(TaskLedger.self, from: JSONEncoder().encode(ledger))
        var cancel = try XCTUnwrap(saved.reminders.first)
        XCTAssertEqual(cancel.notificationID, reminder.notificationID)
        cancel.status = "CANCELLED"
        saved.queue(cancel)
        XCTAssertTrue(saved.reminders.isEmpty)
        XCTAssertTrue(String(decoding: try saved.pending.last!.request(), as: UTF8.self).contains("\"expectedRevision\":1"))
    }

    func testMonotonicTimerAndClaim() throws {
        var timer = TimerLedger()
        let start = TimerTick(wall: 10000, ticks: 2000)
        let task = BoardTask(ownerId: owner, title: "Write")
        try timer.start(task, now: start)
        try timer.reconcile(AccountTimer(generation: 4), device: phone, now: start)
        let claim = try XCTUnwrap(timer.command)
        XCTAssertEqual(claim.action, "claim")
        try timer.checkpoint(account: owner, device: phone)
        XCTAssertTrue(String(decoding: timer.uploads[0], as: UTF8.self).contains("\"endedAt\":null"))
        let restored = try JSONDecoder().decode(TimerLedger.self, from: JSONEncoder().encode(timer))
        XCTAssertEqual(restored.command?.commandId, claim.commandId)
        XCTAssertEqual(restored.uploads, timer.uploads)
        let current = AccountTimer(generation: 5, sessionId: claim.sessionId, deviceId: phone,
            segmentId: claim.segmentId, activity: task.title, taskId: task.id, startedAt: start.wall)
        try timer.reconcile(current, device: phone, now: start)
        let end = TimerTick(wall: 60000, ticks: 3000)
        try timer.close(stop: false, now: end)
        try timer.reconcile(current, device: phone, now: end)
        XCTAssertEqual(timer.local?.elapsed, 1000)
        XCTAssertEqual(timer.local?.changed, true)
        XCTAssertEqual(timer.command?.expectedGeneration, 5)
        XCTAssertEqual(timer.command?.action, "pause")
        try timer.checkpoint(account: owner, device: phone)
        XCTAssertNil(timer.local)
    }

    func testTakeoverRequiresFreshAuthority() throws {
        var timer = TimerLedger()
        let id = UUID().wireID
        let remote = AccountTimer(generation: 4, sessionId: id, deviceId: UUID().wireID,
                                  segmentId: UUID().wireID, activity: "Work", startedAt: 500)
        timer.authority = remote
        try timer.request("take", session: id)
        XCTAssertNil(timer.local)
        var stale = timer
        try stale.reconcile(remote, device: phone)
        XCTAssertNil(stale.local)
        let owned = AccountTimer(generation: 5, sessionId: id, deviceId: phone,
                                 segmentId: timer.command?.segmentId, activity: "Work", startedAt: 600)
        try timer.reconcile(owned, device: phone)
        XCTAssertEqual(timer.local?.generation, 5)
        try timer.reconcile(AccountTimer(generation: 6), device: phone)
        XCTAssertEqual(timer.local?.status, "PAUSED")
        XCTAssertNil(timer.command)
    }

    func testPausedResumeDoesNotUploadPriorElapsedTwice() throws {
        var timer = TimerLedger()
        let id = UUID().wireID
        timer.paused = [PausedSession(id: id, activity: "Work", elapsedMillis: 9000)]
        try timer.request("resume", session: id)
        let owned = AccountTimer(generation: 1, sessionId: id, deviceId: phone,
                                 segmentId: timer.command?.segmentId, activity: "Work", startedAt: 600)
        try timer.reconcile(owned, device: phone, now: TimerTick(wall: 600, ticks: 100))
        let end = TimerTick(wall: 1600, ticks: 1100)
        XCTAssertEqual(timer.local?.displayMillis(end), 10000)
        try timer.close(stop: true, now: end)
        XCTAssertEqual(timer.local?.elapsed, 1000)
        try timer.reconcile(owned, device: phone, now: end)
        XCTAssertEqual(timer.command?.action, "stop")
    }

    func testLostClaimResponseCannotRestartStoppedSession() throws {
        var timer = TimerLedger()
        try timer.start(BoardTask(ownerId: owner, title: "Work"))
        try timer.reconcile(AccountTimer(), device: phone)
        XCTAssertEqual(timer.command?.action, "claim")
        try timer.reconcile(AccountTimer(generation: 2), device: phone)
        XCTAssertNil(timer.command)
        XCTAssertEqual(timer.local?.status, "PAUSED")
    }

    @MainActor
    func testDemoBoard() throws {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launch()
        let tab = app.tabBars.buttons["Tasks"]
        XCTAssertTrue(tab.waitForExistence(timeout: 12))
        tab.tap()
        guard app.staticTexts["Local demo · Changes last until the app closes"].waitForExistence(timeout: 5)
        else { throw XCTSkip("No demo board. Leave real account data untouched.") }
        app.buttons["New task"].tap()
        let title = app.textFields["Title"]
        XCTAssertTrue(title.waitForExistence(timeout: 5))
        title.tap()
        title.typeText("Test run")
        app.buttons["Save"].tap()
        let menu = app.buttons["Task actions"].firstMatch
        XCTAssertTrue(menu.waitForExistence(timeout: 5))
        XCTAssertEqual(app.buttons["Complete"].value as? String, "Test run")
        menu.tap()
        app.buttons["Start timer"].tap()
        app.buttons["Pause"].tap()
        app.buttons["Resume"].tap()
        app.buttons["Stop"].tap()
        app.buttons["Complete"].tap()
        XCTAssertTrue(app.buttons["Reopen"].waitForExistence(timeout: 5))
    }
}
