import SwiftUI

struct ProjectsPanel: View {
    let host: AccountDevice
    let grant: TerminalStartGrant?
    let projects: ProjectResults
    let chats: ProjectResults
    let sources: [SharedTerminal]
    let busy: Bool
    let message: String?
    let perform: (ProjectQuery, String) -> Void
    let openSession: (SharedTerminal) -> Void
    let done: () -> Void
    @Environment(Workspace.self) private var workspace
    @State private var selected: ProjectItem?
    @State private var picker = false
    @State private var runningOnly = false
    @State private var alphabetical = false
    @State private var search = ""
    @State private var chatSearch = ""
    @State private var adding = false
    @State private var folder = ""
    @State private var secret = ""
    @State private var resume: ProjectItem?

    private var allowed: Bool {
        guard let grant, !busy else { return false }
        return !grant.password || (!secret.isEmpty && secret.utf16.count <= 256)
    }

    private var visits: [ProjectVisit] { workspace.projectVisits[host.id] ?? [] }
    private func live(_ project: ProjectItem) -> [ProjectVisit] {
        visits.filter { $0.project == project.id && $0.terminal(on: host.id, in: sources) != nil }
    }

    private func send(_ op: ProjectQuery.Operation, _ argument: String = "", project: ProjectItem? = nil) {
        guard allowed else { return }
        perform(ProjectQuery(op, project?.id ?? selected?.id ?? ProjectQuery.root, argument: argument), secret)
        secret = ""
    }

    private func back() {
        if picker {
            picker = false
            chatSearch = ""
            runningOnly = false
        } else if selected != nil {
            selected = nil
        } else { done() }
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    Button(picker ? selected?.title ?? "Project" : selected == nil ? "Remote" : "Projects",
                           systemImage: "chevron.left", action: back).lineLimit(1)
                    Spacer()
                    if selected == nil {
                        Button("Add project", systemImage: "plus") {
                            folder = ""
                            adding = true
                        }.labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44).disabled(grant == nil)
                    } else if picker {
                        Button("New chat", systemImage: "plus") { send(.new) }.disabled(!allowed)
                    } else {
                        Menu {
                            Button("Continue latest", systemImage: "play") { send(.latest) }
                            Button("Refresh chats", systemImage: "arrow.clockwise") { send(.chats) }
                        } label: {
                            Image(systemName: "ellipsis").frame(width: 44, height: 44)
                        }.accessibilityLabel("Project actions").disabled(!allowed)
                    }
                }.disabled(busy).tint(.brand)
                if grant == nil {
                    Text("Remote starts are unavailable. Check sharing, typing and remote starts on the computer.")
                        .font(.footnote).foregroundStyle(.secondary)
                } else if grant?.password == true {
                    SecureField("Remote start password", text: $secret)
                        .autocorrectionDisabled().textInputAutocapitalization(.never).textFieldStyle(.roundedBorder)
                }
                if busy { ProgressView("Waiting for the computer…") }
                if let message { Text(message).font(.footnote).foregroundStyle(.secondary) }
                if let selected {
                    if picker { chatPicker(selected) } else { detail(selected) }
                } else { catalog }
            }
            .padding(.horizontal, 18).padding(.bottom, 30)
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .scrollDismissesKeyboard(.interactively)
        .privacySensitive()
        .sheet(isPresented: $adding) { addSheet }
        .confirmationDialog("Resume this conversation?", isPresented: Binding(
            get: { resume != nil }, set: { if !$0 { resume = nil } }
        ), titleVisibility: .visible, presenting: resume) { item in
            Button("Resume in Terminal") { send(.resume, item.id) }
            Button("Cancel", role: .cancel) {}
        } message: { item in Text("\(item.title) on \(host.name)") }
        .task(id: grant?.id) {
            secret = ""
            if grant?.password == false && selected == nil { send(.list) }
        }
    }

    private func searchBox(_ hint: String, _ query: Binding<String>) -> some View {
        HStack {
            Image(systemName: "magnifyingglass").foregroundStyle(.secondary)
            TextField(hint, text: query).textInputAutocapitalization(.never).autocorrectionDisabled()
            if !query.wrappedValue.isEmpty {
                Button("Clear", systemImage: "xmark.circle.fill") { query.wrappedValue = "" }
                    .labelStyle(.iconOnly).frame(width: 44, height: 44)
            }
        }
        .padding(.horizontal, 12).frame(minHeight: 44)
        .background(Color(uiColor: .tertiarySystemFill), in: .rect(cornerRadius: 14))
    }

    private var visibleProjects: [ProjectItem] {
        let rows = projects.loaded ? projects.rows : workspace.projectNames[host.id] ?? []
        return rows.filter {
            search.isEmpty || [$0.title, $0.detail, host.name].joined(separator: " ").localizedCaseInsensitiveContains(search)
        }.sorted { first, second in
            if !alphabetical {
                let left = visits.firstIndex { $0.project == first.id } ?? Int.max
                let right = visits.firstIndex { $0.project == second.id } ?? Int.max
                if left != right { return left < right }
            }
            return first.title.localizedStandardCompare(second.title) == .orderedAscending
        }
    }

    @ViewBuilder private var catalog: some View {
        Text("Projects").font(.largeTitle.bold())
        searchBox("Search projects", $search)
        HStack {
            Text(alphabetical ? "By name" : "Recent").font(.title2.bold())
            Spacer()
            Button("Refresh projects", systemImage: "arrow.clockwise") { send(.list) }
                .labelStyle(.iconOnly).frame(width: 44, height: 44).disabled(!allowed)
            Menu {
                Button("Recently opened") { alphabetical = false }
                Button("Name") { alphabetical = true }
            } label: { Label("Sort", systemImage: "line.3.horizontal.decrease") }
        }.tint(.brand)
        if visibleProjects.isEmpty && !busy {
            Text(search.isEmpty ? (projects.loaded ? "Register a folder with + or run ultima initialize project in a terminal." :
                "Connect and refresh to load projects.") : "No matching projects.").foregroundStyle(.secondary)
        }
        ForEach(visibleProjects) { item in
            VStack(alignment: .leading, spacing: 12) {
                Button {
                    selected = item
                    if grant?.password == false { send(.chats, project: item) }
                } label: {
                    VStack(alignment: .leading, spacing: 12) {
                        identity(item, compact: true)
                        HStack {
                            Label(item.detail, systemImage: "arrow.triangle.branch").lineLimit(1)
                            Spacer()
                            if let visit = visits.first(where: { $0.project == item.id }) {
                                Text(visit.date, style: .relative)
                            }
                        }.font(.footnote).foregroundStyle(.secondary)
                    }.contentShape(Rectangle())
                }.buttonStyle(.plain).disabled(busy)
                if item.id == visibleProjects.first?.id {
                    shortcuts(item, quick: true)
                }
            }.projectCard()
        }
        if projects.more {
            Button("More projects") { send(.list, String(projects.rows.count)) }.disabled(!allowed)
        }
    }

    private func identity(_ item: ProjectItem, compact: Bool) -> some View {
        HStack(spacing: 12) {
            Image(systemName: "folder.fill").font(.system(size: 44)).foregroundStyle(Color.blue.gradient)
                .overlay { Image(systemName: "chevron.left.forwardslash.chevron.right")
                    .font(.caption.bold()).foregroundStyle(.white).offset(y: 3) }
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 3) {
                Text(item.title).font(compact ? .headline : .title2.bold()).lineLimit(2)
                Text(compact ? host.name : "\(host.name) · \(item.detail)").font(.subheadline).foregroundStyle(.secondary)
            }
            Spacer(minLength: 0)
            if grant != nil { Label("Online", systemImage: "circle.fill").font(.caption.bold()).foregroundStyle(.green) }
            else { Text("Unavailable").font(.caption).foregroundStyle(.secondary) }
            if compact { Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary) }
        }
    }

    private func shortcuts(_ item: ProjectItem, quick: Bool) -> some View {
        let active = live(item).first(where: { !$0.shell })?.terminal(on: host.id, in: sources)
        return HStack {
            Button {
                if quick, let active { openSession(active) }
                else { send(quick ? .latest : .new, project: item) }
            } label: {
                Label(quick ? "Continue" : "New chat", systemImage: quick ? "play" : "plus")
                    .frame(maxWidth: .infinity, minHeight: 34)
            }.buttonStyle(.borderedProminent).tint(Color(red: 0.1, green: 0.33, blue: 0.84))
                .disabled(busy || (!allowed && !(quick && active != nil)))
            Button { send(.shell, project: item) } label: {
                Label("Terminal", systemImage: "terminal").frame(maxWidth: .infinity, minHeight: 34)
            }.buttonStyle(.bordered).tint(.brand).disabled(!allowed)
        }.font(.subheadline.bold())
    }

    @ViewBuilder private func detail(_ item: ProjectItem) -> some View {
        let sessions = live(item)
        identity(item, compact: false)
        shortcuts(item, quick: false)
        if !sessions.isEmpty {
            Text("Active sessions").font(.title3.bold())
            ForEach(sessions) { visit in
                Button {
                    if let terminal = visit.terminal(on: host.id, in: sources) { openSession(terminal) }
                } label: {
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            Label(visit.shell ? "Shell" : "Codex", systemImage: "terminal").foregroundStyle(.mint)
                            Spacer()
                            Image(systemName: "arrow.up.right")
                        }
                        Text(visit.title).font(.title3.bold())
                        Text("› Open live session").font(.footnote.monospaced())
                    }
                    .padding().foregroundStyle(.white)
                    .background(LinearGradient(colors: [Color(red: 0.06, green: 0.12, blue: 0.22),
                                                       Color(red: 0.16, green: 0.29, blue: 0.51)],
                                               startPoint: .bottomLeading, endPoint: .topTrailing),
                                in: .rect(cornerRadius: 20))
                }.buttonStyle(.plain).disabled(busy)
            }
        }
        HStack {
            Text("Saved chats").font(.title3.bold())
            Spacer()
            Button("See all") { picker = true }.disabled(busy)
        }
        if chats.loaded && chats.scope == item.id {
            let saved = chats.rows.filter { row in !sessions.contains { $0.chat == row.id } }
            chatRows(Array(saved.prefix(3)), item)
            if saved.isEmpty { Text("No other saved chats loaded.").foregroundStyle(.secondary) }
        } else if !busy {
            Button("Load Codex chats") { send(.chats) }.disabled(!allowed)
        }
        Text("Only chats saved in this project folder appear here.").font(.footnote).foregroundStyle(.secondary)
    }

    @ViewBuilder private func chatPicker(_ item: ProjectItem) -> some View {
        Text("Codex chats").font(.largeTitle.bold())
        searchBox("Search chat titles", $chatSearch)
        Picker("Chat status", selection: $runningOnly) {
            Text("All").tag(false)
            Text("Running").tag(true)
        }.pickerStyle(.segmented)
        let active = live(item)
        let rows = chats.rows.filter { row in
            chats.scope == item.id && (!runningOnly || active.contains { $0.chat == row.id }) &&
                (chatSearch.isEmpty || row.title.localizedCaseInsensitiveContains(chatSearch))
        }
        if !chats.loaded || chats.scope != item.id {
            Button("Load chats") { send(.chats) }.disabled(!allowed)
        } else {
            if rows.isEmpty { Text("No matching chats.").foregroundStyle(.secondary) }
            ForEach(["Today", "Yesterday", "Earlier"], id: \.self) { label in
                let group = rows.filter { $0.dayGroup == label }
                if !group.isEmpty {
                    Text(label).font(.headline)
                    chatRows(group, item)
                }
            }
            if chats.more {
                Button("Load more chats") { send(.chats, String(chats.rows.count)) }.disabled(!allowed)
            }
        }
    }

    @ViewBuilder private func chatRows(_ rows: [ProjectItem], _ item: ProjectItem) -> some View {
        if !rows.isEmpty {
            VStack(spacing: 0) {
                ForEach(rows) { chat in
                    let terminal = live(item).first { $0.chat == chat.id }?.terminal(on: host.id, in: sources)
                    Button {
                        if let terminal { openSession(terminal) } else { resume = chat }
                    } label: {
                        HStack(spacing: 10) {
                            Image(systemName: terminal == nil ? "ellipsis.bubble" : "terminal")
                                .foregroundStyle(Color.brand).frame(width: 36, height: 36)
                                .background(Color.brand.opacity(0.12), in: .rect(cornerRadius: 11))
                            VStack(alignment: .leading, spacing: 4) {
                                Text(chat.title).font(.subheadline.bold()).lineLimit(2)
                                if terminal != nil { Text("Running").font(.caption).foregroundStyle(.secondary) }
                                else if let date = chat.updated { Text(date, style: .relative).font(.caption).foregroundStyle(.secondary) }
                            }
                            Spacer(minLength: 0)
                            Text(terminal == nil ? "Resume" : "Open").font(.footnote.bold()).foregroundStyle(Color.brand)
                        }.padding(.vertical, 12).contentShape(Rectangle())
                    }.buttonStyle(.plain).disabled(busy || (terminal == nil && !allowed))
                    if chat.id != rows.last?.id { Divider().padding(.leading, 46) }
                }
            }
            .padding(.horizontal, 12)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: .rect(cornerRadius: 20))
        }
    }

    private var addSheet: some View {
        NavigationStack {
            Form {
                Section(host.name) {
                    TextField("Folder name in ~/Projects", text: $folder)
                        .textInputAutocapitalization(.never).autocorrectionDisabled()
                    if grant?.password == true { SecureField("Remote start password", text: $secret) }
                    Button("New project", systemImage: "plus") { send(.create, folder); adding = false }
                        .disabled(!canRegister)
                    Button("Import existing folder", systemImage: "folder.badge.plus") { send(.register, folder); adding = false }
                        .disabled(!canRegister)
                }
                Section("From terminal") {
                    Text("For other locations, open the folder in an Ultima terminal and run")
                    Text("ultima initialize project").font(.callout.monospaced()).textSelection(.enabled)
                }
            }
            .navigationTitle("Add project")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { adding = false } } }
        }.presentationDetents([.medium, .large])
    }

    private var canRegister: Bool {
        allowed && !folder.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            !folder.contains("/") && !folder.hasPrefix(".") && folder.utf8.count <= 384
    }
}

private extension View {
    func projectCard() -> some View {
        padding(15).background(Color(uiColor: .secondarySystemGroupedBackground), in: .rect(cornerRadius: 20))
    }
}

private extension ProjectItem {
    var updated: Date? { Int64(detail).map { Date(timeIntervalSince1970: Double($0)) } }

    var dayGroup: String {
        guard let updated else { return "Earlier" }
        if Calendar.current.isDateInToday(updated) { return "Today" }
        return Calendar.current.isDateInYesterday(updated) ? "Yesterday" : "Earlier"
    }
}
