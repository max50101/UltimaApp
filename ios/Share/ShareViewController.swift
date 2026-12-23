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
        let content = ShareInboxView(context: extensionContext)
        let host = UIHostingController(rootView: content)
        addChild(host)
        host.view.frame = view.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(host.view)
        host.didMove(toParent: self)
    }
}

private struct ShareInboxView: View {
    let context: NSExtensionContext?
    @State private var file: SharedFile?
    @State private var text: String?
    @State private var draftID = UUID()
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
                if file != nil || text != nil {
                    Section {
                        if let file { Label(file.url.lastPathComponent, systemImage: "doc") }
                        if let text { Text(verbatim: text).lineLimit(8) }
                        Picker("Send to", selection: $recipient) {
                            Text("Choose device").tag(UUID?.none)
                            ForEach(devices) { device in
                                Text("\(device.name) · \(device.id.wireID.prefix(8))").tag(Optional(device.id))
                            }
                        }.disabled(sending != nil)
                            .onChange(of: recipient) { draftID = UUID(); message = nil }
                    } footer: {
                        Text(text == nil
                             ? "Up to 64 MiB. Your server can read Inbox files and stores them for up to 7 days."
                             : "Your server can read this text and stores it for up to 7 days.")
                    }
                } else if message == nil {
                    ProgressView("Preparing to share…")
                }
                if let message { Text(message) }
                if sending != nil {
                    if text != nil { ProgressView("Sending…") }
                    else { ProgressView(value: progress) }
                    Button("Cancel transfer") { sending?.cancel() }
                } else if (text != nil || file != nil), let directory,
                          let destination = devices.first(where: { $0.id == recipient }) {
                    Button("Send to \(destination.name)") { send(from: directory.local.id, to: destination.id) }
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
        let items = context?.inputItems as? [NSExtensionItem] ?? []
        let providers = items.flatMap { $0.attachments ?? [] }
        let selection = items.count == 1 ? items.first?.attributedContentText?.string : nil
        guard providers.count == 1 || (providers.isEmpty && selection != nil)
        else { message = "Share one selection, link or file at a time."; return }
        do {
            let client = PairingClient()
            guard let account = try await client.load() else { message = "Pair a computer in Ultima first."; return }
            directory = try await client.devices(for: account)
            guard !devices.isEmpty else { message = "Verify a computer in Ultima first."; return }
            try Task.checkCancellation()
            guard let provider = providers.first else {
                guard let selection, InboxMessage.canSend(selection) else { message = MessageError.invalid.rawValue; return }
                text = selection
                return
            }
            let types = provider.registeredContentTypes
            let suggested = provider.suggestedName
            let fileURL = types.contains { $0.conforms(to: .fileURL) }
            let webURL = types.contains { $0.conforms(to: .url) }
            let plainText = types.contains { $0.conforms(to: .plainText) }
            let hasFileName = !(suggested.map { ($0 as NSString).pathExtension } ?? "").isEmpty
            if !fileURL && (webURL || (plainText && !hasFileName)) {
                let value = try await sharedText(provider, webURL: webURL)
                try Task.checkCancellation()
                guard InboxMessage.canSend(value) else { message = MessageError.invalid.rawValue; return }
                text = value
                return
            }
            guard let type = types.first(where: { $0.conforms(to: .data) && !$0.conforms(to: .url) })
            else { message = "Choose text, a web link or a file from Files or Photos."; return }
            let staged: SharedFile = try await withCheckedThrowingContinuation { continuation in
                providerProgress = provider.loadFileRepresentation(forTypeIdentifier: type.identifier) { url, error in
                    guard let url else { continuation.resume(throwing: error ?? TransferError.unavailable); return }
                    continuation.resume(with: Result { try SharedFile(url, suggestedName: suggested) })
                }
            }
            try Task.checkCancellation()
            file = staged
        } catch let error as MessageError { message = error.rawValue }
        catch let error as TransferError { message = error.rawValue }
        catch { message = "Couldn’t load this item or verify your devices. Check Ultima and try again." }
    }

    private func sharedText(_ provider: NSItemProvider, webURL: Bool) async throws -> String {
        try await withCheckedThrowingContinuation { continuation in
            if webURL {
                providerProgress = provider.loadObject(ofClass: NSURL.self) { item, _ in
                    guard let url = item as? URL, ["https", "http"].contains(url.scheme?.lowercased() ?? ""),
                          url.host != nil else {
                        continuation.resume(throwing: MessageError.invalid)
                        return
                    }
                    continuation.resume(returning: url.absoluteString)
                }
            } else {
                providerProgress = provider.loadObject(ofClass: NSString.self) { item, _ in
                    guard let value = item as? String else {
                        continuation.resume(throwing: MessageError.invalid)
                        return
                    }
                    continuation.resume(returning: value)
                }
            }
        }
    }

    private func send(from local: UUID, to target: UUID) {
        guard sending == nil else { return }
        message = nil
        progress = 0
        sending = Task {
            defer { sending = nil }
            do {
                if let text {
                    let client = try await PairingClient().messages(for: local, verifiedRecipient: target)
                    _ = try await client.send(text, id: draftID, to: target)
                    self.text = nil
                } else if let file {
                    let client = try await PairingClient().inbox(for: local, verifiedRecipient: target)
                    try await client.upload(file.url, to: target) { progress = $0 }
                    self.file = nil
                } else { return }
                context?.completeRequest(returningItems: nil)
            } catch let error as MessageError {
                message = error.rawValue
            } catch let error as TransferError {
                message = error.rawValue
                if error == .uncertain { self.file = nil }
            } catch {
                if text != nil { message = "Delivery unconfirmed. Retry here to avoid sending twice." }
                else { message = Task.isCancelled ? "Upload cancelled." : "Couldn't send the file. Check your connection." }
            }
        }
    }
}
