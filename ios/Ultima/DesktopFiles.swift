import SwiftUI

struct DesktopFiles: View {
    @Binding var screen: TerminalScreen?
    let stream: TerminalStream
    let epoch: UUID
    let directory: DeviceDirectory
    let computer: AccountDevice
    @Environment(\.dismiss) private var dismiss
    @State private var request: Task<Void, Never>?
    @State private var message: String?
    @State private var lastSequence: Int64?
    @State private var confirmStart = false
    @State private var download: DesktopFilePage.Entry?

    var body: some View {
        NavigationStack {
            List {
                Section {
                    NavigationLink {
                        MessageInbox(directory: directory, computer: computer)
                    } label: {
                        Label("Messages with \(computer.name)", systemImage: "text.bubble")
                    }
                    NavigationLink {
                        FileInbox(directory: directory, computer: computer)
                    } label: {
                        Label("Transfers with \(computer.name)", systemImage: "tray.and.arrow.down")
                    }
                } footer: {
                    Text("Send an upload or save a download here. Inbox files up to 64 MiB can be read by your server for up to 7 days.")
                }
                if let message { Text(message).font(.callout) }
                if let screen {
                    let lines = screen.promptLines
                    Group {
                        switch DesktopFilePage.parse(lines) {
                        case .listing(let path, let writable, let page, let entries):
                            Section {
                                HStack {
                                    Button("Up", systemImage: "arrow.up") { send(.up) }
                                    Spacer()
                                    Button("Previous", systemImage: "chevron.left") { send(.previous) }.disabled(page == 1)
                                    Text("Page \(page)").font(.caption.monospacedDigit())
                                    Button("Next", systemImage: "chevron.right") { send(.next) }.disabled(entries.count < 12)
                                }.buttonStyle(.borderless).labelStyle(.iconOnly)
                                if entries.isEmpty { Text("Empty folder").foregroundStyle(.secondary) }
                                ForEach(entries) { entry in row(entry) }
                            } header: {
                                Text(path).textCase(nil)
                            }
                            if writable {
                                Button("Receive upload here", systemImage: "square.and.arrow.down") { send(.uploads) }
                            } else {
                                Text("Read only. Enable uploads and file changes on the desktop to receive files here.")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                            Button("Refresh folder") { send(.refresh) }
                            Button("Quit file browser") { send(.quit) }
                        case .uploads(let entries):
                            Section("Save in the current folder") {
                                ForEach(entries) { entry in
                                    Button(entry.name) { send(.save(entry.id)) }
                                }
                                Button("Cancel") { send(.refresh) }
                            }
                        case .preview(let text):
                            Section("Preview") {
                                Text(text).font(.system(.caption, design: .monospaced)).textSelection(.enabled)
                                Button("Back to folder") { send(.refresh) }
                            }
                        case nil:
                            Section {
                                Text("On \(computer.name), open Terminals → gear → Terminal file access and approve a folder. Use a fresh shell with typing allowed and only this iPhone watching.")
                                Text(screen.transcript.suffix(450)).font(.system(.caption, design: .monospaced))
                                Button("Run ultima files", systemImage: "folder") { confirmStart = true }
                                    .disabled(lines.isEmpty || lines.last == "Files > ")
                            } header: { Text("Desktop shell") }
                        }
                    }
                    .disabled(request != nil || screen.expected == lastSequence)
                }
            }
            .navigationTitle("Desktop files")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
            .alert("Run ultima files?", isPresented: $confirmStart) {
                Button("Run") { send(.start) }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("This types ultima files and presses Return in the current terminal. Only continue at an empty shell prompt.")
            }
            .alert("Send to this iPhone?", isPresented: Binding(get: { download != nil }, set: { if !$0 { download = nil } }),
                   presenting: download) { item in
                Button("Send via Inbox") { send(.download(item.id)) }
                Button("Cancel", role: .cancel) {}
            } message: { item in
                Text("\(item.name) will be stored on your server for up to 7 days.")
            }
        }
        .privacySensitive()
        .onChange(of: screen?.expected) {
            confirmStart = false
            download = nil
        }
        .onDisappear { request?.cancel() }
    }

    private func row(_ entry: DesktopFilePage.Entry) -> some View {
        HStack {
            Button {
                send(.open(entry.id))
            } label: {
                Label(entry.name, systemImage: entry.bytes == nil ? "folder.fill" : "doc")
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            if let bytes = entry.bytes {
                Text(Int64(bytes).formatted(.byteCount(style: .file))).font(.caption).foregroundStyle(.secondary)
                Button("Download \(entry.name)", systemImage: "arrow.down.circle") { download = entry }
                    .labelStyle(.iconOnly).disabled(bytes > InboxFile.maxBytes)
            }
        }.buttonStyle(.borderless)
    }

    private func send(_ action: DesktopFilePage.Action) {
        guard request == nil, let sequence = screen?.expected, sequence != lastSequence else { return }
        lastSequence = sequence
        message = nil
        request = Task {
            defer { request = nil }
            do {
                try await stream.submitFileAction(action, sequence: sequence, epoch: epoch)
                if action == .quit { dismiss(); return }
                if case .download = action { message = "Download requested. Open Transfers and refresh to check delivery." }
                if case .save = action { message = "Save requested. Refresh the folder to check delivery." }
                for _ in 0..<50 {
                    try await Task.sleep(for: .milliseconds(100))
                    if screen?.expected != sequence { return }
                }
                message = "No response. Return to the terminal to check the prompt before retrying."
            } catch {
                if !Task.isCancelled { message = "Couldn’t confirm the request. Check the terminal before continuing." }
            }
        }
    }
}
