import Foundation

enum BoardColumn: String, Codable, CaseIterable {
    case todo = "TODO", active = "IN_PROGRESS", review = "REVIEW", done = "DONE"

    var title: String {
        switch self {
        case .todo: "To do"
        case .active: "In progress"
        case .review: "Review"
        case .done: "Done"
        }
    }
}

struct BoardTask: Codable, Identifiable, Equatable {
    var taskId = UUID().wireID
    let ownerId: String
    var title = ""
    var notes = ""
    var status = BoardColumn.todo
    var order: Int64 = 0
    var area = ""
    var plannedDate: String?
    var estimateMinutes: Int?
    var revision: Int64 = 0
    var deleted = false
    var placement = false
    var beforeId: String?
    var id: String { taskId }

    var valid: Bool {
        !title.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
        title.utf16.count <= 200 && notes.utf16.count <= 10000 && area.utf16.count <= 60 &&
        (1...10080).contains(estimateMinutes ?? 1)
    }

    static func dateFormat(_ pattern: String) -> DateFormatter {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.calendar = Calendar(identifier: .gregorian)
        formatter.dateFormat = pattern
        return formatter
    }
}

struct TaskReminder: Codable, Identifiable {
    var id = UUID().wireID
    let ownerId: String
    let targetDeviceId: String
    let taskId: String
    let title: String
    let dueAt: Int64
    let localDateTime: String
    let zoneId: String
    var occurrenceId = UUID().wireID
    var status = "PENDING"
    var revision: Int64 = 0
    var attempts: Int64 = 0
    let senderDeviceId: String?
    var date: Date { Date(timeIntervalSince1970: Double(dueAt) / 1000) }
    var notificationID: String { "task." + occurrenceId }
}

enum BoardFault: Error { case invalid, stale, rejected, storage }

// Kotlin requires explicit nulls for nullable fields without a default.
// Sorted keys keep retries byte-stable, including the JSON payload hashed by the server.
func wireJSON(_ value: some Encodable, nullable: [String] = []) throws -> [String: Any] {
    let data = try JSONEncoder().encode(value)
    guard var object = try JSONSerialization.jsonObject(with: data) as? [String: Any] else { throw BoardFault.invalid }
    for key in nullable where object[key] == nil { object[key] = NSNull() }
    return object
}

struct BoardEdit: Codable {
    enum Value: Codable { case task(BoardTask), reminder(TaskReminder) }
    let id: String
    init(value: Value) { id = UUID().wireID; self.value = value }
    let value: Value
    var kind: String {
        switch value {
        case .task: "task"
        case .reminder: "reminder"
        }
    }

    var entity: String {
        switch value {
        case .task(let task): task.id
        case .reminder(let reminder): reminder.id
        }
    }

    func request() throws -> Data {
        let payload: [String: Any]
        let revision: Int64
        switch value {
        case .task(let task):
            revision = task.revision
            payload = try wireJSON(task, nullable: ["plannedDate", "estimateMinutes"])
        case .reminder(let reminder):
            revision = reminder.revision
            payload = try wireJSON(reminder)
        }
        let operation: [String: Any] = ["kind": kind, "operationId": id, "entityId": entity,
                                        "expectedRevision": revision - 1, "payload": payload]
        return try JSONSerialization.data(withJSONObject: ["protocolVersion": 1, "operations": [operation]], options: .sortedKeys)
    }
}

struct BoardRecord: Decodable {
    let kind: String
    let id: String
    let revision: Int64
    let cursor: Int64
    let deleted: Bool
    let value: BoardEdit.Value?

    enum Keys: CodingKey { case kind, id, revision, cursor, deleted, payload }

    init(from decoder: Decoder) throws {
        let box = try decoder.container(keyedBy: Keys.self)
        kind = try box.decode(String.self, forKey: .kind)
        id = try box.decode(String.self, forKey: .id)
        revision = try box.decode(Int64.self, forKey: .revision)
        cursor = try box.decode(Int64.self, forKey: .cursor)
        deleted = try box.decode(Bool.self, forKey: .deleted)
        switch kind {
        case "task": value = .task(try box.decode(BoardTask.self, forKey: .payload))
        case "reminder": value = .reminder(try box.decode(TaskReminder.self, forKey: .payload))
        default: value = nil // Focus and timer events also advance the account cursor.
        }
    }
}

struct BoardPage: Decodable {
    let changes: [BoardRecord]
    let cursor: Int64
    let latestCursor: Int64
    let resetRequired: Bool
}

struct BoardReply: Decodable {
    struct Result: Decodable {
        let operationId: String
        let accepted: Bool
        let record: BoardRecord?
    }
    let results: [Result]
}

struct TaskLedger: Codable {
    let account: String
    let device: String
    var cursor: Int64 = 0
    var base: [String: BoardTask] = [:]
    var receipts: [String: TaskReminder] = [:]
    var pending: [BoardEdit] = []
    var conflicts: Set<String> = []
    var scheduled: Set<String> = []
    var timer = TimerLedger()

    func refreshInterval(visible: Bool, lowPower: Bool) -> Duration {
        if timer.local != nil || timer.command != nil || !timer.uploads.isEmpty ||
            pending.contains(where: { !conflicts.contains($0.entity) }) { return .seconds(15) }
        if visible { return .seconds(lowPower ? 30 : 15) }
        return .seconds(lowPower ? 120 : 60)
    }

    var tasks: [BoardTask] {
        var items = base.values.filter { !$0.deleted }.sorted { ($0.order, $0.id) < ($1.order, $1.id) }
        for edit in pending {
            guard case .task(let task) = edit.value else { continue }
            if let index = items.firstIndex(where: { $0.id == task.id }) {
                if !task.placement { items[index] = task; continue }
                items.remove(at: index)
            }
            let anchor = items.firstIndex { $0.id == task.beforeId && $0.status == task.status }
            items.insert(task, at: anchor ?? items.endIndex)
        }
        return items
    }

    var reminders: [TaskReminder] {
        var all = receipts
        for edit in pending {
            if case .reminder(let reminder) = edit.value { all[reminder.id] = reminder }
        }
        return all.values.filter { $0.status == "PENDING" && !conflicts.contains($0.id) }
            .sorted { $0.dueAt < $1.dueAt }
    }

    mutating func save(_ input: BoardTask, before: String? = nil, moving: Bool = false) throws {
        var task = input
        let old = tasks.first { $0.id == task.id }
        guard task.valid, task.ownerId == account, (old?.revision ?? 0) == task.revision,
              task.revision < Int64.max, !conflicts.contains(task.id) else { throw BoardFault.stale }
        task.placement = moving || old?.status != task.status
        task.beforeId = before
        task.revision += 1
        pending.append(BoardEdit(value: .task(task)))
    }

    mutating func queue(_ input: TaskReminder) {
        var item = input
        item.revision += 1
        pending.append(BoardEdit(value: .reminder(item)))
    }

    mutating func merge(_ record: BoardRecord) throws {
        guard record.revision > 0, record.revision < Int64.max else { throw BoardFault.invalid }
        switch record.value {
        case .task(let task):
            guard task.id == record.id, task.ownerId == account, task.revision == record.revision,
                  task.deleted == record.deleted else { throw BoardFault.invalid }
            if (base[record.id]?.revision ?? 0) < record.revision { base[record.id] = task }
        case .reminder(let item):
            guard item.id == record.id, item.ownerId == account, item.revision == record.revision,
                  UUID(uuidString: item.occurrenceId) != nil, item.attempts >= 0, item.attempts < Int64.max,
                  !receipts.values.contains(where: { $0.id != item.id && $0.occurrenceId == item.occurrenceId }) else { throw BoardFault.invalid }
            if item.targetDeviceId == device && (receipts[item.id]?.revision ?? 0) < record.revision {
                receipts[item.id] = item
            }
        case nil: break
        }
    }

    mutating func apply(_ page: BoardPage) throws {
        if page.resetRequired {
            guard cursor > page.latestCursor else { throw BoardFault.invalid }
            cursor = 0
            base.removeAll()
            receipts.removeAll()
            conflicts.formUnion(pending.map(\.entity))
            return
        }
        guard page.cursor <= page.latestCursor, page.cursor == (page.changes.last?.cursor ?? cursor),
              !page.changes.isEmpty || cursor == page.latestCursor else { throw BoardFault.invalid }
        for record in page.changes {
            guard record.cursor > cursor else { throw BoardFault.invalid }
            try merge(record)
            cursor = record.cursor
        }
    }

    mutating func acknowledge(_ reply: BoardReply, edit: BoardEdit) throws {
        guard let result = reply.results.first, reply.results.count == 1, result.operationId == edit.id,
              result.record == nil || (result.record?.id == edit.entity && result.record?.kind == edit.kind) else { throw BoardFault.invalid }
        if let record = result.record { try merge(record) }
        if result.accepted {
            guard let record = result.record, record.value != nil else { throw BoardFault.invalid }
            pending.removeAll { $0.id == edit.id }
        } else {
            conflicts.insert(edit.entity)
        }
    }
}
