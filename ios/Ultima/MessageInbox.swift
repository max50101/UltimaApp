import SwiftUI
import UniformTypeIdentifiers

struct MessageInbox: View {
    let directory: DeviceDirectory
    let computer: AccountDevice?

    @Environment(\.scenePhase) private var phase
    @State private var recipient: UUID?
    @State private var draft = ""
    @State private var draftID = UUID()
    @State private var messages: [InboxMessage] = []
    @State private var cursor: Int64 = 0
    @State private var pending: [UUID] = []
    @State private var loading = false
    @State private var sending = false
    @State private var notice: String?
    @State private var issue: String?
    @State private var copied: UUID?
    @State private var viewing: InboxMessage?
    @FocusState private var composing: Bool

    init(directory: DeviceDirectory, computer: AccountDevice? = nil) {
        self.directory = directory
        self.computer = computer
        _recipient = State(initialValue: computer?.id ?? (directory.others.count == 1 ? directory.others.first?.id : nil))
    }

    private var destination: AccountDevice? { directory.others.first { $0.id == recipient } }

    var body: some View {
        List {
            composer
            Section {
                if let issue { Text(issue).font(.callout).foregroundStyle(.secondary) }
                if loading && messages.isEmpty {
                    ProgressView("Checking Inbox…")
                } else if messages.isEmpty && issue == nil {
                    ContentUnavailableView("No messages yet", systemImage: "tray",
                        description: Text("Send text to this iPhone from Shared Inbox on another device."))
                }
                ForEach(messages) { item in
                    row(item)
                }
            } header: {
                Text("Received")
            }
        }
        .navigationTitle("Shared Inbox")
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .scrollDismissesKeyboard(.interactively)
        .toolbar {
            Button("Refresh", systemImage: "arrow.clockwise") { Task { await refresh() } }
                .disabled(loading)
        }
        .sheet(item: $viewing) { item in
            NavigationStack {
                ScrollView {
                    Text(verbatim: item.text).textSelection(.enabled)
                        .frame(maxWidth: .infinity, alignment: .leading).padding()
                }
                .navigationTitle(item.senderName)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { Button("Done") { viewing = nil } }
                .privacySensitive()
            }
        }
        .refreshable { await refresh() }
        .task(id: phase) {
            guard phase == .active else { return }
            while !Task.isCancelled {
                await refresh()
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
            }
        }
        .onChange(of: directory.others.map(\.id)) {
            if destination == nil { recipient = nil }
        }
        .onChange(of: recipient) { draftID = UUID(); notice = nil }
    }

    private var composer: some View {
        Section {
            if let computer {
                LabeledContent("Send to", value: computer.name)
            } else if directory.others.isEmpty {
                Text("Pair another device to send text.").foregroundStyle(.secondary)
            } else {
                Picker("Send to", selection: $recipient) {
                    Text("Choose device").tag(UUID?.none)
                    ForEach(directory.others) { device in
                        Text("\(device.name) · \(device.id.wireID.prefix(8))").tag(Optional(device.id))
                    }
                }
            }
            TextField("Type or paste text or a link", text: $draft, axis: .vertical)
                .lineLimit(3...8).focused($composing)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
                .accessibilityIdentifier("inboxTextDraft")
                .onChange(of: draft) {
                    draftID = UUID()
                    if !draft.isEmpty { notice = nil }
                }
            HStack {
                PasteButton(payloadType: String.self) { parts in
                    draft += parts.joined(separator: "\n")
                }.labelStyle(.iconOnly).accessibilityLabel("Paste text")
                Spacer()
                if draft.utf8.count > InboxMessage.limit {
                    Text("Over 16 KiB").font(.caption).foregroundStyle(.red)
                }
                if sending {
                    ProgressView()
                } else {
                    Button("Send", systemImage: "paperplane.fill") {
                        if let destination { send(to: destination) }
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(destination == nil || !InboxMessage.canSend(draft))
                    .accessibilityIdentifier("sendInboxText")
                }
            }
            if let notice { Text(notice).font(.callout) }
        } header: {
            Text("Send text")
        } footer: {
            Text("Up to 16 KiB. Your server can read messages and keeps them for up to 7 days.")
        }
        .disabled(sending)
    }

    private func row(_ item: InboxMessage) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(item.senderName).font(.subheadline.weight(.semibold))
                Spacer()
                Text(Date(timeIntervalSince1970: Double(item.createdAt) / 1000), format: .dateTime.month().day().hour().minute())
                    .font(.caption).foregroundStyle(.secondary)
            }
            if !item.text.isEmpty {
                Text(verbatim: item.text).textSelection(.enabled).lineLimit(6)
                HStack(spacing: 18) {
                    Button(copied == item.id ? "Copied" : "Copy", systemImage: copied == item.id ? "checkmark" : "doc.on.doc") {
                        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: item.text]], options: [.localOnly: true])
                        copied = item.id
                    }
                    ShareLink(item: item.text)
                    Spacer()
                    Button("View") { viewing = item }
                }.font(.subheadline).buttonStyle(.borderless)
            }
            if item.fileId != nil {
                NavigationLink("Attachment in Transfers") { FileInbox(directory: directory, computer: computer) }
            }
        }.padding(.vertical, 4)
    }

    private func send(to target: AccountDevice) {
        guard !sending else { return }
        sending = true
        composing = false
        notice = nil
        let text = draft, id = draftID
        Task {
            defer { sending = false }
            do {
                let client = try await PairingClient().messages(for: directory.local.id, verifiedRecipient: computer?.id)
                _ = try await client.send(text, id: id, to: target.id)
                if id == draftID { draft = "" }
                notice = "Sent to \(target.name)."
            } catch let error as MessageError { notice = error.rawValue }
            catch { notice = "Delivery unconfirmed. Keep the same text and recipient to retry." }
        }
    }

    private func refresh() async {
        guard !loading else { return }
        loading = true
        defer { loading = false }
        do {
            let client = try await PairingClient().messages(for: directory.local.id)
            let page = try await client.incoming(after: cursor)
            try Task.checkCancellation()
            let visible = page.filter { computer == nil || $0.senderDeviceId == computer?.id }
            let now = Int64(Date.now.timeIntervalSince1970 * 1000)
            messages.insert(contentsOf: visible.reversed(), at: 0)
            messages.removeAll { $0.expiresAt <= now }
            cursor = page.last?.sequence ?? cursor
            pending += visible.map(\.id)
            issue = nil
            try await client.acknowledge(pending)
            pending.removeAll()
        } catch {
            if !Task.isCancelled {
                issue = "Couldn’t refresh Inbox or confirm delivery. Pull down to retry."
            }
        }
    }
}
