import SwiftUI

struct ProjectComputers: View {
    let directory: DeviceDirectory
    @Environment(Workspace.self) private var workspace

    var body: some View {
        NavigationStack {
            Group {
                if directory.verifiedIDs.isEmpty {
                    ContentUnavailableView("No verified computers", systemImage: "lock.shield",
                        description: Text("Verify a computer on Home to open its projects."))
                } else {
                    List {
                        Section("Choose a computer") {
                            ForEach(directory.others.filter { directory.verifiedIDs.contains($0.id) }) { host in
                                Button { workspace.openProjects(on: host.id) } label: {
                                    HStack(spacing: 14) {
                                        Image(systemName: "desktopcomputer").font(.title2).foregroundStyle(Color.brand)
                                        VStack(alignment: .leading, spacing: 5) {
                                            Text(host.name).font(.headline)
                                            Text(host.presence(after: directory.sampledAt.duration(to: .now).components.seconds))
                                                .font(.footnote).foregroundStyle(.secondary)
                                            if let items = workspace.projectNames[host.id], !items.isEmpty {
                                                Text(items.prefix(4).map(\.title).joined(separator: " · "))
                                                    .font(.subheadline).lineLimit(2).privacySensitive()
                                            }
                                        }
                                        Spacer()
                                        Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary)
                                    }.padding(.vertical, 8).contentShape(Rectangle())
                                }.buttonStyle(.plain)
                            }
                        }
                        Section("Register a folder") {
                            Text("In an Ultima terminal on the computer, open the folder and run")
                            Text("ultima initialize project").font(.callout.monospaced()).textSelection(.enabled)
                        }
                    }.refreshable { await workspace.refresh() }
                }
            }.navigationTitle("Projects")
        }
    }
}

private extension ProjectPulse {
    var tint: Color {
        switch phase {
        case .APPROVAL, .INPUT: return .orange
        case .FAILED: return .red
        case .WORKING: return .green
        case .OPEN: return .brand
        }
    }
}

struct ProjectsPanel: View {
    let host: AccountDevice
    @Binding var selected: ProjectItem?
    let grant: TerminalStartGrant?
    let projects: ProjectResults
    let pulses: [ProjectPulse]
    let pulseNotice: String?
    let chats: ProjectResults
    let gitReports: [String: ProjectGitReport]
    let sources: [SharedTerminal]
    let busy: Bool
    let message: String?
    let perform: (ProjectQuery, String) -> Void
    let openSession: (SharedTerminal) -> Void
    let reconnect: () -> Void
    let done: () -> Void
    @Environment(Workspace.self) private var workspace
    @State private var picker = false
    @State private var runningOnly = false
    @State private var alphabetical = false
    @State private var expanded = true
    @State private var search = ""
    @State private var chatSearch = ""
    @State private var adding = false
    @State private var folder = ""
    @State private var secret = ""
    @State private var resume: ProjectItem?
    @State private var confirmingPull = false

    private struct PasswordRequest: Identifiable {
        let id: UUID
        let query: ProjectQuery
        let title: String
    }
    @State private var pending: PasswordRequest?
    @State private var gitInput = ""

    private var allowed: Bool { grant != nil && !busy }
    private var needsPassword: Bool { workspace.startPasswords.needsEntry(grant) }
    private var validSecret: Bool { !secret.isEmpty && secret.utf16.count <= 256 }

    private var needsFirstLoad: Bool {
        !projects.loaded && (workspace.projectNames[host.id] ?? []).isEmpty
    }

    private var visits: [ProjectVisit] { workspace.projectVisits[host.id] ?? [] }
    private func live(_ project: ProjectItem) -> [ProjectVisit] {
        visits.filter { $0.project == project.id && $0.terminal(on: host.id, in: sources) != nil }
    }

    private func send(_ op: ProjectQuery.Operation, _ argument: String = "", project: ProjectItem? = nil,
                      label: String? = nil) {
        guard let grant, !busy else { return }
        let query = ProjectQuery(op, project?.id ?? selected?.id ?? ProjectQuery.root, argument: argument)
        if op.needsConfirmation || (needsPassword && op != .create && op != .register && !(op == .list && needsFirstLoad)) {
            let title: String
            switch op {
            case .list: title = "Refresh projects"
            case .results: title = "Open Results"
            case .overview: title = "Load project overview"
            case .chats: title = "Load Codex chats"
            case .sessions: title = "Refresh active sessions"
            case .gitSession: title = "Changes since launch"
            case .shell: title = "Open terminal"
            case .codex: title = "Open Codex chat"
            case .new: title = "Start a new chat"
            case .latest: title = "Continue latest chat"
            case .resume: title = "Resume chat"
            case .gitStatus: title = "Check Git status"
            case .gitFetch: title = "Fetch from upstream"
            case .gitPull: title = "Confirm fast-forward"
            case .gitChanges: title = "View changes"
            case .gitBranches: title = "View branches"
            case .gitSync: title = "Compare computers"
            case .gitDiff, .gitStage, .gitUnstage, .gitSwitch, .gitPush, .gitCommit, .gitCreate:
                title = label ?? "Review Git action"
            case .create, .register: return
            }
            secret = ""
            gitInput = ""
            pending = PasswordRequest(id: grant.id, query: query, title: title)
            return
        }
        guard !needsPassword || validSecret else { return }
        perform(query, needsPassword ? secret : "")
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
                    Button(picker ? selected?.title ?? "Project" : selected == nil ? "Computers" : "Projects",
                           systemImage: "chevron.left", action: back).lineLimit(1)
                    Spacer()
                    if selected == nil {
                        Button("Add project", systemImage: "plus") {
                            folder = ""
                            secret = ""
                            adding = true
                        }.labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44).disabled(grant == nil)
                    } else if picker {
                        Button("New chat", systemImage: "plus") { send(.codex) }.disabled(!allowed)
                    } else {
                        Menu {
                            Button("Refresh overview", systemImage: "arrow.clockwise") { send(.overview) }
                            Button("New in Terminal", systemImage: "terminal") { send(.new) }
                            Button("Continue latest", systemImage: "play") { send(.latest) }
                            Button("Refresh chats", systemImage: "arrow.clockwise") { send(.chats) }
                        } label: {
                            Image(systemName: "ellipsis").frame(width: 44, height: 44)
                        }.accessibilityLabel("Project actions").disabled(!allowed)
                    }
                }.disabled(busy).tint(.brand)
                if selected == nil {
                    Text("Projects").font(.largeTitle.bold())
                    Label(host.name, systemImage: "desktopcomputer").foregroundStyle(.secondary)
                }
                if grant == nil {
                    VStack(alignment: .leading, spacing: 8) {
                        Label("Waiting for project access", systemImage: "network").font(.headline)
                        Text("Projects will reload when \(host.name) responds. If this continues, check the connection and remote start settings on that computer.")
                            .font(.subheadline)
                        Button("Reconnect", systemImage: "arrow.clockwise", action: reconnect)
                            .buttonStyle(.bordered)
                    }.projectCard()
                } else if needsPassword && selected == nil && needsFirstLoad {
                    Text("Enter this computer’s remote start password. Ultima remembers it until you quit.")
                        .font(.subheadline)
                    SecureField("Remote start password", text: $secret)
                        .autocorrectionDisabled().textInputAutocapitalization(.never).textFieldStyle(.roundedBorder)
                        .disabled(busy)
                        .onSubmit { send(.list) }
                    Button { send(.list) } label: {
                        Label("Load projects", systemImage: "arrow.clockwise")
                            .frame(maxWidth: .infinity, minHeight: 34)
                    }.buttonStyle(.borderedProminent).tint(.brand).disabled(!allowed || !validSecret)
                }
                if busy { ProgressView("Waiting for the computer…") }
                if let message { Text(message).font(.footnote).foregroundStyle(.secondary) }
                if let selected {
                    if picker { chatPicker(selected) } else { detail(selected) }
                } else if !needsFirstLoad || (grant != nil && !needsPassword) { catalog }
            }
            .padding(.horizontal, 18).padding(.bottom, 30)
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .scrollDismissesKeyboard(.interactively)
        .privacySensitive()
        .sheet(isPresented: $adding, onDismiss: { secret = "" }) { addSheet }
        .sheet(item: $pending, onDismiss: { secret = ""; gitInput = "" }) { request in
            NavigationStack {
                Form {
                    Section(host.name) {
                        if request.query.op.needsConfirmation {
                            Text(request.title).font(.headline)
                            if let selected { Text(selected.title).foregroundStyle(.secondary) }
                        }
                        if request.query.op.needsText {
                            TextField(request.query.op == .gitCommit ? "Commit message" : "New branch name", text: $gitInput)
                                .autocorrectionDisabled().textInputAutocapitalization(.never)
                            if !gitInput.isEmpty && confirmedQuery(request) == nil {
                                Text(request.query.op == .gitCommit ? "Use one line of up to 300 bytes." : "Use a branch name like feature/mobile.")
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                        }
                        if needsPassword {
                            SecureField("Remote start password", text: $secret)
                                .autocorrectionDisabled().textInputAutocapitalization(.never)
                                .onSubmit { if !request.query.op.needsConfirmation { confirm(request) } }
                        }
                        Button(request.query.op.needsConfirmation ? "Confirm" : request.title) { confirm(request) }
                            .disabled(!allowed || (needsPassword && !validSecret) || confirmedQuery(request) == nil)
                    }
                }
                .navigationTitle(request.query.op.needsConfirmation ? "Review Git action" : request.title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { pending = nil } } }
            }.presentationDetents([.medium, .large])
        }
        .confirmationDialog("Resume this conversation?", isPresented: Binding(
            get: { resume != nil }, set: { if !$0 { resume = nil } }
        ), titleVisibility: .visible, presenting: resume) { item in
            Button("Open chat") { send(.codex, item.id) }
            Button("Resume in Terminal") { send(.resume, item.id) }
            Button("Cancel", role: .cancel) {}
        } message: { item in Text("\(item.title) on \(host.name)") }
        .task(id: grant?.id) {
            secret = ""
            pending = nil
            confirmingPull = false
            adding = false
            if grant != nil, let gallery = workspace.requestedGallery, gallery.host == host.id {
                workspace.requestedGallery = nil
                selected = gallery.project
                send(.results, project: gallery.project)
            } else if grant != nil && !needsPassword {
                if let selected { send(.overview, project: selected) }
                else { send(.list) }
            }
        }
    }

    private func confirmedQuery(_ request: PasswordRequest) -> ProjectQuery? {
        let query = request.query
        guard query.op.needsText else { return query }
        let value = gitInput.trimmingCharacters(in: .whitespacesAndNewlines)
        let result = ProjectQuery(query.op, query.id, argument: query.argument + " " + value)
        return (try? result.encode(password: "")) == nil ? nil : result
    }

    private func confirm(_ request: PasswordRequest) {
        guard pending != nil, let grant, grant.id == request.id, allowed, !needsPassword || validSecret,
              let query = confirmedQuery(request) else { return }
        perform(query, needsPassword ? secret : "")
        secret = ""
        pending = nil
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

    private var overview: some View {
        let items = pulses.filter { pulse in visibleProjects.contains { $0.id == pulse.project } }
        let attention = items.filter { $0.section == "Needs attention" }.count
        let running = items.filter { $0.phase == .WORKING }.count
        return DisclosureGroup(isExpanded: $expanded) {
            ForEach(["Needs attention", "Working", "Completed", "Open"], id: \.self) { title in
                let rows = items.filter { $0.section == title }
                if !rows.isEmpty {
                    Text(title).font(.caption.bold()).foregroundStyle(.secondary)
                        .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 8)
                    ForEach(rows) { pulse in
                        if let project = visibleProjects.first(where: { $0.id == pulse.project }) {
                            HStack {
                                Button {
                                    send(.codex, pulse.id, project: project)
                                } label: {
                                    HStack {
                                        Circle().fill(pulse.tint).frame(width: 9, height: 9)
                                        VStack(alignment: .leading) {
                                            Text(project.title).font(.subheadline.bold()).lineLimit(1)
                                            Text(pulse.label).font(.caption).foregroundStyle(pulse.tint)
                                        }
                                        Spacer()
                                        Text(pulse.phase == .APPROVAL ? "Review" : pulse.phase == .INPUT ? "Reply" : "Open")
                                            .font(.footnote.bold()).foregroundStyle(Color.brand)
                                    }.frame(minHeight: 44).contentShape(Rectangle())
                                }.buttonStyle(.plain)
                                if title == "Completed" {
                                    Button("Results", systemImage: "photo.stack") { send(.results, project: project) }.labelStyle(.iconOnly)
                                }
                            }.disabled(!allowed)
                        }
                    }
                }
            }
        } label: {
            VStack(alignment: .leading, spacing: 6) {
                Text("Overview").font(.headline)
                Text("\(visibleProjects.count) projects · \(running) working · \(attention) waiting")
                    .font(.footnote).foregroundStyle(.secondary)
            }
        }.projectCard()
    }

    @ViewBuilder private var catalog: some View {
        if let pulseNotice, grant != nil {
            HStack {
                Text(pulseNotice).font(.footnote).foregroundStyle(.secondary)
                Spacer()
                Button("Refresh Projects") { send(.list) }.disabled(!allowed)
            }
        }
        if grant != nil || !pulses.isEmpty { overview }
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
                    if grant != nil && !needsPassword { send(.overview, project: item) }
                } label: {
                    VStack(alignment: .leading, spacing: 12) {
                        identity(item, compact: true)
                        if let pulse = pulses.first(where: { $0.project == item.id }) {
                            Label(pulse.label, systemImage: "circle.fill").font(.caption).foregroundStyle(pulse.tint)
                        }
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
            else { Text("Saved").font(.caption).foregroundStyle(.secondary) }
            if compact { Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary) }
        }
    }

    private func shortcuts(_ item: ProjectItem, quick: Bool) -> some View {
        let active = live(item).first(where: { !$0.shell })?.terminal(on: host.id, in: sources)
        return HStack {
            Button {
                if quick, let active { openSession(active) }
                else { send(quick ? .latest : .codex, project: item) }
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

    private func linkedCopies(_ link: ProjectLink) -> [String] {
        guard case .connected(let directory) = workspace.status else { return [] }
        var rows: [String] = []
        for device in directory.others where device.id != host.id && directory.verifiedIDs.contains(device.id) {
            for other in (workspace.gitLinks[device.id] ?? [:]).values where other.repository == link.repository {
                rows.append("\(device.name) · \(other.branch) · \(other.history[0].prefix(10))\n\(link.comparison(other))")
            }
        }
        return rows
    }

    private func highlightedPatch(_ patch: String) -> AttributedString {
        var result = AttributedString()
        for (i, line) in patch.components(separatedBy: "\n").enumerated() {
            if i > 0 { result.append(AttributedString("\n")) }
            var part = AttributedString(line)
            if line.hasPrefix("@@") { part.foregroundColor = Color.brand }
            else if line.hasPrefix("+") { part.foregroundColor = Color(uiColor: .systemGreen) }
            else if line.hasPrefix("-") { part.foregroundColor = Color(uiColor: .systemRed) }
            result.append(part)
        }
        return result
    }

    @ViewBuilder private func gitDetails(_ report: ProjectGitReport) -> some View {
        if let link = report.link {
            let peers = linkedCopies(link)
            Text("Linked computers · last checked").font(.subheadline.bold())
            if peers.isEmpty {
                Text("Open Sync for the same repository on another computer to compare commits.").font(.footnote)
            } else {
                ForEach(peers.indices, id: \.self) { i in
                    Label(peers[i], systemImage: "desktopcomputer").font(.subheadline)
                }
                Text("Use Fetch, then Pull before starting Codex here.").font(.footnote).foregroundStyle(.secondary)
            }
        }
        if let patch = report.patch {
            ScrollView([.horizontal, .vertical]) {
                Text(highlightedPatch(patch)).font(.system(.footnote, design: .monospaced)).textSelection(.enabled)
                    .fixedSize().padding(10)
            }.frame(maxWidth: .infinity).frame(height: 220)
                .background(Color(uiColor: .tertiarySystemFill), in: .rect(cornerRadius: 12))
        }
        ForEach(report.actions.filter { $0.op != .gitCommit && $0.op != .gitPush }) { action in
            Button { send(action.op, action.argument, label: action.label) } label: {
                HStack {
                    Text(action.label).multilineTextAlignment(.leading)
                    Spacer()
                    Image(systemName: "chevron.right").font(.caption)
                }.frame(minHeight: 40).contentShape(Rectangle())
            }.disabled(!allowed)
        }
    }

    private func gitShortcut(_ op: ProjectQuery.Operation, report: ProjectGitReport?) -> some View {
        let commit = op == .gitCommit
        let action = report?.actions.first { $0.op == op }
        let title = action?.label ?? (commit ? "Review commit" : "Review push")
        return Button {
            if let action { send(op, action.argument, label: action.label) }
            else { send(commit ? .gitChanges : .gitSync) }
        } label: {
            Label(title, systemImage: commit ? "checkmark.circle" : "arrow.up.circle")
                .frame(maxWidth: .infinity, minHeight: 34)
        }
    }

    private func gitControls(_ item: ProjectItem) -> some View {
        let report = gitReports[item.id]
        return VStack(alignment: .leading, spacing: 10) {
            Label(report?.title ?? "Git", systemImage: "arrow.triangle.branch")
                .font(.headline).lineLimit(2)
            Text(report?.summary ?? "Fetch checks the upstream branch without changing project files.")
                .font(.subheadline).foregroundStyle(.secondary)
            ViewThatFits(in: .horizontal) {
                HStack {
                    gitShortcut(.gitCommit, report: report)
                    gitShortcut(.gitPush, report: report)
                }.fixedSize(horizontal: true, vertical: false)
                VStack {
                    gitShortcut(.gitCommit, report: report)
                    gitShortcut(.gitPush, report: report)
                }
            }.font(.subheadline).buttonStyle(.bordered).disabled(!allowed)
            HStack {
                Menu("Git tools", systemImage: "ellipsis.circle") {
                    Button("Status") { send(.gitStatus) }
                    Button("Changes") { send(.gitChanges) }
                    Button("Branches") { send(.gitBranches) }
                    Button("Sync") { send(.gitSync) }
                }.frame(minHeight: 44)
                Spacer()
                Button("Fetch") { send(.gitFetch) }.frame(minHeight: 44)
                if let token = report?.pull {
                    Button("Pull") { confirmingPull = true }
                        .buttonStyle(.borderedProminent)
                        .confirmationDialog("Update \(item.title) on \(host.name)?", isPresented: $confirmingPull,
                                            titleVisibility: .visible) {
                            Button("Fast-forward") { send(.gitPull, token) }
                            Button("Cancel", role: .cancel) {}
                        } message: {
                            Text("This updates project files to the fetched commit. Local edits or a changed branch will block the update.")
                        }
                }
            }.font(.subheadline).disabled(!allowed)
            if let report { gitDetails(report) }
        }.frame(maxWidth: .infinity, alignment: .leading).projectCard()
    }

    @ViewBuilder private func detail(_ item: ProjectItem) -> some View {
        let sessions = live(item)
        identity(item, compact: false)
        if needsPassword && gitReports[item.id] == nil && !busy {
            Button("Load project overview", systemImage: "arrow.clockwise") { send(.overview) }
                .frame(minHeight: 44)
        }
        shortcuts(item, quick: false)
        Button { send(.results) } label: {
            HStack {
                Label("Results", systemImage: "photo.on.rectangle.angled")
                Spacer()
                Image(systemName: "chevron.right").foregroundStyle(.secondary)
            }.frame(minHeight: 44).projectCard()
        }.disabled(!allowed)
        gitControls(item)
        HStack {
            Text("Active sessions").font(.title3.bold())
            Spacer()
            Button("Refresh", systemImage: "arrow.clockwise") { send(.sessions) }.disabled(!allowed)
        }
        if sessions.isEmpty {
            Text("No shared sessions listed for this project.").font(.footnote).foregroundStyle(.secondary)
        } else {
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
                        Text((chats.scope == item.id ? chats.rows.first { $0.id == visit.chat }?.title : nil) ?? visit.terminal(on: host.id, in: sources)?.title ?? visit.title)
                            .font(.title3.bold())
                        Text("› Open live session").font(.footnote.monospaced())
                    }
                    .padding().foregroundStyle(.white)
                    .background(LinearGradient(colors: [Color(red: 0.06, green: 0.12, blue: 0.22),
                                                       Color(red: 0.16, green: 0.29, blue: 0.51)],
                                               startPoint: .bottomLeading, endPoint: .topTrailing),
                                in: .rect(cornerRadius: 20))
                }.buttonStyle(.plain).disabled(busy)
                if !visit.shell {
                    Button("Changes since launch", systemImage: "clock.arrow.circlepath") {
                        send(.gitSession, visit.session)
                    }.disabled(!allowed)
                }
            }
        }
        HStack {
            Text("Recent Codex chats").font(.title3.bold())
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
        let rows = chats.rows.filter { row in
            chats.scope == item.id && (chatSearch.isEmpty || row.title.localizedCaseInsensitiveContains(chatSearch))
        }
        if runningOnly {
            let active = live(item).filter { visit in
                !visit.shell && (chatSearch.isEmpty || visit.title.localizedCaseInsensitiveContains(chatSearch)
                    || rows.contains { $0.id == visit.chat })
            }
            Button("Refresh active sessions", systemImage: "arrow.clockwise") { send(.sessions) }.disabled(!allowed)
            if active.isEmpty && !busy { Text("No matching live chats.").foregroundStyle(.secondary) }
            ForEach(active) { visit in
                Button {
                    if let terminal = visit.terminal(on: host.id, in: sources) { openSession(terminal) }
                } label: {
                    Label(rows.first { $0.id == visit.chat }?.title ?? visit.title, systemImage: "terminal")
                        .frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                }.disabled(busy)
            }
        } else if !chats.loaded || chats.scope != item.id {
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
                                if let pulse = pulses.first(where: { $0.project == item.id && $0.id == chat.id }) {
                                    Text(pulse.label).font(.caption).foregroundStyle(pulse.tint)
                                } else if terminal != nil { Text("Running").font(.caption).foregroundStyle(.secondary) }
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
                    if needsPassword { SecureField("Remote start password", text: $secret) }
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
        allowed && (!needsPassword || validSecret) &&
            !folder.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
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
