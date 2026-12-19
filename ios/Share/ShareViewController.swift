import SwiftUI
import UniformTypeIdentifiers

// Item-provider URLs expire as soon as the callback returns.
private final class SharedFile: Sendable {
    let url: URL

    init(_ source: URL, suggestedName: String?) throws {
        let values = try source.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey, .fileSizeKey])
        guard values.isRegularFile == true, values.isSymbolicLink != true else { throw TransferError.name }
        guard let size = values.fileSize, size <= InboxFile.maxBytes else { throw TransferError.size }
        var name = suggestedName ?? source.lastPathComponent
        if (name as NSString).pathExtension.isEmpty, !source.pathExtension.isEmpty { name += "." + source.pathExtension }
        guard InboxFile.safeName(name) else { throw TransferError.name }
        let folder = FileManager.default.temporaryDirectory.appending(component: UUID().wireID)
        url = folder.appending(component: name)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
        do {
            try FileManager.default.copyItem(at: source, to: url)
            try FileManager.default.setAttributes([.protectionKey: FileProtectionType.complete], ofItemAtPath: url.path)
        } catch {
            try? FileManager.default.removeItem(at: folder)
            throw error
        }
    }

    deinit { try? FileManager.default.removeItem(at: url.deletingLastPathComponent()) }
}

final class ShareViewController: UIViewController {
    override func viewDidLoad() {
        super.viewDidLoad()
        let content = ShareFileView(context: extensionContext)
        let host = UIHostingController(rootView: content)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

private struct ShareFileView: View {
    let context: NSExtensionContext?
    @State private var file: SharedFile?
    @State private var directory: DeviceDirectory?
    @State private var recipient: UUID?
    @State private var message: String?
    @State private var progress = 0.0
    @State private var sending: Task<Void, Never>?
    @State private var providerProgress: Progress?

    private var devices: [AccountDevice] {
        guard let directory else { return [] }
        return directory.others.filter { directory.verifiedIDs.contains($0.id) }
    }

    var body: some View {
        NavigationStack {
            Form {
                if let file {
                    Section {
                        Label(file.url.lastPathComponent, systemImage: "doc")
                        Picker("Send to", selection: $recipient) {
                            Text("Choose computer").tag(UUID?.none)
                            ForEach(devices) { device in
                                Text("\(device.name) · \(device.id.wireID.prefix(8))").tag(Optional(device.id))
                            }
                        }.disabled(sending != nil)
                    } footer: {
                        Text("Up to 64 MiB. Your server can read Inbox files and stores them for up to 7 days.")
                    }
                } else if message == nil {
                    ProgressView("Preparing file…")
                }
                if let message { Text(message) }
                if sending != nil {
                    ProgressView(value: progress)
                    Button("Cancel upload") { sending?.cancel() }
                } else if let file, let directory, let destination = devices.first(where: { $0.id == recipient }) {
                    Button("Send to \(destination.name)") { send(file, from: directory.local.id, to: destination.id) }
                }
            }
            .privacySensitive()
            .navigationTitle("Send with Ultima")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") {
                        providerProgress?.cancel()
                        file = nil
                        context?.cancelRequest(withError: CocoaError(.userCancelled))
                    }.disabled(sending != nil)
                }
            }
        }
        .task { await prepare() }
        .onDisappear { sending?.cancel(); providerProgress?.cancel() }
    }

    private func prepare() async {
        let providers = (context?.inputItems as? [NSExtensionItem])?.flatMap { $0.attachments ?? [] } ?? []
        guard providers.count == 1, let provider = providers.first,
              let type = provider.registeredContentTypes.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) })
        else { message = "Choose one file from Files or Photos."; return }
        do {
            let client = PairingClient()
            guard let account = try await client.load() else { message = "Pair a computer in Ultima first."; return }
            directory = try await client.devices(for: account)
            guard !devices.isEmpty else { message = "Verify a computer in Ultima first."; return }
            try Task.checkCancellation()
            let suggested = provider.suggestedName
            let staged: SharedFile = try await withCheckedThrowingContinuation { continuation in
                providerProgress = provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, error in
                    guard let url else { continuation.resume(throwing: error ?? TransferError.unavailable); return }
                    continuation.resume(with: Result { try SharedFile(url, suggestedName: suggested) })
                }
            }
            try Task.checkCancellation()
            file = staged
        } catch let error as TransferError { message = error.rawValue }
        catch { message = "Couldn’t load the file or verify your devices. Check Ultima and try again." }
    }

    private func send(_ file: SharedFile, from local: UUID, to target: UUID) {
        guard sending == nil else { return }
        message = nil
        progress = 0
        sending = Task {
            defer { sending = nil }
            do {
                let client = try await PairingClient().inbox(for: local, verifiedRecipient: target)
                try await client.upload(file.url, to: target) { progress = $0 }
                self.file = nil
                context?.completeRequest(returningItems: nil)
            } catch let error as TransferError {
                message = error.rawValue
                if error == .uncertain { self.file = nil }
            } catch {
                message = Task.isCancelled ? "Upload cancelled." : "Couldn't send the file. Check your connection."
            }
        }
    }
}
