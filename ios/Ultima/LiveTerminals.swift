import AVFoundation
import SwiftUI

// Never retain a connection, input grant or pending command in the presentation state.
private struct ViewerLayout {
    enum InputMode: String, CaseIterable {
        case touch = "Touch", trackpad = "Trackpad", scroll = "Scroll"
    }
    var mode: InputMode = .touch
    var zoom: CGFloat = 1
    var pan = CGSize.zero
    var direct = false
    var composing = false
    var sizing: TerminalDisplay.Mode = .mobile
    var position = TerminalPosition()
    var fullScreen = false
}

struct LiveTerminals: View {
    let computer: AccountDevice?
    @Environment(Workspace.self) private var workspace

    let projects: Bool

    init(computer: AccountDevice? = nil, initial: ViewerTarget? = nil, projects: Bool = false) {
        self.computer = computer
        self.projects = projects
        _selected = State(initialValue: initial)
    }

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var disconnected = false
    @State private var browsingFiles = false
    @State private var nativeChat: NativeChatTarget?
    @State private var gallery: ResultScope?
    @State private var publishedCounts: [String: Int] = [:]
    @State private var editingTitle = false
    @State private var confirmEnd = false
    @State private var management: Task<Void, Never>?
    @State private var editError: String?
    @State private var tabName = ""
    @State private var selected: ViewerTarget?
    @State private var apps: [SharedApp] = []
    @State private var player: VideoPlayerView?
    @State private var pictureSize = CGSize.zero
    @State private var controls: SharedAppControls?
    @State private var sources: [SharedTerminal]?
    @State private var launched: [String: SharedTerminal] = [:]
    @State private var frozen: TerminalScreen?
    @State private var keyboardOpen = false
    @State private var layout = ViewerLayout()
    @State private var resumeControl = false
    @State private var latency: RelayLatency?
    @State private var route = "Relay"
    @State private var computerStatus = false
    @State private var retryNumber = 0
    private var fullScreen: Bool {
        layout.fullScreen && phase == .active && (screen != nil || player != nil)
    }
    @State private var showZoom = false
    @State private var appTyping = false
    @State private var following = true
    @State private var screen: TerminalScreen?
    @State private var stream: TerminalStream?
    @State private var watched: WatchedCommand?
    @State private var showingAlerts = false
    @State private var inputEpoch: UUID?
    @State private var failure: String?
    @State private var reconnecting = false
    @State private var interrupted = false
    @State private var attempt = UUID()
    @State private var starter: TerminalStartGrant?
    @State private var showStart = false
    @State private var selectedProject: ProjectItem?
    @State private var pulseFeed = ProjectPulseFeed()
    @State private var catalogRevision = UUID()
    @State private var retriedDirectory = false
    @State private var projectPage: ProjectResults = .init()
    @State private var chatPage: ProjectResults = .init()
    @State private var gitReports: [String: ProjectGitReport] = [:]
    @State private var password = ""
    @State private var startTask: Task<Void, Never>?
    @State private var startMessage: String?
    @State private var emulatorGrant: UUID?
    @State private var stopTarget: SharedApp?
    @State private var confirmStop = false
    @State private var devices: [String]?
    @State private var operation: StartAction?
    @State private var emulatorTask: Task<Void, Never>?
    @State private var emulatorMessage: String?

    private var activeTerminal: SharedTerminal? {
        guard case .terminal(let terminal) = selected else { return nil }
        return sources?.first { $0.id == terminal.id } ?? terminal
    }

    private var heading: String {
        if let terminal = activeTerminal { return terminal.title }
        return selected?.title ?? computer?.name ?? "Live terminals"
    }

    var body: some View {
        NavigationStack {
            Group {
                if workspace.route.offline {
                    ContentUnavailableView("Offline", systemImage: "wifi.slash",
                        description: Text("Ultima will reconnect when Wi-Fi or cellular data returns."))
                } else if let failure {
                    ContentUnavailableView {
                        Label("Viewer unavailable", systemImage: "lock.trianglebadge.exclamationmark")
                    } description: {
                        Text(failure)
                    } actions: {
                        Button("Reconnect") { restart(preservingLayout: true) }.buttonStyle(.borderedProminent)
                    }
                } else if reconnecting {
                    VStack(spacing: 16) {
                        ProgressView("Reconnecting…")
                        if retryNumber > 0 {
                            Text("Attempt \(retryNumber) · \(heading)").font(.subheadline).foregroundStyle(.secondary)
                        }
                        Button("Reconnect now") { restart(preservingLayout: true) }
                    }
                } else if let player, phase == .active {
                    VStack(spacing: 0) {
                        if !appTyping && !fullScreen {
                            HStack {
                                Label(controls == nil ? "Encrypted · View only" : "Encrypted · Controlling",
                                      systemImage: "lock.fill").font(.footnote)
                                Spacer()
                                if let controls {
                                    Button("Stop control") { resumeControl = false; setControls(nil) }.disabled(controls.busy || operation != nil)
                                } else if let stream, let inputEpoch {
                                    Button("Enable control") {
                                        setControls(SharedAppControls(stream: stream, epoch: inputEpoch))
                                    }
                                }
                            }.padding(.horizontal)
                        }
                        SharedAppViewer(player: player, picture: pictureSize,
                                        controls: operation == nil ? controls : nil, typing: appTyping,
                                        showTools: !fullScreen || showZoom,
                                        desktop: selected?.streamID.hasPrefix("app-") == true,
                                        mode: $layout.mode, zoom: $layout.zoom, pan: $layout.pan)
                            .privacySensitive()
                        if operation != nil { ProgressView("Stopping emulator…") }
                        if let emulatorMessage { Text(emulatorMessage).font(.footnote) }
                        if let controls {
                            if controls.failed {
                                Text("Control interrupted. Check the app before trying again.").font(.caption)
                            } else {
                                SharedAppToolbar(controls: controls, typing: $appTyping,
                                                 desktop: selected?.streamID.hasPrefix("app-") == true,
                                                 fullScreen: fullScreen, direct: $layout.direct)
                                    .id(controls.epoch).disabled(operation != nil)
                            }
                        }
                    }
                } else if let screen, phase == .active {
                    VStack(spacing: 0) {
                        if management != nil { ProgressView("Updating terminal…") }
                        if let terminal = activeTerminal, inputEpoch != nil, management == nil,
                           !fullScreen, !keyboardOpen, frozen == nil {
                            Button {
                                gallery = ResultScope(id: "S:" + terminal.sessionId)
                            } label: {
                                HStack {
                                    let publishedCount = publishedCounts[terminal.id] ?? 0
                                    Label(publishedCount > 0 ? "Results (\(publishedCount))" : "Results",
                                          systemImage: "photo.stack")
                                    Spacer()
                                    Image(systemName: "chevron.right")
                                }.padding(.horizontal).frame(minHeight: 44)
                            }
                        }
                        TerminalDisplay(screen: screen, writable: inputEpoch != nil && management == nil,
                                        frozen: $frozen, keyboardOpen: $keyboardOpen,
                                        following: $following, fullScreen: fullScreen,
                                        original: activeTerminal.flatMap { launched[$0.id] },
                                        resize: resizeTerminal, epoch: inputEpoch, wheel: { steps, column, row in
                                            guard let stream, let inputEpoch, management == nil else { return }
                                            Task { await stream.wheel(steps: steps, column: column, row: row, epoch: inputEpoch) }
                                        }, mode: $layout.sizing, position: layout.position)
                            .id(selected?.streamID)
                        if management == nil, let stream, let inputEpoch {
                            TerminalKeyboard(stream: stream, epoch: inputEpoch, expanded: $keyboardOpen,
                                             following: $following, fullScreen: fullScreen, composing: $layout.composing,
                                             watched: $watched).id(inputEpoch)
                                .disabled(frozen != nil)
                        }
                    }
                } else if let sources, selected == nil {
                    if projects, let computer {
                        ProjectsPanel(host: computer, selected: $selectedProject, grant: starter,
                                      projects: projectPage, pulses: pulseFeed.rows, pulseNotice: pulseFeed.notice, chats: chatPage,
                                      gitReports: gitReports, sources: sources,
                                      busy: startTask != nil, message: startMessage) { query, secret in
                            guard let starter else { return }
                            if query.git || query.op == .overview { gitReports[query.id] = nil }
                            if [.gitSync, .gitCommit, .gitCreate, .gitSwitch, .gitPull].contains(query.op) {
                                workspace.gitLinks[computer.id]?[query.id] = nil
                            }
                            if query.op == .overview || (query.op == .chats && query.argument.isEmpty) { chatPage = .init() }
                            password = secret
                            startTerminal(starter, action: .project(query))
                        } openSession: { terminal in
                            guard let current = self.sources?.first(where: { $0.id == terminal.id }),
                                  current.sourceDeviceId == computer.id.wireID, startTask == nil else { return }
                            selected = .terminal(current)
                            restart()
                        } reconnect: {
                            restart()
                        } done: {
                            workspace.projectHost = nil
                        }
                        .task(id: starter?.id) {
                            // A directory can arrive before the host advertises remote starts.
                            // Reopen the read-only directory once, without retrying an action.
                            guard starter == nil, !retriedDirectory else { return }
                            let generation = attempt
                            do { try await Task.sleep(for: .seconds(5)) } catch { return }
                            guard !Task.isCancelled, generation == attempt, phase == .active, !disconnected,
                                  !workspace.route.offline, starter == nil, selected == nil, startTask == nil,
                                  nativeChat == nil, gallery == nil, operation == nil, !retriedDirectory else { return }
                            retriedDirectory = true
                            restart()
                        }
                    } else {
                        directory(sources).disabled(startTask != nil)
                    }
                } else {
                    ProgressView(selected == nil ? "Checking paired computer…" : "Verifying stream…")
                }
            }
            .overlay {
                if fullScreen {
                    FullScreenControls(isApp: player != nil, canType: controls?.failed == false,
                                       typing: $appTyping, showZoom: $showZoom) {
                        layout.fullScreen = false
                        keyboardOpen = false
                        appTyping = false
                    }
                }
            }
            .alert("Terminal update", isPresented: Binding(get: { editError != nil }, set: { if !$0 { editError = nil } })) {
                Button("OK", role: .cancel) {}
            } message: { Text(editError ?? "") }
            .navigationTitle(heading)
            .toolbar(fullScreen || keyboardOpen || appTyping ? .hidden : .automatic, for: .navigationBar)
            .onChange(of: controls?.failed) { if controls?.failed == true { appTyping = false } }
            .onChange(of: inputEpoch) { keyboardOpen = false; browsingFiles = false }
            .sheet(isPresented: $showingAlerts) { NotificationPreferencesView() }
            .sheet(item: $nativeChat) { target in
                if let stream {
                    NativeChatView(stream: stream, target: target) { operation in
                        nativeChat = nil
                        if let starter, !needsPassword {
                            startTerminal(starter, action: .project(ProjectQuery(operation, target.project)))
                        }
                    }
                }
            }
            .sheet(item: $gallery) { target in
                if let stream {
                    ResultsGallery(stream: stream, scope: target.id, prepareHistory: {
                        await prepareHistory(target.id, stream: stream)
                    })
                }
            }
            .onChange(of: sources) { _, list in
                guard let list else { return }
                let allowed = Set(list.filter { $0.input == true }.map(\.id))
                publishedCounts = publishedCounts.filter { allowed.contains($0.key) }
            }
            .task(id: ResultPoll(session: activeTerminal?.id, epoch: inputEpoch, paused: gallery != nil || phase != .active)) {
                guard let stream, let terminal = activeTerminal, inputEpoch != nil, phase == .active, gallery == nil else { return }
                while !Task.isCancelled {
                    do {
                        let text = try await stream.results("S:" + terminal.sessionId, "list")
                        try Task.checkCancellation()
                        publishedCounts[terminal.id] = try PublishedResult.parse(text).count
                        let alerts = UltimaAlerts.shared
                        if alerts.enabled, alerts.codexTurns, isProjectCodex(terminal),
                           let host = UUID(uuidString: terminal.sourceDeviceId),
                           let session = UUID(uuidString: terminal.sessionId),
                           case .connected(let directory) = workspace.status, directory.verifiedIDs.contains(host),
                           let reply = try? await stream.results("S:" + terminal.sessionId, "activity"),
                           let counters = try? ProjectActivity(reply), !Task.isCancelled {
                            alerts.observeProject(counters, owner: directory.local.id, host: host, session: session, live: true)
                        }
                        try await Task.sleep(for: .seconds(5))
                    } catch {
                        guard !Task.isCancelled else { return }
                        publishedCounts.removeValue(forKey: terminal.id)
                        do { try await Task.sleep(for: .seconds(20)) } catch { return }
                    }
                }
            }
            .onChange(of: inputEpoch) { if gallery?.id.hasPrefix("S:") == true { gallery = nil } }
            .task(id: ResultPoll(session: starter?.id.wireID, epoch: catalogRevision,
                                 paused: !projects || !projectPage.loaded || nativeChat != nil || gallery != nil ||
                                    phase != .active || selected != nil)) {
                guard projects, projectPage.loaded, let stream, starter != nil, nativeChat == nil,
                      gallery == nil, phase == .active, selected == nil else { return }
                let scope = "A:" + ProjectQuery.root
                while !Task.isCancelled {
                    do {
                        let data = try await stream.results(scope, "overview")
                        try Task.checkCancellation()
                        try pulseFeed.receive(data)
                    } catch StartError.denied {
                        guard !Task.isCancelled else { return }
                        pulseFeed.failed(denied: true)
                        return
                    } catch {
                        guard !Task.isCancelled else { return }
                        pulseFeed.failed(denied: false)
                    }
                    do { try await Task.sleep(for: .seconds(4)) } catch { return }
                }
            }
            .onChange(of: starter?.id) {
                pulseFeed = ProjectPulseFeed()
                nativeChat = nil
                if gallery?.id.hasPrefix("P:") == true { gallery = nil }
            }
            .sheet(isPresented: $browsingFiles) {
                if let stream, let inputEpoch, let computer, case .connected(let directory) = workspace.status,
                   directory.verifiedIDs.contains(computer.id) {
                    DesktopFiles(screen: $screen, stream: stream, epoch: inputEpoch, directory: directory, computer: computer)
                }
            }
            .onChange(of: frozen != nil) {
                if frozen != nil {
                    keyboardOpen = false
                    layout.fullScreen = false
                }
            }
            .toolbar(screen == nil && player == nil ? .automatic : .hidden, for: .tabBar)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if let latency, screen != nil || player != nil || sources != nil {
                    ToolbarItem(placement: .principal) {
                        VStack(spacing: 0) {
                            Text(heading).font(.headline).lineLimit(1)
                            Text("\(route) · \(latency.milliseconds) ms · \(latency.quality)")
                                .font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
                                .lineLimit(1).minimumScaleFactor(0.75)
                        }
                    }
                }
                if selected != nil {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Back", systemImage: "chevron.left") {
                            selected = nil
                            restart()
                        }
                    }
                }
                if projects && selected == nil && (sources == nil || failure != nil || workspace.route.offline) {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Computers", systemImage: "chevron.left") { workspace.projectHost = nil }
                    }
                } else if computer != nil && (!projects || selected != nil) {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Disconnect", systemImage: "power") {
                            disconnected = true
                            selected = nil
                            restart()
                            workspace.disconnectViewer()
                        }
                        .accessibilityHint("Leave Remote on this iPhone. Desktop sessions keep running.")
                    }
                }
                if (screen != nil && frozen == nil) || player != nil {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Full screen", systemImage: "arrow.up.left.and.arrow.down.right") {
                            showZoom = false
                            layout.fullScreen = true
                        }
                        .disabled(controls?.touching == true || operation != nil || management != nil)
                    }
                }
                if let terminal = activeTerminal, screen != nil {
                    ToolbarItem(placement: .topBarTrailing) {
                        sessionMenu(terminal)
                    }
                }
                if let target = stopTarget, let controls, !controls.failed, let epoch = inputEpoch {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Stop emulator", systemImage: "stop.circle", role: .destructive) {
                            confirmStop = true
                        }
                        .disabled(controls.busy || operation != nil)
                        .alert("Stop \(target.title) on the computer?", isPresented: $confirmStop) {
                            Button("Shut down \(target.title)", role: .destructive) { perform(.stop(target, epoch: epoch)) }
                            Button("Cancel", role: .cancel) {}
                        } message: {
                            Text("This shuts down \(target.screenId) for everyone. Use Back to close only your viewer.")
                        }
                    }
                }
                if computer == nil {
                    ToolbarItem(placement: .confirmationAction) { Button("Done") { dismiss() } }
                }
            }
        }
        .statusBarHidden(fullScreen)
        .persistentSystemOverlays(fullScreen ? .hidden : .automatic)
        .onDisappear { restart(preservingLayout: true) }
        .onChange(of: phase) {
            connectionChanged()
            // Viewing can reconnect automatically, but control requires a fresh
            // user gesture after the phone locks or switches apps.
            resumeControl = false
        }
        .onChange(of: workspace.route) { connectionChanged() }
        .task(id: attempt) {
            guard !disconnected, phase == .active, !workspace.route.offline, !interrupted else { return }
            let generation = attempt
            if reconnecting {
                do { try await Task.sleep(for: .milliseconds(300)) } catch { return }
            }
            await connect(generation)
        }
    }

    private func prepareHistory(_ scope: String, stream: TerminalStream) async -> String? {
        guard let terminal = activeTerminal, scope == "S:" + terminal.sessionId, let epoch = inputEpoch,
              let host = UUID(uuidString: terminal.sourceDeviceId),
              let project = workspace.projectVisits[host]?.first(where: { $0.session == terminal.sessionId })?.project
        else { return nil }
        let fallback = "Showing session files only. Open Projects → Results to authorize project history."
        do {
            guard try await stream.results(scope, "history " + project) == "renew" else { return nil }
            if let deadline = workspace.nextProjectRequest {
                try await Task.sleep(until: deadline, clock: .continuous)
            }
            guard !Task.isCancelled, let grant = starter, grant.peer.deviceId == host, !needsPassword,
                  management == nil, startTask == nil, epoch == inputEpoch, activeTerminal?.id == terminal.id
            else { return fallback }
            let result = try await performStart(.project(ProjectQuery(.results, project)), stream: stream,
                                                grant: grant, entered: "", historyEpoch: epoch)
            workspace.nextProjectRequest = ContinuousClock.now.advanced(by: .milliseconds(5200))
            guard result.count == 2, result.first == "done" else { return fallback }
            return nil
        } catch { return fallback }
    }

    private func isProjectCodex(_ terminal: SharedTerminal) -> Bool {
        guard let host = UUID(uuidString: terminal.sourceDeviceId) else { return false }
        return workspace.projectVisits[host]?.contains {
            !$0.shell && $0.session == terminal.sessionId
        } == true
    }

    private func sessionMenu(_ terminal: SharedTerminal) -> some View {
        Menu {
            Section("Switch terminal") {
                ForEach(sources ?? []) { item in
                    Button {
                        selected = .terminal(item)
                        restart()
                    } label: {
                        Label(item.title, systemImage: item.id == terminal.id ? "checkmark" : "terminal")
                    }
                    .disabled(item.id == terminal.id)
                }
            }
            if isProjectCodex(terminal) {
                Button("Codex notifications", systemImage: "bell") { showingAlerts = true }
            }
            if inputEpoch != nil, computer != nil, frozen == nil {
                Button("Results", systemImage: "photo.stack") { gallery = ResultScope(id: "S:" + terminal.sessionId) }
                Button("Desktop files", systemImage: "folder") { browsingFiles = true }
            }
            if starter != nil, inputEpoch != nil {
                Button("Rename terminal", systemImage: "pencil") {
                    tabName = terminal.title
                    password = ""
                    editingTitle = true
                }
                Button("End session", systemImage: "stop.circle", role: .destructive) {
                    password = ""
                    confirmEnd = true
                }
            }
            Button("Close tab", systemImage: "xmark.rectangle") { closeTab(terminal) }
        } label: {
            Label("Manage terminals", systemImage: "rectangle.on.rectangle")
        }
        .disabled(management != nil)
        .alert("Rename terminal on desktop", isPresented: $editingTitle) {
            TextField("Terminal name", text: $tabName)
            editPassword
            Button("Rename") { manage(terminal, title: tabName.trimmingCharacters(in: .whitespaces)) }
                .disabled(!TerminalHistory.validTitle(tabName) || invalidPassword)
            Button("Cancel", role: .cancel) { password = "" }
        } message: { Text("The new name will be visible to everyone sharing this terminal.") }
        .alert("End “\(terminal.title)” on \(terminal.sourceName)?", isPresented: $confirmEnd) {
            editPassword
            Button("End session", role: .destructive) { manage(terminal, title: nil) }.disabled(invalidPassword)
            Button("Cancel", role: .cancel) { password = "" }
        } message: { Text("This closes the desktop shell for everyone. Running work may be lost. Use Close tab to disconnect only this iPhone.") }
    }

    private var needsPassword: Bool { workspace.startPasswords.needsEntry(starter) }

    private var invalidPassword: Bool {
        needsPassword && (password.isEmpty || password.utf16.count > 256)
    }

    @ViewBuilder private var editPassword: some View {
        if needsPassword {
            SecureField("Remote start password", text: $password)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
        }
    }

    private func closeTab(_ terminal: SharedTerminal) {
        publishedCounts.removeValue(forKey: terminal.id)
        workspace.history.withdrawn(terminal)
        let previous = workspace.history.tabs.last { $0.sourceDeviceId == terminal.sourceDeviceId }
        selected = previous.map(ViewerTarget.terminal)
        restart()
    }

    private func performStart(_ action: StartAction, stream: TerminalStream, grant: TerminalStartGrant,
                              entered: String, historyEpoch: UUID? = nil) async throws -> [String] {
        let secret = try workspace.startPasswords.password(for: grant, entered: entered)
        do {
            let result = try await stream.perform(action, grant: grant.id, password: secret, historyEpoch: historyEpoch)
            guard !Task.isCancelled, starter == grant else { throw CancellationError() }
            workspace.startPasswords.accepted(grant, entered: entered)
            return result
        } catch StartError.denied {
            if starter == grant { workspace.startPasswords.forget(grant) }
            throw StartError.denied
        }
    }

    private func manage(_ terminal: SharedTerminal, title: String?) {
        defer { password = "" }
        guard let stream, let starter, let inputEpoch, management == nil else { return }
        let generation = attempt
        management = Task { [password] in
            defer { if attempt == generation { management = nil } }
            do {
                _ = try await performStart(.manage(terminal, title: title, epoch: inputEpoch),
                                           stream: stream, grant: starter, entered: password)
                guard !Task.isCancelled, generation == attempt else { return }
                if title == nil { closeTab(terminal) }
            } catch {
                guard !Task.isCancelled, generation == attempt else { return }
                if case StartError.busy = error {
                    editError = "The computer is busy. Wait five seconds before trying again."
                } else if case StartError.denied = error {
                    editError = "Check your desktop permissions and remote start password."
                } else {
                    selected = nil
                    restart()
                    editError = "Couldn’t confirm the change. Check the list before trying again. Rename and End session require the updated desktop app."
                }
            }
        }
    }

    private func setControls(_ value: SharedAppControls?) {
        appTyping = false
        confirmStop = false
        controls?.stop()
        controls = value
    }

    private func rememberControl() {
        if let controls { resumeControl = !controls.failed && !controls.busy }
    }

    private func updateGrant(_ epoch: UUID?) {
        guard epoch != inputEpoch else { return }
        setControls(nil)
        resumeControl = false
        inputEpoch = epoch
    }

    private func resetStart() {
        computerStatus = false
        gitReports = [:]
        chatPage = .init()
        browsingFiles = false
        keyboardOpen = false
        frozen = nil
        management?.cancel()
        management = nil
        editingTitle = false
        confirmEnd = false
        startTask?.cancel()
        startTask = nil
        password = ""
        showStart = false
        starter = nil
        startMessage = nil
    }

    private func resizeTerminal(_ cols: Int, _ rows: Int) async throws {
        guard let stream, let inputEpoch, management == nil,
              let item = activeTerminal, launched[item.id] != nil else { throw StartError.unavailable }
        try await stream.resize(cols: cols, rows: rows, epoch: inputEpoch)
    }

    private func startTerminal(_ grant: TerminalStartGrant, action: StartAction = .terminal) {
        defer { password = "" }
        guard let stream, starter == grant, startTask == nil, operation == nil else { return }
        startMessage = nil
        startTask = Task { [password] in
            defer { if starter == grant { startTask = nil } }
            do {
                if case .project = action, let deadline = workspace.nextProjectRequest {
                    try await Task.sleep(until: deadline, clock: .continuous)
                }
                guard !Task.isCancelled, starter == grant else { return }
                let result = try await performStart(action, stream: stream, grant: grant, entered: password)
                guard !Task.isCancelled, starter == grant else { return }
                workspace.nextProjectRequest = ContinuousClock.now.advanced(by: .milliseconds(5200))
                if case .project(let query) = action, !query.launch {
                    if query.op == .codex {
                        guard result.count == 2, result.first == "done", let computer else { throw StartError.invalid }
                        let token = try ProjectItem(line: result[1])
                        guard token.id != ProjectQuery.root, token.title != ProjectQuery.root,
                              UUID(uuidString: token.title)?.wireID == token.title,
                              query.argument.isEmpty || query.argument == token.title else { throw StartError.invalid }
                        let title = chatPage.rows.first { $0.id == token.title }?.title
                            ?? projectPage.rows.first { $0.id == query.id }?.title ?? "New chat"
                        nativeChat = NativeChatTarget(id: "C:" + token.id, project: query.id,
                                                      host: computer.name, title: title)
                    } else if query.op == .results {
                        guard result.count == 2, result.first == "done" else { throw StartError.invalid }
                        let token = try ProjectItem(line: result[1])
                        guard token.title == "Results" else { throw StartError.invalid }
                        gallery = ResultScope(id: "P:" + token.id)
                    } else if query.op == .overview {
                        guard let computer else { throw StartError.invalid }
                        let overview = try ProjectOverview(result, project: query.id, on: computer.id,
                            sources: sources ?? [], previous: workspace.projectVisits[computer.id] ?? [])
                        gitReports[query.id] = overview.git
                        workspace.projectVisits[computer.id] = overview.visits
                        chatPage = overview.chats
                        if !chatPage.loaded { startMessage = "Chats unavailable. Check Codex on the computer." }
                    } else if query.git {
                        let report = try ProjectGitReport(result, for: query)
                        gitReports[query.id] = report
                        if let computer, let link = report.link {
                            workspace.gitLinks[computer.id, default: [:]][query.id] = link
                        }
                    } else if query.op == .sessions, let computer {
                        let visits = try ProjectVisit.refreshed(result, project: query.id, on: computer.id,
                            sources: sources ?? [], previous: workspace.projectVisits[computer.id] ?? [])
                        workspace.projectVisits[computer.id] = visits
                        if !visits.contains(where: { $0.project == query.id && $0.terminal(on: computer.id, in: sources ?? []) != nil }) {
                            startMessage = "No active sessions are shared for this project."
                        }
                    } else if query.op == .chats {
                        try chatPage.apply(result, query)
                    } else if let computer {
                        try projectPage.apply(result, query)
                        retriedDirectory = false
                        catalogRevision = UUID()
                        workspace.projectNames[computer.id] = projectPage.rows
                    }
                    return
                }
                guard let id = result.first else { throw StartError.invalid }
                // The relay can publish the new session before or after its signed result.
                for _ in 0..<50 {
                    guard !Task.isCancelled, starter == grant else { return }
                    if let terminal = sources?.first(where: { $0.sessionId == id }) {
                        if case .project(let query) = action, let computer {
                            guard terminal.sourceDeviceId == computer.id.wireID else { throw StartError.invalid }
                            let existing = workspace.projectVisits[computer.id, default: []]
                            let previous = existing.first { $0.session == id && $0.project == query.id }
                            let chat = query.op == .resume ? query.argument : previous?.chat
                            let label = chatPage.rows.first { $0.id == chat }?.title ?? previous?.title
                            let visit = ProjectVisit(project: query.id, session: id, chat: chat,
                                title: label ?? (query.op == .shell ? "Terminal" : "Codex"), shell: query.op == .shell)
                            workspace.projectVisits[computer.id] = [visit] + Array(existing.filter { $0.session != id }.prefix(49))
                        }
                        chatPage = .init()
                        launched[terminal.id] = terminal
                        selected = .terminal(terminal)
                        restart()
                        return
                    }
                    try await Task.sleep(for: .milliseconds(100))
                }
                startMessage = "Terminal started. Open it when it appears in the list."
            } catch {
                guard !Task.isCancelled, starter == grant else { return }
                if case .project(let query) = action, query.op == .overview {
                    switch error {
                    case StartError.denied: startMessage = "Project access refused. Check the password and desktop settings."
                    case StartError.busy: startMessage = "The computer is busy. Try again shortly."
                    default: startMessage = "Overview unavailable. Update Ultima on the computer or load each section separately."
                    }
                    return
                }
                if case .project(let query) = action, query.git {
                    switch error {
                    case StartError.denied: startMessage = "Git access refused. Check the password and desktop settings."
                    case StartError.busy: startMessage = "The computer is busy. Try again shortly."
                    default: startMessage = "Couldn’t confirm the Git result. Check status and update Ultima on the computer."
                    }
                    return
                }
                switch error {
                case StartError.projectActive: startMessage = "This chat is open in another terminal. Ask the host to share it."
                case StartError.projectUnavailable: startMessage = "Check the folder, selected chat and Codex installation on the computer."
                case StartError.limit: startMessage = "Six terminals are open. Close one on the computer first."
                case StartError.busy: startMessage = "The computer is busy. Try again in a few seconds."
                case StartError.denied: startMessage = "Start refused. Check the password and desktop settings."
                default:
                    if case .project(let query) = action, !query.launch {
                        startMessage = "Couldn’t load the result. Check the connection to the computer and try again."
                    } else {
                        startMessage = "Couldn’t confirm the start. Check the terminal list before trying again."
                    }
                }
            }
        }
    }

    private func connectionChanged() {
        let uncertain = interrupted || management != nil || startTask != nil || operation != nil || controls?.busy == true
        restart(preservingLayout: true)
        if uncertain {
            resumeControl = false
            interrupted = true
            failure = "Connection interrupted. Check the computer before repeating the action."
        }
    }

    private func restart(preservingLayout: Bool = false) {
        if !preservingLayout { watched = nil }
        if preservingLayout {
            rememberControl()
        } else {
            layout = ViewerLayout()
            following = true
            resumeControl = false
            workspace.remember(nil, computer: computer?.id)
        }
        retryNumber = 0
        latency = nil
        interrupted = false
        editingTitle = false
        tabName = ""
        resetStart()
        resetEmulators()
        setControls(nil)
        player = nil
        apps = []
        stream = nil
        inputEpoch = nil
        screen = nil
        sources = nil
        failure = nil
        reconnecting = preservingLayout && selected != nil
        attempt = UUID()
    }

    private func resetEmulators() {
        emulatorTask?.cancel()
        emulatorTask = nil
        emulatorGrant = nil
        stopTarget = nil
        confirmStop = false
        devices = nil
        emulatorMessage = nil
        operation = nil
    }

    private func perform(_ action: StartAction) {
        guard let stream, let grant = emulatorGrant, operation == nil else { return }
        operation = action
        emulatorMessage = nil
        if action == .list { devices = nil }
        emulatorTask = Task {
            defer {
                if grant == emulatorGrant {
                    operation = nil
                    emulatorTask = nil
                }
            }
            do {
                let names = try await stream.perform(action, grant: grant)
                guard !Task.isCancelled, grant == emulatorGrant else { return }
                switch action {
                case .terminal, .manage, .project, .computer: return
                case .list: devices = names
                case .start(let name, _):
                    emulatorMessage = "\(name) is ready. Open it in Shared apps when the computer shares it."
                case .stop:
                    selected = nil
                    restart()
                }
            } catch {
                guard !Task.isCancelled, grant == emulatorGrant else { return }
                switch error {
                case StartError.busy: emulatorMessage = "The computer is busy. Try again shortly."
                case StartError.denied: emulatorMessage = "The computer declined the request. Check sharing permissions."
                default:
                    emulatorMessage = action == .list
                        ? "Couldn’t load saved devices. Check emulator access on the computer."
                        : "Couldn’t confirm the result. Check the computer before trying again."
                }
            }
        }
    }

    private var emulatorSection: some View {
        Section("Android emulators") {
            Button {
                perform(.list)
            } label: {
                Label(devices == nil ? "List saved devices" : "Refresh saved devices", systemImage: "arrow.clockwise")
            }.disabled(operation != nil)
            if let devices {
                if devices.isEmpty { Text("No saved devices").foregroundStyle(.secondary) }
                ForEach(devices, id: \.self) { name in
                    if let app = apps.first(where: { $0.title == name && $0.isEmulator }) {
                        Button {
                            selected = .app(app)
                            restart()
                        } label: {
                            Label("View \(name)", systemImage: "play.rectangle")
                        }
                    } else {
                        Menu {
                            Button("Start with window") { perform(.start(name, headless: false)) }
                            Button("Start without window") { perform(.start(name, headless: true)) }
                        } label: {
                            HStack {
                                Label(name, systemImage: "smartphone")
                                Spacer()
                                Text("Start").font(.subheadline)
                            }
                        }.disabled(operation != nil)
                    }
                }
            }
            if let operation {
                HStack {
                    ProgressView()
                    Text(operation == .list ? "Loading devices…" : "Starting emulator…")
                }
            }
            if let emulatorMessage { Text(emulatorMessage).font(.footnote) }
        }
    }

    private func directory(_ terminals: [SharedTerminal]) -> some View {
        List {
            Section {
                HStack {
                    Label("Paired computer", systemImage: "lock.shield").foregroundStyle(.secondary)
                    Spacer()
                    Label("Relay connected", systemImage: "checkmark.circle")
                        .font(.caption).foregroundStyle(.green)
                }
                if let computer {
                    Button {
                        workspace.openProjects(on: computer.id)
                    } label: { Label("Projects", systemImage: "folder") }
                    .disabled(operation != nil)
                }
                if let starter {
                    if starter.password, let stream {
                        Button { computerStatus = true } label: {
                            Label("Computer status", systemImage: "gauge.with.dots.needle.67percent")
                        }
                        .disabled(operation != nil || startTask != nil)
                        .sheet(isPresented: $computerStatus) {
                            ComputerPanel(name: computer?.name ?? "Computer", needsPassword: needsPassword) { action, secret in
                                try await performStart(action, stream: stream, grant: starter, entered: secret)
                            }
                            .id(starter.id)
                        }
                    }
                    if startTask != nil {
                        ProgressView("Starting terminal…")
                    } else {
                        Button {
                            password = ""
                            showStart = true
                        } label: {
                            Label("New terminal", systemImage: "plus.rectangle")
                        }
                        .disabled(operation != nil)
                        .accessibilityIdentifier("newTerminal")
                        .alert("New terminal on \(computer?.name ?? "this computer")?", isPresented: $showStart) {
                            editPassword
                            Button("Start") { startTerminal(starter) }
                                .disabled(invalidPassword)
                            Button("Cancel", role: .cancel) { password = "" }
                        } message: {
                            Text(needsPassword ? "Ultima remembers this password until you quit. Five wrong attempts disable remote starts." :
                                "This opens a shell on the computer. It stays open when you leave the viewer.")
                        }
                    }
                } else {
                    Text("Remote start is unavailable. Check that Ultima is online on the computer. In desktop settings, enable terminal sharing, typing and “Let my devices start terminals on this computer”.")
                        .font(.footnote).foregroundStyle(.secondary)
                }
                if let startMessage { Text(startMessage).font(.footnote) }
                if terminals.isEmpty && apps.isEmpty {
                    ContentUnavailableView("No shared terminals", systemImage: "terminal",
                        description: Text(starter == nil ? "Share an existing terminal from the computer." : "Choose New terminal to open a shell."))
                }
                ForEach(terminals) { terminal in
                    Button {
                        selected = .terminal(terminal)
                        restart()
                    } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "terminal.fill").font(.title2).foregroundStyle(Color.brand)
                            VStack(alignment: .leading) {
                                Text(terminal.title).font(.headline)
                                if workspace.history.tabs.contains(where: { $0.id == terminal.id }) {
                                    Label("Open tab", systemImage: "rectangle.on.rectangle").font(.caption).foregroundStyle(Color.brand)
                                }
                                Text(terminal.input == true ? "Typing allowed" : "View only").font(.caption)
                                Text("\(terminal.sourceName) · \(terminal.cols) × \(terminal.rows)")
                                    .font(.subheadline).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right").foregroundStyle(.tertiary)
                        }.contentShape(Rectangle())
                    }.buttonStyle(.plain).accessibilityIdentifier("sharedTerminal")
                    .swipeActions {
                        if workspace.history.tabs.contains(where: { $0.id == terminal.id }) {
                            Button("Close tab") { workspace.history.withdrawn(terminal) }.tint(.orange)
                        }
                    }
                }
            } footer: {
                Text("Closing the viewer leaves the app or terminal running on the computer.")
            }
            if emulatorGrant != nil { emulatorSection }
            if !apps.isEmpty {
                Section("Shared apps") {
                    ForEach(apps) { app in
                        Button {
                            selected = .app(app)
                            restart()
                        } label: {
                            Label {
                                VStack(alignment: .leading) {
                                    Text(app.title).font(.headline)
                                    Text(app.control == true ? "Control allowed" : "View only").font(.caption)
                                    Text("\(app.width) × \(app.height)").foregroundStyle(.secondary)
                                }
                            } icon: { Image(systemName: "rectangle.on.rectangle").foregroundStyle(Color.brand) }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(Rectangle())
                        }.buttonStyle(.plain).accessibilityIdentifier("sharedApp")
                    }
                }
            }
        }
    }

    private func connect(_ generation: UUID) async {
        var retries = 0
        var recovery = ViewerRecovery()
        while !Task.isCancelled && generation == attempt {
            do {
                let current = TerminalStream()
                stream = current
                try await current.run(computerID: computer?.id, selected: selected) { event in
                    guard generation == attempt, stream === current, !Task.isCancelled else { return }
                    switch event {
                    case .route(let label):
                        route = label
                    case .latency(let sample):
                        latency = sample
                    case .emulators(let grant, let target):
                        if grant != emulatorGrant {
                            resetEmulators()
                            emulatorGrant = grant
                        }
                        if stopTarget != target { confirmStop = false }
                        stopTarget = target
                    case .control(let epoch):
                        updateGrant(epoch)
                    case .video(let packet, let epoch):
                        let restoring = player == nil && resumeControl
                        updateGrant(epoch)
                        let view = player ?? VideoPlayerView()
                        try view.display(packet)
                        if pictureSize != view.picture { pictureSize = view.picture }
                        if player == nil {
                            player = view
                            reconnecting = false
                            resumeControl = false
                            if case .app(let app) = selected {
                                workspace.history.viewed(app, verifiedID: computer?.id)
                                workspace.remember(.app(app), computer: computer?.id)
                            }
                            if restoring, let epoch {
                                setControls(SharedAppControls(stream: current, epoch: epoch))
                            }
                        }
                    case .sessions(let list, let grant):
                        if starter != grant {
                            workspace.startPasswords.update(from: starter, to: grant)
                            resetStart()
                            starter = grant
                        }
                        sources = list
                        workspace.history.reconcile(list, computer: computer?.id)
                    case .directory(let list, let shares, let grant):
                        if starter != grant {
                            workspace.startPasswords.update(from: starter, to: grant)
                            let interrupted = startTask != nil
                            resetStart()
                            starter = grant
                            if interrupted { startMessage = "Access changed. Check the terminal list before trying again." }
                        }
                        reconnecting = false
                        apps = shares
                        workspace.history.reconcileApps(shares, computer: computer?.id)
                        sources = list
                        workspace.history.reconcile(list, computer: computer?.id)
                    case .screen(let value, let epoch):
                        inputEpoch = epoch
                        if screen == nil, case .terminal(let terminal) = selected {
                            reconnecting = false
                            let item = activeTerminal ?? terminal
                            workspace.history.viewed(item, verifiedID: computer?.id)
                            workspace.remember(.terminal(item), computer: computer?.id)
                        }
                        if value.notificationCount > (screen?.notificationCount ?? 0),
                           phase == .active, UltimaAlerts.shared.codexTurns,
                           let terminal = activeTerminal, isProjectCodex(terminal),
                           !UltimaAlerts.shared.watching(terminal.sessionId) {
                            UltimaAlerts.shared.post("Codex finished a turn.")
                        }
                        if let success = watched?.result(in: value.recentLines) {
                            watched = nil
                            if UltimaAlerts.shared.commands {
                                UltimaAlerts.shared.post(success ? "Command finished successfully." : "Command finished with an error.")
                            }
                        }
                        screen = value
                    }
                }
                return
            } catch {
                guard generation == attempt, !Task.isCancelled else { return }
                if player != nil || screen != nil || (selected == nil && sources != nil) {
                    recovery.connected()
                }
                latency = nil
                rememberControl()
                let wasStopping = operation != nil && selected?.isVideo == true
                let pending = management != nil || startTask != nil || operation != nil || controls?.busy == true
                resetStart()
                resetEmulators()
                setControls(nil)
                player = nil
                apps = []
                stream = nil
                inputEpoch = nil
                screen = nil
                sources = nil
                if let delay = recovery.nextDelay(for: error, operationPending: pending) {
                    retryNumber = recovery.failures
                    reconnecting = true
                    do { try await Task.sleep(for: delay) } catch { return }
                    guard generation == attempt, !Task.isCancelled else { return }
                    continue
                }
                if !pending, error as? StreamError == .gap, retries < 2 {
                    retries += 1
                    retryNumber = retries
                    reconnecting = true
                    continue
                }
                resumeControl = false
                reconnecting = false
                switch error {
                case is URLError where pending, StreamError.timeout where pending, StreamError.gap where pending:
                    interrupted = true
                    failure = "Connection interrupted. Check the computer before repeating the action."
                case StreamError.unpaired, StreamError.unverified, PairingError.revoked, PairingError.identity, PairingError.changed:
                    watched = nil
                    selected = nil
                    if let computer {
                        workspace.history.forgetComputer(computer.id)
                        workspace.remember(nil, computer: computer.id)
                        await workspace.refresh()
                    }
                    guard generation == attempt, !Task.isCancelled else { return }
                    failure = computer == nil ? "Pair and verify a computer using + on Home first."
                        : "Go to Home and verify this computer again before reconnecting."
                case StreamError.inputRefused:
                    failure = "The computer refused input. Reconnect to check access. No input will be retried."
                case StreamError.withdrawn:
                    watched = nil
                    workspace.remember(nil, computer: computer?.id)
                    if case .app(let app) = selected { workspace.history.withdrawnApp(app) }
                    if case .terminal(let terminal) = selected { workspace.history.withdrawn(terminal) }
                    failure = wasStopping
                        ? "Sharing ended before the stop was confirmed. Check the computer."
                        : "This stream is no longer shared with your iPhone."
                case StreamError.timeout, StreamError.gap:
                    failure = "The stream was interrupted. Reconnect for a fresh screen."
                case let error as PairingError: failure = error.rawValue
                case let error as URLError: failure = ViewerRecovery.message(error)
                default: failure = "Unable to verify the encrypted stream."
                }
                return
            }
        }
    }
}

// Keep the viewer mounted so toggling full screen preserves the live stream and drafts.
private struct FullScreenControls: View {
    let isApp: Bool
    let canType: Bool
    @Binding var typing: Bool
    @Binding var showZoom: Bool
    let exit: () -> Void
    @State private var leading = false

    var body: some View {
        HStack(spacing: 0) {
            if isApp && !typing {
                if canType {
                    Button("Show keyboard", systemImage: "keyboard") { typing = true }
                }
                Button(showZoom ? "Hide zoom controls" : "Show zoom controls",
                       systemImage: showZoom ? "minus.circle" : "plus.magnifyingglass") {
                    showZoom.toggle()
                }
            }
            Button("Exit full screen", systemImage: "arrow.down.right.and.arrow.up.left", action: exit)
        }
        .labelStyle(.iconOnly)
        .buttonStyle(TerminalKeyStyle())
        .font(.body.weight(.medium))
        .foregroundStyle(.white)
        .frame(width: isApp && !typing ? (canType ? 132 : 88) : 44, height: 44)
        .background(.black.opacity(0.65), in: Capsule())
        .simultaneousGesture(DragGesture(minimumDistance: 16).onEnded {
            leading = $0.translation.width < 0
        })
        .padding(6)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: leading ? .topLeading : .topTrailing)
    }
}

private struct SharedAppViewer: View {
    let player: VideoPlayerView
    let picture: CGSize
    let controls: SharedAppControls?
    let typing: Bool
    let showTools: Bool
    let desktop: Bool
    @Binding var mode: ViewerLayout.InputMode
    @Binding var zoom: CGFloat
    @Binding var pan: CGSize
    @State private var pointer = CGPoint(x: 0.5, y: 0.5)
    @State private var moving = false
    @State private var holding = false
    @State private var size = CGSize.zero
    @GestureState private var gestureRegion: SharedAppViewport?

    var body: some View {
        VStack(spacing: 0) {
            let local = moving || controls == nil
            let viewport = gestureRegion ?? region(size)
            ZStack {
                Color.black
                SharedAppDisplay(player: player, controls: local || mode != .touch ? nil : controls,
                                 viewport: viewport, size: size, pan: $pan, holding: $holding)
                    .frame(width: viewport.frame.width, height: viewport.frame.height)
                    .position(x: viewport.frame.midX, y: viewport.frame.midY)
                    .allowsHitTesting(!local && mode == .touch)
                if mode != .touch, !local, let controls {
                    RemoteTrackpad(controls: controls, frame: viewport.frame, scrollOnly: mode == .scroll, pointer: $pointer)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .id(mode)
                        .id(controls.epoch)
                    if mode == .trackpad {
                        Image(systemName: "plus.circle.fill")
                            .font(.title2).foregroundStyle(.white, .black)
                            .position(x: viewport.frame.minX + viewport.frame.width * pointer.x,
                                      y: viewport.frame.minY + viewport.frame.height * pointer.y)
                            .allowsHitTesting(false)
                    }
                }
                if local {
                    Color.clear.contentShape(Rectangle())
                        .gesture(navigation)
                }
            }
            .clipped()
            .contentShape(Rectangle())
            .overlay(alignment: .bottomLeading) {
                if desktop, let controls, !controls.failed, !moving, !typing, !showTools {
                    Menu {
                        ForEach(ViewerLayout.InputMode.allCases, id: \.self) { item in
                            Button(item.rawValue) { mode = item }
                        }
                    } label: {
                        Label(mode.rawValue, systemImage: "chevron.up.chevron.down")
                            .font(.subheadline.bold()).padding(.horizontal, 12).frame(height: 44)
                            .foregroundStyle(.white).background(.black.opacity(0.65), in: Capsule())
                    }
                    .disabled(holding || controls.touching).padding(6)
                }
            }
            .onGeometryChange(for: CGSize.self) { $0.size } action: { newSize in
                size = newSize
                apply(region(newSize))
            }
            if showTools, desktop, let controls, !controls.failed, !typing {
                Picker("Desktop input", selection: $mode) {
                    ForEach(ViewerLayout.InputMode.allCases, id: \.self) { item in
                        Text(item.rawValue).tag(item)
                    }
                }
                .pickerStyle(.segmented)
                .padding(.horizontal, 10).frame(height: 44).background(.bar)
                .disabled(moving || holding || controls.touching)
            }
            if showTools && !typing {
                HStack(spacing: 6) {
                    Button("Zoom out", systemImage: "minus.magnifyingglass") {
                        apply(region(size, factor: 1 / 1.5))
                    }.disabled(zoom <= 1)
                    Text(viewport.scale, format: .percent.precision(.fractionLength(0)))
                        .monospacedDigit().frame(minWidth: 48)
                    Button("Zoom in", systemImage: "plus.magnifyingglass") {
                        apply(region(size, factor: 1.5))
                    }.disabled(zoom >= SharedAppViewport.maximum)
                    Button("Fit") { apply(SharedAppViewport(picture: picture, size: size)) }
                        .disabled(zoom <= 1)
                    if controls != nil {
                        Button(holding ? "Panning" : moving ? "Done" : "Pan") { moving.toggle() }
                            .accessibilityHint("When zoomed in, you can also hold and drag the image.")
                    }
                }
                .disabled(holding || controls?.touching == true)
                .labelStyle(.iconOnly).buttonStyle(.bordered).controlSize(.small)
                .frame(maxWidth: .infinity, minHeight: 44).background(.bar)
            }
        }
        .sensoryFeedback(.impact(weight: .light), trigger: holding) { _, active in active }
        .onChange(of: controls?.epoch) { moving = false; holding = false }
        .onChange(of: mode) { pointer = centeredPointer }
        .onChange(of: region(size).frame) { pointer = centeredPointer }
        .onChange(of: typing) { moving = false }
        .onChange(of: showTools) { moving = false }
        .onChange(of: picture) { pan = .zero }
    }

    private var navigation: some Gesture {
        MagnifyGesture().simultaneously(with: DragGesture())
            .updating($gestureRegion) { value, state, _ in
                state = navigationRegion(value.first, value.second)
            }
            .onEnded { apply(navigationRegion($0.first, $0.second)) }
    }

    private var centeredPointer: CGPoint {
        let frame = region(size).frame
        guard !frame.isEmpty else { return CGPoint(x: 0.5, y: 0.5) }
        return CGPoint(x: (size.width / 2 - frame.minX) / frame.width,
                       y: (size.height / 2 - frame.minY) / frame.height)
    }

    private func navigationRegion(_ pinch: MagnifyGesture.Value?, _ drag: DragGesture.Value?) -> SharedAppViewport {
        guard let pinch else { return region(size, translation: drag?.translation ?? .zero) }
        let factor = min(SharedAppViewport.maximum, max(1, zoom * pinch.magnification)) / zoom
        // Keep the content beneath the pinch center in place.
        let shift = CGSize(width: (pinch.startAnchor.x - 0.5) * size.width * (1 - factor),
                           height: (pinch.startAnchor.y - 0.5) * size.height * (1 - factor))
        return region(size, factor: factor, translation: shift)
    }

    private func region(_ size: CGSize, factor: CGFloat = 1, translation: CGSize = .zero) -> SharedAppViewport {
        let scale = min(SharedAppViewport.maximum, max(1, zoom * factor))
        return SharedAppViewport(picture: picture, size: size, zoom: scale,
            pan: CGSize(width: pan.width * scale / zoom + translation.width,
                        height: pan.height * scale / zoom + translation.height))
    }

    private func apply(_ viewport: SharedAppViewport) {
        zoom = viewport.scale
        pan = viewport.offset
    }
}

private struct SharedAppDisplay: UIViewRepresentable {
    let player: VideoPlayerView
    let controls: SharedAppControls?
    let viewport: SharedAppViewport
    let size: CGSize
    @Binding var pan: CGSize
    @Binding var holding: Bool

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func makeUIView(context: Context) -> VideoPlayerView {
        player.addGestureRecognizer(context.coordinator.hold)
        return player
    }

    func updateUIView(_ uiView: VideoPlayerView, context: Context) {
        uiView.controls = controls
        context.coordinator.display = self
        context.coordinator.hold.isEnabled = controls != nil && viewport.scale > 1
    }

    @MainActor
    final class Coordinator: NSObject {
        var display: SharedAppDisplay
        private var start = CGPoint.zero
        private var initial = CGSize.zero
        lazy var hold: UILongPressGestureRecognizer = {
            let gesture = UILongPressGestureRecognizer(target: self, action: #selector(handleHold))
            gesture.minimumPressDuration = 0.20
            gesture.allowableMovement = 9
            // UIKit releases taps and swipes to the player when the hold fails.
            // A successful hold must never send even a touch-down to the remote app.
            gesture.delaysTouchesBegan = true
            return gesture
        }()

        init(_ display: SharedAppDisplay) { self.display = display }

        @objc private func handleHold(_ gesture: UILongPressGestureRecognizer) {
            // The player moves under the finger, so measure in fixed window coordinates.
            let location = gesture.location(in: nil)
            switch gesture.state {
            case .began:
                start = location
                initial = display.viewport.offset
                display.holding = true
            case .changed, .ended:
                let offset = CGSize(width: initial.width + location.x - start.x,
                                    height: initial.height + location.y - start.y)
                display.pan = SharedAppViewport(picture: display.player.picture, size: display.size,
                                                zoom: display.viewport.scale, pan: offset).offset
                if gesture.state == .ended { display.holding = false }
            default:
                display.holding = false
            }
        }
    }

    static func dismantleUIView(_ uiView: VideoPlayerView, coordinator: Coordinator) {
        uiView.removeGestureRecognizer(coordinator.hold)
        uiView.displayLayer.sampleBufferRenderer.flush(removingDisplayedImage: true)
    }
}

private final class VideoPlayerView: UIView {
    override class var layerClass: AnyClass { AVSampleBufferDisplayLayer.self }
    var displayLayer: AVSampleBufferDisplayLayer { layer as! AVSampleBufferDisplayLayer }
    private var video = SharedAppVideo()
    weak var controls: SharedAppControls? {
        didSet {
            if oldValue !== controls { point = nil }
        }
    }
    private(set) var picture = CGSize.zero
    private var point: CGPoint?
    private var startBounds = CGRect.zero

    override func layoutSubviews() {
        super.layoutSubviews()
        if bounds != startBounds { cancelTouch() }
    }

    private func cancelTouch() {
        if let point { controls?.send(.touch(.cancel, point)) }
        point = nil
    }

    private func touch(_ phase: ScreenInput.Phase, _ touches: Set<UITouch>) {
        guard let controls, let touch = touches.first, displayLayer.isReadyForDisplay,
              phase == .down || point != nil,
              let location = SharedAppVideo.position(touch.location(in: self), in: bounds, picture: picture,
                                                     starting: phase == .down) else {
            cancelTouch()
            return
        }
        if phase == .down { startBounds = bounds }
        point = phase == .up ? nil : location
        controls.send(.touch(phase, location))
    }

    override func touchesBegan(_ touches: Set<UITouch>, with event: UIEvent?) { touch(.down, touches) }
    override func touchesMoved(_ touches: Set<UITouch>, with event: UIEvent?) { touch(.move, touches) }
    override func touchesEnded(_ touches: Set<UITouch>, with event: UIEvent?) { touch(.up, touches) }
    override func touchesCancelled(_ touches: Set<UITouch>, with event: UIEvent?) { cancelTouch() }

    func display(_ packet: VideoPacket) throws {
        let renderer = displayLayer.sampleBufferRenderer
        guard renderer.status != .failed, renderer.isReadyForMoreMediaData else { throw StreamError.gap }
        displayLayer.videoGravity = .resizeAspect
        backgroundColor = .black
        let sample = try video.sample(packet.data, keyFrame: packet.keyFrame)
        if let format = CMSampleBufferGetFormatDescription(sample) {
            let size = CMVideoFormatDescriptionGetPresentationDimensions(format, usePixelAspectRatio: true,
                                                                         useCleanAperture: true)
            if size != picture { cancelTouch() }
            picture = size
        }
        renderer.enqueue(sample)
    }
}


private struct ComputerPanel: View {
    let name: String
    let needsPassword: Bool
    let send: @MainActor (StartAction, String) async throws -> [String]
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    @State private var password = ""
    @State private var report: [String] = []
    @State private var pending: ComputerCommand?
    @State private var operation: Task<Void, Never>?
    @State private var message = ""
    @State private var lastRequest: ContinuousClock.Instant?

    private var capabilities: [String] {
        report.count == 12 ? report[11].components(separatedBy: ",") : []
    }

    var body: some View {
        NavigationStack {
            Form {
                Section(name) {
                    if report.count == 12 {
                        LabeledContent("Desktop", value: HostDesktopStatus(capabilities: capabilities).title)
                        if let id = HostDesktopStatus.rustDeskID(in: capabilities),
                           let url = URL(string: "rustdesk://connection/new/\(id)") {
                            Button("Open RustDesk · \(id)", systemImage: "arrow.up.forward.app") {
                                password = ""
                                message = ""
                                openURL(url) { opened in
                                    if !opened { message = "Open RustDesk manually and enter ID \(id)." }
                                }
                            }.disabled(operation != nil)
                            Text("Verify the ID before signing in. The physical screen will be visible.")
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                        let minutes = (UInt64(report[1]) ?? 0) / 60
                        LabeledContent("Uptime", value: "\(minutes / 60)h \(minutes % 60)m")
                        LabeledContent("CPU", value: "\(report[2])%")
                        LabeledContent("RAM", value: "\(report[3]) / \(report[4]) MiB")
                        LabeledContent("Free space", value: "\((UInt64(report[5]) ?? 0) / 1024) GiB")
                        LabeledContent("Server", value: report[6])
                        LabeledContent("PostgreSQL", value: report[7])
                        LabeledContent("Amnezia", value: report[8])
                        LabeledContent("VPN bridge", value: report[9])
                        LabeledContent("Watchdog", value: report[10])
                        LabeledContent("Terminal host", value: "Connected")
                    }
                    if needsPassword { SecureField("Remote Start password", text: $password) }
                    if operation != nil { ProgressView() }
                    else {
                        Button(report.isEmpty ? "Check status" : "Refresh") { request(.status) }
                            .disabled(needsPassword && password.isEmpty)
                    }
                    if !message.isEmpty { Text(message).font(.footnote) }
                }
                if report.count == 12 {
                    ForEach(ComputerCommand.allCases, id: \.rawValue) { command in
                        if command.available(in: capabilities) {
                            Button(command.title, role: .destructive) { password = ""; pending = command }
                                .disabled(operation != nil)
                        }
                    }
                }
            }
            .navigationTitle("Computer status")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { Button("Done") { dismiss() } }
            .alert("\(pending?.title ?? "Confirm") on \(name)?", isPresented: Binding(
                get: { pending != nil }, set: { if !$0 { pending = nil } }), presenting: pending) { command in
                    SecureField("Remote Start password", text: $password)
                    Button(command.title, role: .destructive) { request(command) }.disabled(password.isEmpty)
                    Button("Cancel", role: .cancel) { password = "" }
                } message: { command in
                    if command == .lockDesktop {
                        Text("Lock the physical screen and keep apps running. Enter the Remote Start password again to confirm.")
                    } else {
                        Text("This may interrupt sessions and lose unsaved work. Enter the password again to confirm.")
                    }
                }
            .onAppear { if !needsPassword && report.isEmpty { request(.status) } }
            .onDisappear { operation?.cancel(); password = "" }
        }
    }

    private func request(_ command: ComputerCommand) {
        guard operation == nil, command == .status || (!password.isEmpty && command.available(in: capabilities)) else { return }
        let token = command == .status ? ProjectQuery.root : report[0]
        message = ""
        operation = Task { @MainActor [password] in
            defer { operation = nil }
            do {
                if let lastRequest { try await Task.sleep(until: lastRequest + .milliseconds(5100), clock: .continuous) }
                try Task.checkCancellation()
                let result = try await send(.computer(command, token), password)
                lastRequest = .now
                report = command == .status ? result : []
                if command == .lockDesktop { message = "Lock requested. Refresh to check the desktop." }
                else if command != .status { message = "Command scheduled. The computer may disconnect." }
            } catch StartError.denied {
                report = []
                message = "Check your Remote Start password and permissions."
            } catch {
                report = []
                message = "No confirmation. Check host settings and refresh before trying again."
            }
        }
        password = ""
    }
}
