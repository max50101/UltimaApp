import SwiftUI
import UniformTypeIdentifiers

struct FileInbox: View {
    let directory: DeviceDirectory
    let computer: AccountDevice?

    init(directory: DeviceDirectory, computer: AccountDevice? = nil) {
        self.directory = directory
        self.computer = computer
        _recipient = State(initialValue: computer?.id)
    }

    @State private var files: [InboxFile]?
    @State private var recipient: UUID?
    @State private var selection: URL?
    @State private var picking = false
    @State private var export: StagedFile?
    @State private var backgroundTask = UIBackgroundTaskIdentifier.invalid
    @State private var transfer: Task<Void, Never>?
    @State private var activity = ""
    @State private var fraction = 0.0
    @State private var message: String?
    @State private var loading = false
    @State private var saved: Set<UUID> = []

    private var destination: AccountDevice? { directory.others.first { $0.id == recipient } }

    var body: some View {
        List {
            if transfer != nil {
                Section {
                    ProgressView(value: fraction) { Text(activity) }
                    Button("Cancel transfer", role: .cancel) { transfer?.cancel() }
                }
            }
            if let message {
                Section { Text(message).font(.callout).accessibilityIdentifier("transferMessage") }
            }
            Section {
                if directory.others.isEmpty {
                    Text("Connect another device to send files.").foregroundStyle(.secondary)
                } else {
                    if let computer {
                        LabeledContent("Send to", value: computer.name)
                    } else {
                        Picker("Send to", selection: $recipient) {
                            Text("Choose device").tag(UUID?.none)
                            ForEach(directory.others) { device in
                                Text("\(device.name) · \(device.id.wireID.prefix(8))").tag(Optional(device.id))
                            }
                        }
                    }
                    Button { picking = true } label: {
                        Label(selection?.lastPathComponent ?? "Browse Files", systemImage: "folder")
                    }
                    if let selection, let destination {
                        Button("Send to \(destination.name)", systemImage: "paperplane") {
                            upload(selection, to: destination)
                        }.accessibilityIdentifier("sendInboxFile")
                    }
                }
            } header: {
                Text("Send a file")
            } footer: {
                Text("Up to 64 MiB. Files pass through your server and are stored there for up to 7 days. The server can read them.")
            }.disabled(transfer != nil || loading)
            Section("Received files") {
                if loading { ProgressView("Checking Inbox…") }
                if let files {
                    if files.isEmpty {
                        ContentUnavailableView("No files yet", systemImage: "tray",
                            description: Text("Files sent to this iPhone will appear here."))
                    }
                    ForEach(files) { file in
                        Button { download(file) } label: {
                            HStack(spacing: 12) {
                                Image(systemName: "doc.fill").foregroundStyle(Color.brand)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(file.fileName).font(.headline)
                                    Text("\(file.senderName) · \(Int64(file.size).formatted(.byteCount(style: .file)))")
                                        .font(.subheadline).foregroundStyle(.secondary)
                                    if saved.contains(file.id) { Text("Saved to Files").font(.caption) }
                                }
                                Spacer()
                                Image(systemName: "square.and.arrow.down").foregroundStyle(Color.brand)
                            }.contentShape(Rectangle())
                        }.buttonStyle(.plain)
                            .disabled(transfer != nil || loading)
                            .accessibilityHint("Download, verify and choose a save location")
                    }
                }
            }
        }
        .navigationTitle("Inbox")
        .privacySensitive()
        .toolbar {
            Button("Refresh Inbox", systemImage: "arrow.clockwise") { Task { await refresh() } }
                .disabled(loading || transfer != nil)
        }
        .task { await refresh() }
        .refreshable { await refresh() }
        .onDisappear { transfer?.cancel() }
        .onChange(of: directory.others.map(\.id)) {
            if destination == nil { recipient = nil }
        }
        .fileImporter(isPresented: $picking, allowedContentTypes: [.data]) { result in
            do {
                selection = try result.get()
                message = nil
            } catch { message = "Couldn’t open that file. Choose another file." }
        }
        .sheet(item: $export) { staged in
            SaveToFiles(staged: staged) { completed in
                export = nil
                if completed {
                    UltimaAlerts.shared.transfer("File saved.")
                    report(staged.file)
                }
            }
        }
    }

    private func refresh() async {
        guard transfer == nil, !loading else { return }
        loading = true
        defer { loading = false }
        do {
            let client = try await PairingClient().inbox(for: directory.local.id)
            let current = try await client.list()
            guard !Task.isCancelled else { return }
            files = current.filter { computer == nil || $0.senderDeviceId == computer?.id }
            message = nil
        } catch {
            if !Task.isCancelled { message = "Couldn’t refresh Inbox. Check your connection and try again." }
        }
    }

    private func endBackgroundTime() {
        guard backgroundTask != .invalid else { return }
        UIApplication.shared.endBackgroundTask(backgroundTask)
        backgroundTask = .invalid
    }

    private func run(_ title: String, work: @escaping @MainActor (InboxTransfer, @escaping InboxTransfer.Progress) async throws -> Void) {
        guard transfer == nil else { return }
        activity = title
        fraction = 0
        message = nil
        transfer = Task {
            backgroundTask = UIApplication.shared.beginBackgroundTask(withName: "File transfer") {
                transfer?.cancel()
                endBackgroundTime()
            }
            defer {
                endBackgroundTime()
                transfer = nil
            }
            do {
                let client = try await PairingClient().inbox(for: directory.local.id, verifiedRecipient: computer?.id)
                try await work(client) { value in fraction = value }
            } catch let error as TransferError {
                if !Task.isCancelled { UltimaAlerts.shared.transfer("File transfer needs attention.") }
                message = error.rawValue
            } catch {
                if !Task.isCancelled { UltimaAlerts.shared.transfer("File transfer needs attention.") }
                message = Task.isCancelled ? "Transfer cancelled." : "Transfer failed. Check the file and your connection."
            }
        }
    }

    private func upload(_ url: URL, to device: AccountDevice) {
        run("Sending \(url.lastPathComponent)") { client, progress in
            try await client.upload(url, to: device.id, progress: progress)
            UltimaAlerts.shared.transfer("File sent.")
            selection = nil
            message = "Sent \(url.lastPathComponent) to \(device.name)."
        }
    }

    private func download(_ file: InboxFile) {
        run("Downloading \(file.fileName)") { client, progress in
            let staged = try await client.download(file, progress: progress)
            try Task.checkCancellation()
            export = staged
        }
    }

    private func report(_ file: InboxFile) {
        saved.insert(file.id)
        message = "Saved \(file.fileName) to Files."
        Task {
            do {
                let client = try await PairingClient().inbox(for: directory.local.id)
                try await client.reportSaved(file)
            } catch {
                if transfer == nil { message = "Saved \(file.fileName). The saved receipt couldn’t reach the server." }
            }
        }
    }
}

private struct SaveToFiles: UIViewControllerRepresentable {
    let staged: StagedFile
    let finish: (Bool) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(finish: finish) }

    func makeUIViewController(context: Context) -> UIDocumentPickerViewController {
        let picker = UIDocumentPickerViewController(forExporting: [staged.url], asCopy: true)
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}

    final class Coordinator: NSObject, UIDocumentPickerDelegate {
        let finish: (Bool) -> Void
        init(finish: @escaping (Bool) -> Void) { self.finish = finish }
        func documentPickerWasCancelled(_ controller: UIDocumentPickerViewController) { finish(false) }
        func documentPicker(_ controller: UIDocumentPickerViewController, didPickDocumentsAt urls: [URL]) {
            finish(!urls.isEmpty)
        }
    }
}
