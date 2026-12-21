import SwiftUI
import Network
import UserNotifications

enum Computer: CaseIterable, Identifiable {
    case workstation, laptop
    var id: Self { self }
    var name: String { self == .workstation ? "Workstation" : "MacBook Air" }
    var icon: String { self == .workstation ? "desktopcomputer" : "laptopcomputer" }
    var app: String { self == .workstation ? "Telegram" : "Google Chrome" }
}

struct Session: Hashable {
    enum Stream: String {
        case shell = "UltimaApp"
        case logs = "Server logs"
    }
    let computer: Computer
    let stream: Stream
}

@Observable @MainActor
final class Demo {
    var computer = Computer.workstation
    var offline: Set<Computer> = []
    var sharing: Set<Computer> = Set(Computer.allCases)
    var empty = false
    var homePath: [Session] = []
    var remotePath: [Session] = []
    var history: [Session: [String]] = [:]
    var drafts: [Session: String] = [:]
    var shell: Session { Session(computer: computer, stream: .shell) }

    func select(_ device: Computer) {
        computer = device
        homePath.removeAll()
        remotePath.removeAll()
    }

    func send(_ session: Session) {
        guard session.stream == .shell, let line = drafts[session], !line.isEmpty else { return }
        history[session, default: []].append(line)
        drafts[session] = ""
    }
}

@Observable @MainActor
final class Workspace {
    enum Tab { case home, tasks, projects, remote, inbox }
    var tab = Tab.home
    private(set) var board: TaskBoardStore?
    private(set) var boardIssue: String?

    func signedOut() {
        clearSessions()
        board?.invalidate()
        board = nil
        boardIssue = nil
    }

    private func loadBoard(_ account: Enrollment?, verified: Bool = false) {
        let owner = account?.identity.accountId.wireID ?? "demo"
        let device = account?.identity.deviceId.wireID ?? "demo"
        let defaults = UserDefaults.standard
        if defaults.string(forKey: TaskBoardStore.blockedDeviceKey) == device {
            guard verified else {
                signedOut()
                boardIssue = "Verify device access on Home to reopen tasks."
                return
            }
            defaults.removeObject(forKey: TaskBoardStore.blockedDeviceKey)
        }
        guard board?.state.device != device || board?.state.account != owner || board?.active != true else { return }
        signedOut()
        do {
            board = try TaskBoardStore(account: owner, device: device, temporary: account == nil)
            board?.reconcileReminders()
        } catch { boardIssue = "Couldn’t open tasks. Unlock iPhone and retry from Home." }
    }
    var startPasswords = RemoteStartPasswords()
    var projectNames: [UUID: [ProjectItem]] = [:]
    var gitLinks: [UUID: [String: ProjectLink]] = [:]
    var projectVisits: [UUID: [ProjectVisit]] = [:]
    var projectHost: UUID?
    var requestedGallery: (host: UUID, project: ProjectItem)?
    var nextProjectRequest: ContinuousClock.Instant?
    var history = TerminalHistory()
    private(set) var requested: ViewerTarget?

    func clearSessions() {
        startPasswords = RemoteStartPasswords()
        projectNames = [:]
        requestedGallery = nil
        gitLinks = [:]
        projectVisits = [:]
        projectHost = nil
        nextProjectRequest = nil
        history = TerminalHistory()
        requested = nil
        computerID = nil
    }

    func forgetSession(_ target: ViewerTarget) {
        history.forget(target)
        if requested?.id == target.id { requested = nil }
    }

    func resumeSession(_ target: ViewerTarget) {
        guard case .connected(let directory) = status,
              let current = history.verifiedSession(target, in: directory),
              let host = UUID(uuidString: current.sourceDeviceId) else { return }
        projectHost = nil
        computerID = host
        requested = current
        tab = .remote
    }

    func disconnectViewer() {
        projectHost = nil
        requested = nil
        computerID = nil
        tab = .home
    }

    func remember(_ target: ViewerTarget?, computer: UUID?) {
        guard let computer, computer == computerID || computerID == nil else { return }
        guard let target else { requested = nil; return }
        guard target.sourceDeviceId == computer.wireID else { return }
        computerID = computer
        requested = target
    }

    private(set) var computerID: UUID?
    var verifying: AccountDevice?

    func openProjects(on computer: UUID, results: ProjectItem? = nil) {
        requestedGallery = results.map { (computer, $0) }
        projectHost = computer
        tab = .projects
    }

    func openRemote(computer: UUID? = nil, resume: Bool = false) {
        computerID = computer
        requested = resume && history.recent?.sourceDeviceId == computer?.wireID ? history.recent : nil
        tab = .remote
    }

    enum Status {
        case loading
        case demo
        case connected(DeviceDirectory)
        case failed(String)
    }

    private(set) var route = NetworkRoute.checking
    private(set) var directoryWarning: String?

    func monitorNetwork() async {
        let monitor = NWPathMonitor()
        let (paths, updates) = AsyncStream<NetworkRoute>.makeStream(bufferingPolicy: .bufferingNewest(1))
        monitor.pathUpdateHandler = { path in updates.yield(NetworkRoute(path)) }
        monitor.start(queue: DispatchQueue(label: "app.ultima.network"))
        defer { monitor.cancel(); updates.finish() }
        for await path in paths {
            guard !Task.isCancelled else { return }
            if route != path { route = path }
        }
    }

    private let client = PairingClient()
    private var generation = UUID()
    private(set) var status = Status.loading
    var pairing = false

    func invalidate() {
        generation = UUID()
        directoryWarning = nil
        status = .loading
    }

    func refresh() async {
        let request = UUID()
        generation = request
        let result: Status
        var temporary = false
        do {
            let enrollment = try await client.load()
            guard generation == request, !Task.isCancelled else { return }
            loadBoard(enrollment)
            if let enrollment {
                result = .connected(try await client.devices(for: enrollment))
                guard generation == request, !Task.isCancelled else { return }
                loadBoard(enrollment, verified: true)
            } else {
                result = .demo
            }
        } catch let error as URLError {
            temporary = ViewerRecovery.transient(error)
            result = .failed(ViewerRecovery.message(error))
        } catch let error as PairingError {
            result = .failed(error.rawValue)
        } catch DeviceDirectory.DirectoryError.revoked {
            result = .failed(PairingError.revoked.rawValue)
        } catch {
            result = .failed("Could not refresh devices. Check the server and your network.")
        }
        guard !Task.isCancelled, generation == request else { return }
        if case .failed(let reason) = result,
           [PairingError.revoked, .identity, .changed].contains(where: { $0.rawValue == reason }) {
            board?.lock()
            board = nil
            boardIssue = reason
        }
        if temporary, case .connected = status, case .failed(let reason) = result {
            // Keep the selected host through a transient directory outage.
            // TerminalStream independently checks the credential and pinned keys.
            directoryWarning = reason
            return
        }
        directoryWarning = nil
        if case .connected(let directory) = result, case .connected(let previous) = status,
           previous.local.id == directory.local.id {
            history.retainVerified(directory.verifiedIDs)
            startPasswords.retainVerified(directory.verifiedIDs)
            projectVisits = projectVisits.filter { directory.verifiedIDs.contains($0.key) }
            gitLinks = gitLinks.filter { directory.verifiedIDs.contains($0.key) }
            projectNames = projectNames.filter { directory.verifiedIDs.contains($0.key) }
            if let computerID, !directory.verifiedIDs.contains(computerID) { requested = nil }
            if let projectHost, !directory.verifiedIDs.contains(projectHost) { self.projectHost = nil }
        } else {
            clearSessions()
        }
        if case .connected(let directory) = result { UltimaAlerts.shared.observe(directory) }
        status = result
    }
}

@main
struct UltimaApp: App {
    init() { UNUserNotificationCenter.current().delegate = UltimaAlerts.shared }

    var body: some Scene {
        WindowGroup { WorkspaceTabs() }
            .backgroundTask(.appRefresh(UltimaAlerts.refreshID)) {
                await UltimaAlerts.shared.backgroundRefresh()
            }
    }
}

private struct WorkspaceTabs: View {
    @Environment(\.scenePhase) private var phase
    @State private var showingNotifications = false
    private let alerts = UltimaAlerts.shared
    @State private var demo = Demo()
    @State private var workspace = Workspace()

    var body: some View {
        TabView(selection: $workspace.tab) {
            NavigationStack(path: $demo.homePath) {
                Group {
                    switch workspace.status {
                    case .demo:
                        Home().navigationDestination(for: Session.self) { Terminal(session: $0) }
                    case .connected(let directory):
                        DeviceHome(directory: directory)
                    case .loading: ProgressView("Loading devices…")
                    case .failed(let reason): failure(reason)
                    }
                }
                .toolbar {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Notifications", systemImage: "bell") { showingNotifications = true }
                    }
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Pair", systemImage: "plus") { workspace.pairing = true }
                            .accessibilityLabel("Pair device")
                    }
                }
            }
            .tabItem { Label("Home", systemImage: "house") }.tag(Workspace.Tab.home)
            NavigationStack {
                if let board = workspace.board {
                    TaskBoardView(board: board).id(board.state.device)
                } else if let reason = workspace.boardIssue {
                    ContentUnavailableView("Tasks unavailable", systemImage: "lock", description: Text(reason))
                } else {
                    ContentUnavailableView("Tasks unavailable", systemImage: "checkmark.circle",
                                           description: Text("Check your connection on Home."))
                }
            }
            .tabItem { Label("Tasks", systemImage: "checkmark.circle") }.tag(Workspace.Tab.tasks)
            Group {
                switch workspace.status {
                case .connected(let directory):
                    if workspace.tab == .projects {
                        if let id = workspace.projectHost, let computer = directory.computer(id) {
                            LiveTerminals(computer: computer, projects: true).id(id)
                        } else {
                            ProjectComputers(directory: directory)
                        }
                    } else { Color.clear }
                case .loading: ProgressView("Loading devices…")
                case .failed(let reason): failure(reason)
                case .demo:
                    ContentUnavailableView("Pair a computer", systemImage: "folder",
                        description: Text("Pair and verify a computer on Home to open its projects."))
                }
            }
            .tabItem { Label("Projects", systemImage: "folder") }.tag(Workspace.Tab.projects)
            Group {
                switch workspace.status {
                case .demo:
                    NavigationStack(path: $demo.remotePath) {
                        Remote().navigationDestination(for: Session.self) { Terminal(session: $0) }
                    }
                case .connected(let directory):
                    if let computer = directory.computer(workspace.computerID) {
                        if workspace.tab == .remote {
                            LiveTerminals(computer: computer, initial: workspace.requested).id(computer.id)
                        } else { Color.clear }
                    } else {
                        ContentUnavailableView("No verified computer", systemImage: "lock.shield",
                            description: Text("Verify a computer on Home before viewing its terminals."))
                    }
                case .loading: ProgressView("Loading devices…")
                case .failed(let reason): failure(reason)
                }
            }
            .tabItem { Label("Remote", systemImage: "desktopcomputer") }.tag(Workspace.Tab.remote)
            NavigationStack {
                switch workspace.status {
                case .connected(let directory):
                    FilesHome(directory: directory).id(directory.local.id)
                case .loading: ProgressView("Loading devices…")
                case .failed(let reason): failure(reason)
                case .demo:
                    ContentUnavailableView("Pair a device", systemImage: "folder",
                        description: Text("Connect on Home to send and receive files."))
                        .navigationTitle("Files")
                }
            }.tabItem { Label("Files", systemImage: "folder.fill") }.tag(Workspace.Tab.inbox)
        }
        .environment(demo)
        .environment(workspace)
        .tint(.brand)
        .sheet(isPresented: $showingNotifications) { NotificationPreferencesView() }
        .sheet(isPresented: $workspace.pairing, onDismiss: { workspace.verifying = nil }) {
            if let device = workspace.verifying {
                NavigationStack { NumberPairingView(target: device) }
            } else { PairingView().environment(workspace) }
        }
        .onChange(of: workspace.pairing) {
            if workspace.pairing {
                workspace.invalidate()
            }
        }
        .onChange(of: workspace.route) { previous, current in
            if case .available = previous, case .available = current,
               phase == .active, !workspace.pairing, let board = workspace.board {
                Task { await board.sync() }
            }
        }
        .onChange(of: workspace.tab) { _, tab in
            if tab != .projects { workspace.requestedGallery = nil }
            if tab == .home, case .connected = workspace.status {
                Task { await workspace.refresh() }
            }
        }
        .task { await workspace.monitorNetwork() }
        .task(id: phase) {
            if phase == .active {
                await alerts.checkPermission()
                workspace.board?.reconcileReminders()
            }
        }
        .onChange(of: alerts.enabled && alerts.reminders) { workspace.board?.reconcileReminders() }
        .task(id: boardDevice) {
            guard boardDevice != nil, let board = workspace.board else { return }
            while !Task.isCancelled && board.active {
                await board.sync()
                let delay = board.state.refreshInterval(visible: workspace.tab == .tasks,
                                                        lowPower: ProcessInfo.processInfo.isLowPowerModeEnabled)
                do { try await Task.sleep(for: delay, tolerance: .seconds(1)) } catch { return }
            }
        }
        .task(id: inboxDevice) {
            guard let device = inboxDevice else { return }
            while !Task.isCancelled {
                await alerts.checkInbox(device)
                do { try await Task.sleep(for: .seconds(60)) } catch { return }
            }
        }
        .onChange(of: alerts.enabled && alerts.desktops) {
            if case .connected(let directory) = workspace.status { alerts.observe(directory) }
        }
        .task(id: phase == .active && !workspace.pairing ? workspace.route : nil) {
            guard phase == .active, !workspace.pairing, workspace.route != .checking else { return }
            await workspace.refresh()
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
                if case .demo = workspace.status { return }
                if workspace.route.offline { continue }
                if (workspace.tab == .remote || (workspace.tab == .projects && workspace.projectHost != nil)),
                   case .connected = workspace.status {
                    if alerts.enabled && alerts.desktops { await alerts.checkDesktops() }
                    continue
                }
                await workspace.refresh()
                if workspace.tab == .home || workspace.tab == .tasks {
                    await alerts.checkActivity()
                }
            }
        }
    }

    private var boardDevice: String? {
        guard phase == .active, !workspace.pairing, case .available = workspace.route,
              let board = workspace.board, !board.demo, board.active else { return nil }
        return board.state.device + (workspace.tab == .tasks ? "/tasks" : "/idle")
    }

    private var inboxDevice: UUID? {
        guard phase == .active, alerts.enabled, alerts.files, !workspace.pairing, !workspace.route.offline,
              case .connected(let directory) = workspace.status else { return nil }
        return directory.local.id
    }

    private func failure(_ message: String) -> some View {
        ContentUnavailableView {
            Label("Devices unavailable", systemImage: "wifi.exclamationmark")
        } description: {
            Text(message)
        } actions: {
            Button("Retry") { Task { await workspace.refresh() } }.buttonStyle(.borderedProminent)
        }
    }
}
