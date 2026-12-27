import SwiftUI
import PhotosUI
import UniformTypeIdentifiers

struct NativeChatTarget: Identifiable {
    let id: String
    let project: String
    let host: String
    let title: String
}

private extension ChatSnapshot.Message {
    var files: [PublishedResult] {
        (photos ?? pictures ?? []).compactMap { (try? PublishedResult.parse($0))?.first }
    }
}

private struct TranscriptRow: Identifiable {
    let id: String
    let item: ChatSnapshot.Message
}

private struct TranscriptGeometry: Equatable {
    let height: CGFloat
    let viewport: CGFloat
    let atEnd: Bool
}

private struct ChatModel: Decodable, Identifiable {
    let id: String
    let name: String
    let efforts: [String]
    let defaultEffort: String?
}

struct NativeChatView: View {
    let stream: TerminalStream
    let target: NativeChatTarget
    let leave: (ProjectQuery.Operation) -> Void
    @Environment(\.scenePhase) private var phase
    @State private var view: ChatSnapshot?
    @State private var models: [ChatModel] = []
    @State private var model: ChatModel?
    @State private var effort: String?
    @State private var draft = ""
    @State private var busy = false
    @State private var gallery = false
    @State private var ending = false
    @State private var stoppingTurn: String?
    @State private var failure: String?
    @State private var following = true
    @State private var scrolling = false
    @State private var images: [ChatAttachment] = []
    @State private var photo: PhotosPickerItem?
    @State private var choosingPhoto = false
    @State private var choosingFile = false
    @State private var reading = false
    @State private var issue: String?
    @State private var access: String?
    @State private var previous: [ChatSnapshot.Message] = []
    @State private var older: ChatSnapshot?
    @State private var loading = false
    @State private var progress = 0.0

    private var input: String { draft + images.map(\.prompt).joined() }
    private var currentModel: ChatModel? { model ?? models.first { $0.id == view?.model } }
    private var permission: String {
        switch access ?? view?.sandbox {
        case "readOnly": return "Read only"
        case "workspaceWrite": return "Workspace write"
        case "dangerFullAccess": return "Full access"
        default: return "Permissions"
        }
    }

    private func attach(_ load: @escaping @Sendable () async throws -> ChatAttachment) {
        guard images.count < 4, !reading else { return }
        reading = true
        issue = nil
        Task {
            defer { reading = false; photo = nil }
            do {
                let item = try await Task.detached(priority: .userInitiated, operation: load).value
                if item.image != nil && view?.imageInput != true {
                    issue = "Update Ultima on the computer to send images."
                } else { images.append(item) }
            } catch { issue = "Choose a photo up to 24 MB, a short text file or a PDF with selectable text." }
        }
    }

    private var enabled: Bool { !busy && failure == nil && view?.connected == true }
    private var polling: Bool { phase == .active && !gallery && failure == nil && !busy }

    var body: some View {
        chatBody
            .photosPicker(isPresented: $choosingPhoto, selection: $photo, matching: .images)
            .onChange(of: photo) { _, value in
                guard let value else { return }
                attach {
                    guard let data = try await value.loadTransferable(type: Data.self) else { throw StartError.invalid }
                    return try ChatAttachment.picture(data)
                }
            }
            .fileImporter(isPresented: $choosingFile, allowedContentTypes: [.image, .text, .json, .pdf, .sourceCode]) { result in
                if case .success(let url) = result { attach { try ChatAttachment.file(url) } }
            }
    }

    private var chatBody: some View {
        NavigationStack {
            VStack(spacing: 0) {
                if let error = failure ?? view?.error {
                    Text(error).font(.footnote).foregroundStyle(.red).padding(8)
                    if failure != nil { Button("Reconnect") { failure = nil } }
                }
                if let view {
                    transcript(view)
                } else if failure == nil {
                    Spacer()
                    ProgressView("Opening chat…")
                }
                if view == nil { Spacer() }
                if let activity = view?.activity, view?.active != nil {
                    HStack { ProgressView().controlSize(.small); Text(activity); Spacer() }
                        .font(.footnote).foregroundStyle(.secondary).padding(.horizontal)
                }
                composer
            }
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Projects", systemImage: "chevron.left") { leave(.chats) }.disabled(busy)
                }
                ToolbarItem(placement: .principal) {
                    VStack {
                        Text(target.title).font(.headline).lineLimit(1)
                        Text(target.host + " · " + (view?.status.lowercased().replacingOccurrences(of: "_", with: " ") ?? "connecting"))
                            .font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                    }
                }
                ToolbarItemGroup(placement: .primaryAction) {
                    Button("Results", systemImage: "folder") { gallery = true }.disabled(busy)
                    Menu {
                        Button("Project results", systemImage: "folder") { leave(.results) }
                        Button("Open terminal", systemImage: "terminal") { leave(.shell) }
                        Button("End session", systemImage: "stop.circle", role: .destructive) { ending = true }
                            .disabled(!enabled)
                    } label: { Image(systemName: "ellipsis.circle") }.disabled(busy)
                }
            }
            .interactiveDismissDisabled()
            .sheet(isPresented: $gallery) { ResultsGallery(stream: stream, scope: target.id) }
            .confirmationDialog("Stop Codex on \(target.host) for all viewers?", isPresented: $ending, titleVisibility: .visible) {
                Button("End session", role: .destructive) { act(["op": "close"]) }
            }
            .confirmationDialog("Stop this task and clear the queue?", isPresented: Binding(
                get: { stoppingTurn != nil }, set: { if !$0 { stoppingTurn = nil } }
            ), titleVisibility: .visible, presenting: stoppingTurn) { turn in
                Button("Stop and clear queue", role: .destructive) { act(["op": "interrupt", "turn": turn]) }
            }
            .task(id: polling) {
                guard polling else { return }
                do {
                    while !Task.isCancelled {
                        let query = view.map { "state " + $0.revision } ?? "state"
                        let reply = try await stream.results(target.id, query)
                        try Task.checkCancellation()
                        if reply != "same" {
                            view = try ChatSnapshot.decode(reply, previous: view)
                        }
                        try await Task.sleep(for: .milliseconds(view?.active == nil ? 2500 : 850))
                    }
                } catch {
                    if !Task.isCancelled { failure = "Chat unavailable. Reopen from Projects if access expired." }
                }
            }
            .task {
                if let reply = try? await stream.results(target.id, "models") {
                    models = (try? JSONDecoder().decode([ChatModel].self, from: Data(reply.utf8))) ?? []
                }
            }
        }
    }

    private func loadEarlier(_ state: ChatSnapshot, reader: ScrollViewProxy) async {
        guard let cursor = (older ?? state).history, !loading else { return }
        loading = true
        following = false
        defer { loading = false }
        do {
            let raw = try await stream.results(target.id, "history " + cursor)
            let page = try ChatSnapshot.decode(raw)
            let anchor = (previous.first ?? state.messages.first)?.id
            let seen = Set((previous + state.messages).compactMap(\.id))
            previous = page.messages.filter { !seen.contains($0.id ?? "") } + previous
            older = page
            if let anchor {
                await Task.yield()
                reader.scrollTo(anchor, anchor: .top)
            }
        } catch { if !Task.isCancelled { issue = "Couldn't load history. Tap Earlier messages to retry." } }
    }

    private func transcript(_ state: ChatSnapshot) -> some View {
        let recent = Set(state.messages.compactMap(\.id))
        let messages = previous.filter { !recent.contains($0.id ?? "") } + state.messages
        let rows = messages.enumerated().map { index, item in
            TranscriptRow(id: item.id ?? "message-\(index)", item: item)
        }
        return ScrollViewReader { reader in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 18) {
                    if (older ?? state).history != nil {
                        Button(loading ? "Loading…" : "Earlier messages", systemImage: "arrow.up") {
                            Task { await loadEarlier(state, reader: reader) }
                        }.font(.footnote).disabled(loading)
                    } else if (older ?? state).earlier { Text("Recent messages only").font(.caption) }
                    if messages.isEmpty && !state.earlier {
                        Label("What should we work on?", systemImage: "chevron.left.forwardslash.chevron.right")
                            .font(.title2.bold()).padding(.top, 40)
                    }
                    ForEach(rows) { row in message(row.item) }
                    ForEach(state.approvals) { request in approval(request) }
                    Color.clear.frame(height: 1).id("end")
                }.padding(16)
            }
            .defaultScrollAnchor(.bottom, for: .initialOffset)
            .scrollDismissesKeyboard(.interactively)
            .onScrollPhaseChange { _, phase in
                scrolling = phase == .tracking || phase == .interacting || phase == .decelerating
            }
            .onScrollGeometryChange(for: TranscriptGeometry.self) { geometry in
                TranscriptGeometry(height: geometry.contentSize.height, viewport: geometry.containerSize.height,
                                   atEnd: geometry.contentSize.height - geometry.visibleRect.maxY <= 48)
            } action: { old, new in
                guard !loading else { return }
                if scrolling {
                    following = new.atEnd
                } else if following && (old.height != new.height || old.viewport != new.viewport) {
                    reader.scrollTo("end", anchor: .bottom)
                }
            }
            .overlay(alignment: .bottomTrailing) {
                if !following {
                    Button("Latest", systemImage: "arrow.down") {
                        following = true
                        reader.scrollTo("end", anchor: .bottom)
                    }
                        .labelStyle(.iconOnly).buttonStyle(.borderedProminent).buttonBorderShape(.circle).padding()
                }
            }
        }
    }

    private func message(_ item: ChatSnapshot.Message) -> some View {
        let user = item.role == "USER"
        let files = item.files
        return VStack(alignment: .leading, spacing: 8) {
            if !user {
                HStack {
                    Image(systemName: "chevron.left.forwardslash.chevron.right")
                        .foregroundStyle(.background).padding(6).background(.primary, in: .rect(cornerRadius: 8))
                    Text("Codex").fontWeight(.semibold)
                    if let time = item.at { Text(Date(timeIntervalSince1970: time), style: .time).foregroundStyle(.secondary) }
                    Spacer()
                    Button("Copy", systemImage: "doc.on.doc") { UIPasteboard.general.string = item.text }.labelStyle(.iconOnly)
                }.font(.caption)
            }
            if !item.text.isEmpty {
                if user { Text(verbatim: item.text).textSelection(.enabled) }
                else { ChatMarkdown(source: item.text) { gallery = true }.equatable() }
            }
            ForEach(files) { file in ChatPicture(stream: stream, scope: target.id, file: file, sent: user) }
            if item.images > files.count { Label("Images · \(item.images)", systemImage: "photo").font(.caption) }
        }
        .padding(user ? 12 : 0)
        .background(user ? Color.accentColor.opacity(0.11) : Color.clear, in: RoundedRectangle(cornerRadius: 18))
        .frame(maxWidth: .infinity, alignment: user ? .trailing : .leading)
    }

    private func approval(_ request: ChatSnapshot.Approval) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label("Approval required", systemImage: "lock.shield").font(.headline)
            Text(request.kind.lowercased().replacingOccurrences(of: "_", with: " ")).font(.caption)
            if let reason = request.reason { Text(reason) }
            Text(request.details).font(.system(.footnote, design: .monospaced)).textSelection(.enabled)
            ForEach(request.choices, id: \.self) { choice in
                let titles = ["ONCE": "Allow once", "TURN": "Allow for turn", "SESSION": "Allow for session", "DECLINE": "Decline"]
                if let title = titles[choice] {
                    Button { act(["op": "decide", "token": request.token, "decision": choice]) } label: {
                        Text(title).frame(maxWidth: .infinity)
                    }.buttonStyle(.bordered).disabled(!enabled)
                }
            }
        }.padding().background(.thinMaterial, in: RoundedRectangle(cornerRadius: 18))
    }

    private var attachments: some View {
        ScrollView(.horizontal) {
            HStack(spacing: 10) {
                ForEach(images) { item in
                    HStack {
                        if let data = item.image, let image = UIImage(data: data) {
                            Image(uiImage: image).resizable().scaledToFit().frame(width: 76, height: 60)
                        } else {
                            VStack(alignment: .leading) {
                                Text(item.name).lineLimit(1)
                                Text("Sent as text").font(.caption2).foregroundStyle(.secondary)
                            }.frame(maxWidth: 140)
                        }
                        Button("Remove", systemImage: "xmark.circle.fill") { images.removeAll { $0.id == item.id } }
                            .labelStyle(.iconOnly)
                    }.padding(6).background(.thinMaterial, in: .rect(cornerRadius: 12))
                }
            }
        }
    }

    private var insert: some View {
        Menu {
            Button("Photo library", systemImage: "photo") { choosingPhoto = true }
            Button("Files", systemImage: "folder") { choosingFile = true }
            Button("Paste image", systemImage: "doc.on.clipboard") {
                guard let data = UIPasteboard.general.image?.pngData() else { issue = "Copy an image first."; return }
                attach { try ChatAttachment.picture(data) }
            }
        } label: { Image(systemName: "plus").frame(width: 34, height: 34).background(.thinMaterial, in: Circle()) }
        .accessibilityLabel("Add attachment").disabled(busy || reading || images.count >= 4)
    }

    private var accessRow: some View {
        HStack {
            Menu {
                Button("Keep current permissions") { access = nil }
                Button("Read only") { access = "readOnly" }
                Button("Workspace write · On request") { access = "workspaceWrite" }
            } label: {
                Label((access == nil ? "" : "Next message · ") + permission, systemImage: "checkmark.shield")
            }.disabled(!enabled || view?.accessPicker != true || view?.active != nil)
            Spacer()
            if let tokens = view?.tokens, let limit = view?.contextWindow, limit > 0 {
                Text("Context \(Int(100 * Double(tokens) / Double(limit)))%").foregroundStyle(.secondary)
            }
        }.font(.caption).padding(.horizontal, 4)
    }

    private var canSubmit: Bool {
        enabled && (view?.active != nil || view?.status == "IDLE") && !reading &&
            (!images.isEmpty || !draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty) &&
            input.utf16.count <= 65536
    }

    @ViewBuilder private var queueMenu: some View {
        if let queued = view?.queued, !queued.isEmpty {
            Menu {
                ForEach(queued) { item in
                    let preview = item.text.isEmpty ? "Images · \(item.images)" : item.text
                    Button("Remove · \(preview)", systemImage: "trash", role: .destructive) {
                        act(["op": "unqueue", "id": item.id])
                    }.disabled(!enabled)
                }
            } label: {
                HStack {
                    Label("Queued · \(queued.count)", systemImage: "list.bullet")
                    Text(queued[0].text).lineLimit(1).foregroundStyle(.secondary)
                    Spacer()
                    Image(systemName: "chevron.down")
                }.font(.caption).padding(.horizontal, 6)
            }
        }
    }

    private var composer: some View {
        VStack(spacing: 8) {
            if let issue {
                Button { self.issue = nil } label: { Text(issue).font(.footnote).foregroundStyle(.red) }
            }
            if reading { ProgressView() }
            if busy && progress > 0 { ProgressView(value: progress) }
            queueMenu
            if !images.isEmpty { attachments.disabled(busy) }
            if input.utf16.count > 65536 { Text("Message and files are too long").font(.footnote).foregroundStyle(.red) }
            TextField(view?.active == nil ? "Ask Codex…" : "Add instructions…", text: $draft, axis: .vertical)
                .lineLimit(1...6).padding(.horizontal, 6)
            HStack {
                insert
                Menu(currentModel?.name ?? view?.model ?? "Codex default") {
                    Button("Codex default") { model = nil; effort = nil }
                    ForEach(models) { option in
                        Button(option.name) { model = option; effort = option.defaultEffort }
                    }
                }.disabled(models.isEmpty || view?.active != nil).lineLimit(1)
                if let model = currentModel, !model.efforts.isEmpty, view?.active == nil {
                    Menu(effort ?? view?.effort ?? "Reasoning") {
                        ForEach(model.efforts, id: \.self) { value in Button(value) { self.model = model; effort = value } }
                    }
                }
                Spacer()
                if busy { ProgressView() }
                if let turn = view?.active {
                    if let limit = view?.queueLimit, limit > 0 {
                        Button("Queue") {
                            act(["op": "queue", "turn": turn, "text": input], attachments: images)
                        }
                        .keyboardShortcut(.tab, modifiers: [])
                        .accessibilityHint("Send as a new task after Codex finishes")
                        .disabled(!canSubmit || (view?.queued?.count ?? 0) >= limit)
                    }
                    Button("Stop", systemImage: "stop.fill") {
                        if view?.queued?.isEmpty == false { stoppingTurn = turn }
                        else { act(["op": "interrupt", "turn": turn]) }
                    }
                        .disabled(!enabled).labelStyle(.iconOnly)
                }
                Button(view?.active == nil ? "Send" : "Steer", systemImage: "arrow.up") {
                    var fields = ["text": input, "op": "send"]
                    if let turn = view?.active {
                        fields["op"] = "steer"
                        fields["turn"] = turn
                    } else {
                        fields["model"] = model?.id
                        fields["effort"] = effort
                        fields["access"] = access
                    }
                    act(fields, attachments: images)
                }
                .labelStyle(.iconOnly).buttonStyle(.borderedProminent).buttonBorderShape(.circle)
                .disabled(!canSubmit)
            }.font(.subheadline)
            accessRow
        }.padding(12).background(Color(uiColor: .secondarySystemGroupedBackground), in: .rect(cornerRadius: 22))
            .overlay(RoundedRectangle(cornerRadius: 22).stroke(Color.secondary.opacity(0.2)))
            .shadow(color: .black.opacity(0.07), radius: 8, y: 3).padding(12)
    }

    private func act(_ fields: [String: String], attachments: [ChatAttachment] = []) {
        guard enabled else { return }
        let original = draft
        busy = true
        Task {
            defer { busy = false; progress = 0 }
            do {
                var values: [String: Any] = fields
                let photos = attachments.compactMap { $0.image?.base64EncodedString() }
                if !photos.isEmpty { values["images"] = photos }
                let bytes = try JSONSerialization.data(withJSONObject: values, options: [.withoutEscapingSlashes])
                let queueAction = fields["op"] == "queue" || fields["op"] == "unqueue"
                if bytes.count <= 960 && !queueAction {
                    guard try await stream.results(target.id, String(decoding: bytes, as: UTF8.self)) == "ok"
                    else { throw StartError.invalid }
                } else {
                    let id = UUID().uuidString.lowercased()
                    let encoded = bytes.base64EncodedData()
                    let size = view?.imageInput == true ? 240000 : 880
                    for offset in stride(from: 0, to: encoded.count, by: size) {
                        progress = Double(offset) / Double(encoded.count)
                        let end = min(offset + size, encoded.count)
                        let last = end == encoded.count
                        let part = String(decoding: encoded[offset..<end], as: UTF8.self)
                        let query = (last ? "last " : "part ") + "\(id) \(offset) " + part
                        do {
                            guard try await stream.results(target.id, query) == (last ? "ok" : "next")
                            else { throw StartError.invalid }
                        } catch {
                            // Never replay the executable fragment when only the acknowledgement was lost.
                            guard last, queueAction, try await stream.results(target.id, "receipt " + id) == "ok"
                            else { throw error }
                        }
                    }
                }
                if fields["text"] != nil {
                    if original == draft { draft = "" }
                    images.removeAll()
                    if fields["op"] == "send" { access = nil }
                }
                if fields["op"] == "close" { leave(.chats) }
            } catch {
                failure = "Could not confirm the action. Check the chat before retrying."
            }
        }
    }
}
