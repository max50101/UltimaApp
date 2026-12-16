import SwiftUI
import Network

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
    enum Tab { case home, tasks, remote, inbox }
    var tab = Tab.home {
        didSet { if tab != .remote { requested = nil } }
    }
    var history = TerminalHistory()
    private(set) var requested: SharedTerminal?

    private(set) var computerID: UUID?
    var verifying: AccountDevice?

    func openRemote(computer: UUID? = nil, resume: Bool = false) {
        computerID = computer
        requested = resume ? history.last : nil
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
            if let enrollment = try await client.load() {
                result = .connected(try await client.devices(for: enrollment))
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
            if let computerID, !directory.verifiedIDs.contains(computerID) { requested = nil }
        } else {
            computerID = nil
            history = TerminalHistory()
            requested = nil
        }
        status = result
    }
}

@main
struct UltimaApp: App {
    var body: some Scene {
        WindowGroup { WorkspaceTabs() }
    }
}

private struct WorkspaceTabs: View {
    @Environment(\.scenePhase) private var phase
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
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Pair", systemImage: "plus") { workspace.pairing = true }
                            .accessibilityLabel("Pair device")
                    }
                }
            }
            .tabItem { Label("Home", systemImage: "house") }.tag(Workspace.Tab.home)
            placeholder("Tasks", "checkmark.circle").tag(Workspace.Tab.tasks)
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
                    FileInbox(directory: directory).id(directory.local.id)
                case .loading: ProgressView("Loading devices…")
                case .failed(let reason): failure(reason)
                case .demo:
                    ContentUnavailableView("Pair a device", systemImage: "tray",
                        description: Text("Connect on Home to send and receive files."))
                        .navigationTitle("Inbox")
                }
            }.tabItem { Label("Inbox", systemImage: "tray") }.tag(Workspace.Tab.inbox)
        }
        .environment(demo)
        .environment(workspace)
        .tint(.brand)
        .sheet(isPresented: $workspace.pairing, onDismiss: { workspace.verifying = nil }) {
            if let device = workspace.verifying {
                NavigationStack { NumberPairingView(target: device) }
            } else { PairingView() }
        }
        .onChange(of: workspace.pairing) {
            if workspace.pairing {
                workspace.invalidate()
            }
        }
        .onChange(of: workspace.tab) { _, tab in
            if tab == .home, case .connected = workspace.status {
                Task { await workspace.refresh() }
            }
        }
        .task { await workspace.monitorNetwork() }
        .task(id: phase == .active && !workspace.pairing ? workspace.route : nil) {
            guard phase == .active, !workspace.pairing, workspace.route != .checking else { return }
            await workspace.refresh()
            while !Task.isCancelled {
                do { try await Task.sleep(for: .seconds(15)) } catch { return }
                if case .demo = workspace.status { return }
                if workspace.route.offline { continue }
                if workspace.tab == .remote, case .connected = workspace.status { continue }
                await workspace.refresh()
            }
        }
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

    private func placeholder(_ title: String, _ symbol: String) -> some View {
        NavigationStack {
            ContentUnavailableView("Coming soon", systemImage: symbol,
                                   description: Text("This feature is still in development."))
                .navigationTitle(title)
        }.tabItem { Label(title, systemImage: symbol) }
    }
}
