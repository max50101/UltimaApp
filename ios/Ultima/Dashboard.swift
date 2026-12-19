import SwiftUI

extension Color {
    static let brand = Color(uiColor: UIColor { traits in
        traits.userInterfaceStyle == .dark
            ? UIColor(red: 0.56, green: 0.75, blue: 1, alpha: 1)
            : UIColor(red: 0.07, green: 0.31, blue: 0.78, alpha: 1)
    })
}

private struct DemoMenu: View {
    @Environment(Demo.self) private var demo

    var body: some View {
        Menu {
            Button(demo.empty ? "Restore devices" : "Hide devices") {
                demo.empty.toggle()
                demo.homePath = []
                demo.remotePath = []
            }
            if !demo.empty {
                ForEach(Computer.allCases) { device in
                    Section(device.name) {
                        Button(demo.offline.contains(device) ? "Reconnect \(device.name)" : "Take \(device.name) offline") {
                            if !demo.offline.insert(device).inserted { demo.offline.remove(device) }
                            demo.homePath.removeAll { $0.computer == device }
                            demo.remotePath.removeAll { $0.computer == device }
                        }
                        Button(demo.sharing.contains(device) ? "Withdraw \(device.app)" : "Share \(device.app)") {
                            if !demo.sharing.insert(device).inserted { demo.sharing.remove(device) }
                        }
                    }
                }
            }
        } label: {
            HStack { Text("Demo"); Image(systemName: "slider.horizontal.3") }
        }.accessibilityLabel("Demo controls")
    }
}

private struct Card<Content: View>: View {
    @ViewBuilder var content: Content
    var body: some View {
        VStack(alignment: .leading, spacing: 12) { content }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(18)
            .background(Color(uiColor: .secondarySystemGroupedBackground), in: .rect(cornerRadius: 20))
    }
}

struct Home: View {
    @Environment(Workspace.self) private var workspace
    @Environment(Demo.self) private var demo
    @Environment(\.dynamicTypeSize) private var size

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .firstTextBaseline) {
                        Text("Today").font(.largeTitle.bold())
                        Spacer()
                        Text(Date.now, format: .dateTime.weekday().month().day()).foregroundStyle(.secondary)
                    }
                    Text("Today").font(.largeTitle.bold())
                }
                if demo.empty {
                    ContentUnavailableView("No devices", systemImage: "desktopcomputer",
                                           description: Text("Restore devices in Demo controls."))
                } else {
                    if !demo.offline.contains(demo.computer) {
                        NavigationLink(value: demo.shell) {
                            VStack(alignment: .leading, spacing: 6) {
                                HStack {
                                    Label("Resume terminal", systemImage: "terminal")
                                    Spacer()
                                    Image(systemName: "arrow.up.right")
                                }.font(.subheadline)
                                Text("UltimaApp").font(.title2.bold()).padding(.top, 6)
                                Text("\(demo.computer.name) · main").font(.subheadline)
                                Text(demo.history[demo.shell]?.last.map { "$ " + $0 } ?? "✓  Build successful   22s")
                                    .font(.footnote.monospaced()).lineLimit(2)
                                    .foregroundStyle(.mint).padding(.top, 6)
                            }
                            .padding(18).foregroundStyle(.white)
                            .background(LinearGradient(colors: [Color(red: 0.07, green: 0.14, blue: 0.25),
                                                                Color(red: 0.13, green: 0.24, blue: 0.46)],
                                                       startPoint: .topLeading, endPoint: .bottomTrailing),
                                        in: .rect(cornerRadius: 20))
                        }.accessibilityIdentifier("resume")
                    }
                    Text("My devices").font(.title3.bold()).padding(.top, 6)
                    ForEach(Computer.allCases) { device in
                        Button { demo.select(device); workspace.openRemote() } label: {
                            Card {
                                HStack {
                                    VStack(alignment: .leading, spacing: 5) {
                                        let offline = demo.offline.contains(device)
                                        Text(offline ? "Offline" : "● Online").font(.caption.bold())
                                            .foregroundStyle(offline ? Color.secondary : Color(uiColor: .init { traits in
                                                traits.userInterfaceStyle == .dark ? .systemMint : UIColor(red: 0, green: 0.41, blue: 0.26, alpha: 1)
                                            }))
                                        Text(device.name).font(.title3.bold())
                                        Group {
                                            Text(device == .workstation ? "Linux · 2 terminals" : "macOS · 1 terminal")
                                            if !offline {
                                                Text(([demo.sharing.contains(device) ? device.app : nil,
                                                       device == .workstation ? "2 emulators" : nil] as [String?])
                                                    .compactMap { $0 }.joined(separator: " · "))
                                            }
                                        }.font(.subheadline).foregroundStyle(.secondary)
                                    }
                                    Spacer()
                                    if !size.isAccessibilitySize {
                                        Image(systemName: device.icon).font(.system(size: 54))
                                            .foregroundStyle(Color.brand.gradient).accessibilityHidden(true)
                                    }
                                }
                            }
                        }.accessibilityIdentifier(device.name)
                    }
                }
                Text("Up next").font(.title3.bold()).padding(.top, 6)
                Button { workspace.tab = .tasks } label: {
                    Card { Label("Review iOS navigation", systemImage: "circle") }
                }
            }.buttonStyle(.plain).padding(.horizontal).padding(.bottom)
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem { DemoMenu() }
        }
    }
}

struct Remote: View {
    @State private var live = false
    @Environment(Demo.self) private var demo
    private var device: Computer { demo.computer }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Button { live = true } label: {
                    Label("Live terminals", systemImage: "lock.shield.fill")
                        .font(.headline).frame(maxWidth: .infinity).padding(.vertical, 6)
                }
                .buttonStyle(.borderedProminent)
                .fullScreenCover(isPresented: $live) { LiveTerminals() }
                Text("Demo workspace").font(.caption.bold()).foregroundStyle(.secondary)
                if demo.empty {
                    ContentUnavailableView("No devices", systemImage: "desktopcomputer")
                } else if demo.offline.contains(device) {
                    ContentUnavailableView("Computer offline", systemImage: "wifi.slash",
                                           description: Text("Select another computer or reconnect in Demo controls."))
                } else {
                    Text("Terminals").font(.title3.bold())
                    Card {
                        NavigationLink(value: demo.shell) {
                            row("UltimaApp", "main · You can type", "terminal.fill", .indigo)
                        }.accessibilityIdentifier("shell")
                        if device == .workstation {
                            Divider()
                            NavigationLink(value: Session(computer: device, stream: .logs)) {
                                row("Server logs", "View only", "terminal.fill", .indigo)
                            }
                        }
                    }
                    if demo.sharing.contains(device) {
                        Text("Shared apps").font(.title3.bold()).padding(.top, 8)
                        Card { row(device.app, "Window preview · Demo", device == .workstation ? "paperplane.fill" : "globe", .blue) }
                    }
                    if device == .workstation {
                        Text("Android devices").font(.title3.bold()).padding(.top, 8)
                        Card {
                            row("Pixel 9", "Android 16 · Running", "iphone", .teal)
                            Divider()
                            row("Pixel 8", "Android 15 · Running", "iphone", .teal)
                        }
                    }
                    Text("Demo sessions use local sample data.").font(.footnote).foregroundStyle(.secondary)
                }
            }.buttonStyle(.plain).padding(.horizontal).padding(.bottom)
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("Remote")
        .toolbar {
            ToolbarItem(placement: .topBarLeading) {
                if !demo.empty {
                    Menu {
                        ForEach(Computer.allCases) { host in
                            Button(host.name) { demo.select(host) }
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Image(systemName: device.icon)
                            Text(device.name).lineLimit(1)
                            Image(systemName: "chevron.down").font(.caption)
                        }.dynamicTypeSize(...DynamicTypeSize.large)
                    }
                }
            }
            ToolbarItem { DemoMenu() }
        }
    }

    private func row(_ title: String, _ detail: String, _ icon: String, _ color: Color) -> some View {
        HStack(spacing: 14) {
            Image(systemName: icon).foregroundStyle(.white)
                .frame(width: 42, height: 42).background(color.gradient, in: .rect(cornerRadius: 12))
            VStack(alignment: .leading, spacing: 4) {
                Text(title).font(.headline)
                Text(detail).font(.subheadline).foregroundStyle(.secondary)
            }
            Spacer()
            if icon == "terminal.fill" { Image(systemName: "chevron.right").foregroundStyle(.secondary) }
        }.contentShape(Rectangle())
    }
}

struct DeviceHome: View {
    @State private var showSessions = false
    @Environment(Workspace.self) private var workspace
    let directory: DeviceDirectory

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if let warning = connectionWarning {
                    Label(warning, systemImage: "wifi.exclamationmark")
                        .font(.subheadline).foregroundStyle(.secondary)
                }
                let recent = workspace.history.recent
                let recentID = recent.flatMap { UUID(uuidString: $0.sourceDeviceId) }
                if let computer = directory.computer(recentID) ?? directory.verified {
                    let recent = recentID == computer.id ? recent : nil
                    Button { workspace.openRemote(computer: computer.id, resume: recent != nil) } label: {
                        VStack(alignment: .leading, spacing: 8) {
                            HStack {
                                Label(recent == nil ? "Terminals and apps" : recent?.isVideo == true ? "Resume app" : "Resume terminal",
                                      systemImage: recent?.isVideo == true ? "macwindow" : "terminal")
                                Spacer()
                                Image(systemName: "arrow.up.right")
                            }.font(.subheadline)
                            Text(recent?.title ?? computer.name).font(.title2.bold()).padding(.top, 6)
                            if recent != nil { Text(computer.name).font(.subheadline) }
                            Label("Verified computer", systemImage: "lock.shield")
                                .font(.footnote).foregroundStyle(.mint)
                            presence(computer).font(.footnote)
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .padding(18).foregroundStyle(.white)
                        .background(LinearGradient(colors: [Color(red: 0.07, green: 0.14, blue: 0.25),
                                                             Color(red: 0.13, green: 0.24, blue: 0.46)],
                                                   startPoint: .topLeading, endPoint: .bottomTrailing),
                                    in: .rect(cornerRadius: 20))
                    }.accessibilityIdentifier("openLiveTerminals")
                }
                if !directory.verifiedIDs.isEmpty {
                    Section {
                        ForEach(directory.others.filter { directory.verifiedIDs.contains($0.id) }) { host in
                            Button { workspace.openRemote(computer: host.id, projects: true) } label: {
                                HStack {
                                    Label("Projects", systemImage: "folder.fill")
                                    Spacer()
                                    Text(host.name).font(.subheadline)
                                    Image(systemName: "chevron.right").font(.caption)
                                }.frame(minHeight: 44).contentShape(Rectangle())
                            }
                            if let items = workspace.projectNames[host.id], !items.isEmpty {
                                Text(items.prefix(4).map(\.title).joined(separator: " · "))
                                    .font(.footnote).foregroundStyle(.secondary).lineLimit(2).privacySensitive()
                            }
                        }
                    }
                }
                Button { showSessions = true } label: {
                    HStack {
                        Label("Recent sessions", systemImage: "clock.arrow.circlepath")
                        Spacer()
                        Text(workspace.history.sessions.count, format: .number)
                        Image(systemName: "chevron.right").font(.caption)
                    }
                    .foregroundStyle(Color.brand)
                    .frame(minHeight: 44).contentShape(Rectangle())
                }
                if let board = workspace.board {
                    UpcomingTasks(board: board) { workspace.tab = .tasks }
                }
                Text("My devices").font(.title3.bold())
                if directory.others.isEmpty {
                    ContentUnavailableView("No other devices", systemImage: "desktopcomputer",
                        description: Text("Connect a computer to this account to share terminals."))
                }
                ForEach(directory.others) { device in
                    if directory.verifiedIDs.contains(device.id) {
                        Button { workspace.openRemote(computer: device.id) } label: { card(device, verified: true) }
                            .accessibilityIdentifier("verifiedDevice")
                    } else {
                        Button {
                            workspace.verifying = device
                            workspace.pairing = true
                        } label: { card(device, verified: false) }
                        .accessibilityIdentifier("verifyComputer")
                    }
                }
                Text("This device").font(.title3.bold())
                Button { workspace.pairing = true } label: {
                    Card {
                        HStack(spacing: 14) {
                            Image(systemName: "iphone").font(.title).foregroundStyle(Color.brand)
                            VStack(alignment: .leading, spacing: 4) {
                                Text(directory.local.name).font(.headline)
                                Text("Manage connection").font(.subheadline).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right").foregroundStyle(.secondary)
                        }
                    }
                }.accessibilityIdentifier("localDevice")
                Text("Activity is estimated from recent server requests. Only a verified computer can share terminals with this iPhone.")
                    .font(.footnote).foregroundStyle(.secondary)
            }
            .buttonStyle(.plain)
            .padding()
        }
        .background(Color(uiColor: .systemGroupedBackground))
        .navigationTitle("Today")
        .sheet(isPresented: $showSessions) {
            RecentSessions(directory: directory)
        }
        .refreshable { await workspace.refresh() }
    }

    private var connectionWarning: String? {
        if workspace.route.offline { return "This iPhone is offline. Waiting for a network." }
        return workspace.directoryWarning
    }

    private func presence(_ device: AccountDevice) -> some View {
        TimelineView(.periodic(from: .now, by: 5)) { _ in
            let elapsed = directory.sampledAt.duration(to: .now).components.seconds
            if connectionWarning != nil {
                Label("Activity unavailable", systemImage: "questionmark.circle")
            } else if device.activity(after: elapsed) == .online {
                Label("Online", systemImage: "circle.fill").foregroundStyle(.green)
            } else {
                Label(device.presence(after: elapsed), systemImage: device.activity(after: elapsed) == .unknown
                      ? "questionmark.circle" : "clock")
            }
        }
    }

    private func card(_ device: AccountDevice, verified: Bool) -> some View {
        Card {
            HStack(spacing: 14) {
                VStack(alignment: .leading, spacing: 6) {
                    presence(device).foregroundStyle(.secondary)
                    Text(device.name).font(.title3.bold())
                    if directory.others.contains(where: { $0.id != device.id && $0.name == device.name }) {
                        Text(device.id.uuidString.prefix(8)).font(.caption.monospaced())
                    }
                    Label(verified ? "Verified" : "Verify computer", systemImage: verified ? "checkmark.shield" : "lock")
                        .foregroundStyle(.secondary)
                }.font(.subheadline)
                Spacer()
                if verified {
                    Image(systemName: "desktopcomputer").font(.largeTitle).foregroundStyle(Color.brand)
                    Image(systemName: "chevron.right").foregroundStyle(.secondary)
                }
            }
        }
    }
}

private struct RecentSessions: View {
    @Environment(Workspace.self) private var workspace
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var confirmClear = false
    let directory: DeviceDirectory

    var body: some View {
        NavigationStack {
            List {
                let sessions = workspace.history.sessions
                if phase != .active {
                    Label("Sessions hidden", systemImage: "lock")
                } else if sessions.isEmpty {
                    ContentUnavailableView("No recent sessions", systemImage: "clock",
                        description: Text("Open a shared terminal or app from a verified computer."))
                } else {
                    Section {
                        ForEach(sessions) { target in
                            if let id = UUID(uuidString: target.sourceDeviceId),
                               let host = directory.computer(id) {
                                Button {
                                    dismiss()
                                    workspace.resumeSession(target)
                                } label: {
                                    HStack {
                                        Image(systemName: target.isVideo ? "macwindow" : "terminal")
                                        VStack(alignment: .leading) {
                                            Text(target.title).lineLimit(2)
                                            Text(host.name).font(.caption).foregroundStyle(.secondary)
                                        }
                                        Spacer()
                                        Image(systemName: "chevron.right").font(.caption)
                                    }.contentShape(Rectangle())
                                }
                                .buttonStyle(.plain)
                                .swipeActions {
                                    Button("Remove", role: .destructive) { workspace.forgetSession(target) }
                                }
                            }
                        }
                    } footer: {
                        Text("Open terminal tabs and the latest app are kept in memory on this iPhone. Reopening checks access again. Removing a shortcut leaves the desktop session running.")
                    }
                    Button("Clear recent sessions", role: .destructive) { confirmClear = true }
                }
            }
            .navigationTitle("Recent sessions")
            .toolbar { Button("Done") { dismiss() } }
            .confirmationDialog("Clear all shortcuts on this iPhone?", isPresented: $confirmClear,
                                titleVisibility: .visible) {
                Button("Clear recent sessions", role: .destructive) { workspace.clearSessions() }
            } message: {
                Text("Desktop terminals, apps and other viewers will stay connected.")
            }
        }
    }
}
