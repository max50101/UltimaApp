import SwiftUI

struct NativeChatTarget: Identifiable {
    let id: String
    let project: String
    let host: String
    let title: String
}

private struct ChatSnapshot: Decodable {
    struct Message: Decodable {
        let role: String
        let text: String
        let images: Int
    }
    struct Approval: Decodable, Identifiable {
        let token: String
        var id: String { token }
        let kind: String
        let reason: String?
        let details: String
        let choices: [String]
    }
    let revision: String
    let active: String?
    let connected: Bool
    let status: String
    let error: String?
    let earlier: Bool
    let messages: [Message]
    let approvals: [Approval]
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
    @State private var failure: String?
    @State private var following = true

    private var enabled: Bool { !busy && failure == nil && view?.connected == true }
    private var polling: Bool { phase == .active && !gallery && failure == nil && !busy }

    var body: some View {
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
            .task(id: polling) {
                guard polling else { return }
                do {
                    while !Task.isCancelled {
                        let query = view.map { "state " + $0.revision } ?? "state"
                        let reply = try await stream.results(target.id, query)
                        try Task.checkCancellation()
                        if reply != "same" {
                            view = try JSONDecoder().decode(ChatSnapshot.self, from: Data(reply.utf8))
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

    private func transcript(_ state: ChatSnapshot) -> some View {
        ScrollViewReader { reader in
            ScrollView {
                LazyVStack(alignment: .leading, spacing: 18) {
                    if state.earlier { Text("Showing recent messages only").font(.caption).foregroundStyle(.secondary) }
                    if state.messages.isEmpty && !state.earlier {
                        Text("What should we work on?").font(.title2.bold()).padding(.top, 40)
                    }
                    ForEach(state.messages.indices, id: \.self) { index in
                        let item = state.messages[index]
                        let user = item.role == "USER"
                        VStack(alignment: .leading, spacing: 6) {
                            if !user { Text("Codex").font(.caption.bold()).foregroundStyle(Color.accentColor) }
                            Text(item.text).textSelection(.enabled)
                            if item.images > 0 { Text("Images · \(item.images)").font(.caption) }
                        }
                        .padding(user ? 12 : 0)
                        .background(user ? Color.accentColor.opacity(0.11) : Color.clear, in: RoundedRectangle(cornerRadius: 18))
                        .frame(maxWidth: .infinity, alignment: user ? .trailing : .leading)
                    }
                    ForEach(state.approvals) { request in approval(request) }
                    Color.clear.frame(height: 1).id("end")
                        .onAppear { following = true }
                        .onDisappear { following = false }
                }.padding(16)
            }
            .scrollDismissesKeyboard(.interactively)
            .onChange(of: state.revision, initial: true) {
                if following { reader.scrollTo("end", anchor: .bottom) }
            }
            .overlay(alignment: .bottomTrailing) {
                if !following {
                    Button("Latest", systemImage: "arrow.down") { reader.scrollTo("end", anchor: .bottom) }
                        .buttonStyle(.borderedProminent).padding()
                }
            }
        }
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

    private var composer: some View {
        VStack(spacing: 8) {
            TextField(view?.active == nil ? "Ask Codex…" : "Add instructions…", text: $draft, axis: .vertical)
                .lineLimit(1...6).padding(.horizontal, 6)
            HStack {
                Menu(model?.name ?? "Codex default") {
                    Button("Codex default") { model = nil; effort = nil }
                    ForEach(models) { option in
                        Button(option.name) { model = option; effort = option.defaultEffort }
                    }
                }.disabled(models.isEmpty || view?.active != nil).lineLimit(1)
                if let model, !model.efforts.isEmpty, view?.active == nil {
                    Menu(effort ?? "Reasoning") {
                        ForEach(model.efforts, id: \.self) { value in Button(value) { effort = value } }
                    }
                }
                Spacer()
                if busy { ProgressView() }
                if let turn = view?.active {
                    Button("Stop", systemImage: "stop.fill") { act(["op": "interrupt", "turn": turn]) }
                        .disabled(!enabled).labelStyle(.iconOnly)
                }
                Button(view?.active == nil ? "Send" : "Steer", systemImage: "arrow.up") {
                    var fields = ["text": draft, "op": "send"]
                    if let turn = view?.active {
                        fields["op"] = "steer"
                        fields["turn"] = turn
                    } else {
                        fields["model"] = model?.id
                        fields["effort"] = effort
                    }
                    act(fields)
                }
                .labelStyle(.iconOnly).buttonStyle(.borderedProminent).buttonBorderShape(.circle)
                .disabled(!enabled || (view?.active == nil && view?.status != "IDLE") ||
                          draft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || draft.utf16.count > 65536)
            }.font(.subheadline)
        }.padding(12).background(.thinMaterial, in: RoundedRectangle(cornerRadius: 22)).padding(12)
    }

    private func act(_ fields: [String: String]) {
        guard enabled else { return }
        busy = true
        Task {
            defer { busy = false }
            do {
                let bytes = try JSONEncoder().encode(fields)
                if bytes.count <= 960 {
                    guard try await stream.results(target.id, String(decoding: bytes, as: UTF8.self)) == "ok"
                    else { throw StartError.invalid }
                } else {
                    let id = UUID().uuidString.lowercased()
                    let encoded = bytes.base64EncodedData()
                    for offset in stride(from: 0, to: encoded.count, by: 880) {
                        let end = min(offset + 880, encoded.count)
                        let last = end == encoded.count
                        let part = String(decoding: encoded[offset..<end], as: UTF8.self)
                        let query = (last ? "last " : "part ") + "\(id) \(offset) " + part
                        guard try await stream.results(target.id, query) == (last ? "ok" : "next")
                        else { throw StartError.invalid }
                    }
                }
                if fields["text"] == draft { draft = "" }
                if fields["op"] == "close" { leave(.chats) }
            } catch {
                failure = "Could not confirm the action. Check the chat before retrying."
            }
        }
    }
}
