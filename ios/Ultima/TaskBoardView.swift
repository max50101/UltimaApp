import SwiftUI

struct UpcomingTasks: View {
    let board: TaskBoardStore
    let open: () -> Void

    var body: some View {
        let tasks = board.state.tasks.filter { $0.status != .done }
            .sorted { ($0.plannedDate ?? "9999") < ($1.plannedDate ?? "9999") }
        if !tasks.isEmpty || board.state.timer.local != nil {
            Button(action: open) {
                VStack(alignment: .leading, spacing: 10) {
                    Label("Up next", systemImage: "checkmark.circle").font(.headline)
                    if let interval = board.state.timer.local {
                        Label(interval.activity, systemImage: "timer")
                    }
                    ForEach(tasks.prefix(3)) { task in
                        HStack {
                            Text(task.title).lineLimit(1)
                            Spacer()
                            if let date = task.plannedDate { Text(date).font(.caption).foregroundStyle(.secondary) }
                        }
                    }
                }
                .padding().background(.background, in: .rect(cornerRadius: 16))
            }
            .buttonStyle(.plain)
        }
    }
}

struct TaskBoardView: View {
    @Bindable var board: TaskBoardStore
    @State private var editing: BoardTask?
    @State private var reminding: BoardTask?
    @State private var completing: BoardTask?
    @State private var resolving: String?
    @State private var notifications = false
    private let alerts = UltimaAlerts.shared

    var body: some View {
        let tasks = board.state.tasks
        List {
            Section {
                HStack {
                    if board.busy { ProgressView() }
                    Text(board.connection)
                    Spacer()
                    if !board.demo && !board.state.pending.isEmpty {
                        Text("\(board.state.pending.count) pending")
                    }
                }.font(.caption).foregroundStyle(.secondary)
                if let error = board.error {
                    Button(error) { board.error = nil }.foregroundStyle(.red)
                }
                ForEach(board.state.conflicts.sorted(), id: \.self) { id in
                    Button { resolving = id } label: {
                        Label("Resolve changes · " + (tasks.first { $0.id == id }?.title ?? "Reminder"),
                              systemImage: "exclamationmark.triangle")
                    }
                }
            }
            TimerSection(board: board)
            if !board.state.reminders.isEmpty {
                Section("Reminders") {
                    ForEach(board.state.reminders) { item in
                        HStack {
                            VStack(alignment: .leading) {
                                Text(item.title)
                                Text(item.date, format: .dateTime.month().day().hour().minute())
                                    .font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Button("Cancel reminder", systemImage: "bell.slash") {
                                var cancelled = item
                                cancelled.status = "CANCELLED"
                                board.change { $0.queue(cancelled) }
                            }.labelStyle(.iconOnly)
                        }
                    }
                    if !alerts.enabled || !alerts.reminders {
                        Button("Enable reminder notifications") { notifications = true }
                    }
                }
            }
            if tasks.isEmpty {
                ContentUnavailableView("No tasks yet", systemImage: "checklist",
                                       description: Text("Use + to add your first task."))
            }
            ForEach(BoardColumn.allCases, id: \.self) { column in
                let rows = tasks.filter { $0.status == column }
                if !rows.isEmpty {
                    Section("\(column.title) · \(rows.count)") {
                        ForEach(rows) { task in row(task) }
                            .onMove { offsets, destination in
                                guard let first = offsets.first, offsets.count == 1 else { return }
                                let anchor = destination < rows.count ? rows[destination].id : nil
                                if anchor != rows[first].id {
                                    board.change { try $0.save(rows[first], before: anchor, moving: true) }
                                }
                            }
                    }
                }
            }
        }
        .navigationTitle("Tasks")
        .refreshable { await board.sync() }
        .toolbar {
            if !tasks.isEmpty { EditButton() }
            Button("New task", systemImage: "plus") { editing = BoardTask(ownerId: board.state.account) }
        }
        .sheet(item: $editing) { task in TaskEditor(board: board, draft: task) }
        .sheet(item: $reminding) { task in ReminderEditor(board: board, task: task) }
        .sheet(isPresented: $notifications) { NotificationPreferencesView() }
        .confirmationDialog("Complete task and stop the timer?", isPresented: .init(
            get: { completing != nil }, set: { if !$0 { completing = nil } }), presenting: completing) { task in
            Button("Complete and stop") { board.change { try $0.save(task); try $0.timer.close(stop: true) } }
            Button("Complete and keep timing") { board.change { try $0.save(task) } }
        }
        .confirmationDialog("Another change conflicts with this edit.", isPresented: .init(
            get: { resolving != nil }, set: { if !$0 { resolving = nil } }), presenting: resolving) { id in
            if var copy = tasks.first(where: { $0.id == id }) {
                Button("Save my task as a new copy") {
                    copy.taskId = UUID().wireID
                    copy.revision = 0
                    resolve(id, copy: copy)
                }
            }
            Button("Discard my changes", role: .destructive) { resolve(id, copy: nil) }
        } message: { id in
            Text(board.state.base[id].map { "Desktop version: \($0.title)\n\($0.notes)" } ??
                 "Review the current version before discarding your changes.")
        }
    }

    private func resolve(_ id: String, copy: BoardTask?) {
        board.change { state in
            state.pending.removeAll { $0.entity == id }
            state.conflicts.remove(id)
            if let copy { try state.save(copy) }
        }
    }

    private func row(_ task: BoardTask) -> some View {
        HStack(spacing: 12) {
            let done = task.status == .done
            Button(done ? "Reopen" : "Complete", systemImage: done ? "checkmark.circle.fill" : "circle") {
                var changed = task
                changed.status = done ? .todo : .done
                if !done, board.state.timer.local?.task == task.id, board.state.timer.local?.status == "RUNNING" {
                    completing = changed
                } else { board.change { try $0.save(changed) } }
            }.labelStyle(.iconOnly).font(.title2)
            .accessibilityValue(task.title)
            Button { editing = task } label: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(task.title).strikethrough(done)
                    if !task.notes.isEmpty { Text(task.notes).lineLimit(2).font(.subheadline).foregroundStyle(.secondary) }
                    let details = [task.area, task.plannedDate, task.estimateMinutes.map { "\($0) min" }]
                        .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · ")
                    if !details.isEmpty { Text(details).font(.caption).foregroundStyle(.secondary) }
                }.frame(maxWidth: .infinity, alignment: .leading).contentShape(Rectangle())
            }.foregroundStyle(.primary)
            .accessibilityHint("Edit task")
            Menu {
                if !done {
                    Button("Start timer", systemImage: "play") { board.change { try $0.timer.start(task) } }
                        .disabled(board.state.timer.local != nil || board.state.timer.authority.sessionId != nil ||
                                  board.state.timer.command != nil)
                    if !board.demo {
                        Button("Add reminder", systemImage: "bell") { reminding = task }
                    }
                }
                ForEach(BoardColumn.allCases.filter { $0 != task.status }, id: \.self) { status in
                    Button("Move to \(status.title)") {
                        var changed = task
                        changed.status = status
                        if status == .done && board.state.timer.local?.task == task.id &&
                            board.state.timer.local?.status == "RUNNING" {
                            completing = changed
                        } else { board.change { try $0.save(changed) } }
                    }
                }
            } label: { Label("Task actions", systemImage: "ellipsis.circle").labelStyle(.iconOnly).font(.title2) }
            .accessibilityValue(task.title)
        }
        .buttonStyle(.borderless)
    }
}

private struct TaskEditor: View {
    let board: TaskBoardStore
    @State var draft: BoardTask
    @Environment(\.dismiss) private var dismiss
    @State private var minutes = ""
    @State private var failed = false
    @State private var confirm = false
    private let format = BoardTask.dateFormat("yyyy-MM-dd")

    var body: some View {
        NavigationStack {
            Form {
                TextField("Title", text: $draft.title)
                TextField("Notes", text: $draft.notes, axis: .vertical).lineLimit(3...10)
                Picker("Status", selection: $draft.status) {
                    ForEach(BoardColumn.allCases, id: \.self) { Text($0.title).tag($0) }
                }
                TextField("Area", text: $draft.area)
                TextField("Estimate in minutes", text: $minutes).keyboardType(.numberPad)
                Toggle("Plan a date", isOn: .init(get: { draft.plannedDate != nil },
                    set: { draft.plannedDate = $0 ? format.string(from: .now) : nil }))
                if let date = draft.plannedDate {
                    DatePicker("Planned", selection: .init(get: { format.date(from: date) ?? .now },
                        set: { draft.plannedDate = format.string(from: $0) }), displayedComponents: .date)
                }
                if failed { Text(board.error ?? "Couldn’t save.").foregroundStyle(.red) }
                if draft.title.utf16.count > 200 || draft.area.utf16.count > 60 || draft.notes.utf16.count > 10000 {
                    Text("Use up to 200 characters for the title, 60 for area and 10,000 for notes.")
                }
                if !minutes.isEmpty && !(1...10080).contains(Int(minutes) ?? 0) { Text("Enter 1–10,080 minutes.") }
            }
            .navigationTitle(draft.revision == 0 ? "New task" : "Edit task")
            .navigationBarTitleDisplayMode(.inline)
            .onAppear { minutes = draft.estimateMinutes.map(String.init) ?? "" }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        if draft.status == .done && board.state.timer.local?.task == draft.id &&
                            board.state.timer.local?.status == "RUNNING" { confirm = true }
                        else { save(stop: false) }
                    }.disabled(!draft.valid || (!minutes.isEmpty && !(1...10080).contains(Int(minutes) ?? 0)))
                }
            }
            .confirmationDialog("Stop the timer too?", isPresented: $confirm) {
                Button("Complete and stop") { save(stop: true) }
                Button("Complete and keep timing") { save(stop: false) }
            }
        }
    }

    private func save(stop: Bool) {
        draft.title = draft.title.trimmingCharacters(in: .whitespacesAndNewlines)
        draft.area = draft.area.trimmingCharacters(in: .whitespacesAndNewlines)
        draft.estimateMinutes = Int(minutes)
        if board.change({ state in
            try state.save(draft)
            if stop { try state.timer.close(stop: true) }
        }) { dismiss() } else { failed = true }
    }
}

private struct ReminderEditor: View {
    let board: TaskBoardStore
    let task: BoardTask
    @State private var due = Date.now.addingTimeInterval(3600)
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            Form {
                Text(task.title)
                DatePicker("Remind me", selection: $due, in: Date.now...)
                Text(TimeZone.current.identifier).foregroundStyle(.secondary)
                Text("This reminder syncs to your account and alerts this iPhone.")
            }
            .navigationTitle("Add reminder")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Save") {
                        let date = BoardTask.dateFormat("yyyy-MM-dd'T'HH:mm:ss").string(from: due)
                        let item = TaskReminder(ownerId: task.ownerId, targetDeviceId: board.state.device,
                            taskId: task.id, title: task.title, dueAt: Int64(due.timeIntervalSince1970 * 1000),
                            localDateTime: date, zoneId: TimeZone.current.identifier, senderDeviceId: board.state.device)
                        if board.change({ $0.queue(item) }) { dismiss() }
                    }.disabled(due <= .now)
                }
            }
        }
    }
}
