import SwiftUI
import QuickLook
import UniformTypeIdentifiers

struct FileLocation: Identifiable, Codable {
    let device: UUID
    let computer: String
    var path: [PublishedResult] = []

    var id: String { device.wireID + "/" + (path.last?.id ?? ProjectQuery.root) }
    var name: String { path.last?.name ?? computer }
    var scope: String { "F:" + (path.first?.id ?? ProjectQuery.root) }
    func list(_ page: Int) -> String {
        guard let folder = path.last else { return "list" }
        return "list \(folder.id) \(200 * page)"
    }
}

@Observable @MainActor
final class FileLocations {
    var recent: [FileLocation] = []
    var favorites: [FileLocation] = []
    var grid = true
    var warning: String?
    private var file: URL?

    func restore(owner: UUID, verified: Set<UUID>) {
        do {
            var directory = URL.applicationSupportDirectory.appending(path: "FileFavorites", directoryHint: .isDirectory)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            var options = URLResourceValues()
            options.isExcludedFromBackup = true
            try directory.setResourceValues(options)
            let url = directory.appending(path: owner.wireID + ".json")
            file = url
            guard FileManager.default.fileExists(atPath: url.path) else { return }
            let saved = try JSONDecoder().decode([FileLocation].self, from: Data(contentsOf: url))
            favorites = saved.filter { verified.contains($0.device) && !$0.path.isEmpty &&
                $0.path.allSatisfy { $0.folder && UUID(uuidString: $0.id)?.wireID == $0.id } }
        } catch { warning = "Couldn’t load your saved folders." }
    }

    func persist() {
        guard let file else { warning = "Favorites are available for this session only."; return }
        do {
            try JSONEncoder().encode(favorites).write(to: file, options: [.atomic, .completeFileProtection])
            warning = nil
        } catch { warning = "Couldn’t save favorites on this iPhone." }
    }

    func visit(_ item: FileLocation) {
        guard !item.path.isEmpty else { return }
        recent.removeAll { $0.id == item.id }
        recent.insert(item, at: 0)
        recent = Array(recent.prefix(10))
    }

    func toggle(_ item: FileLocation) {
        if favorites.contains(where: { $0.id == item.id }) { favorites.removeAll { $0.id == item.id } }
        else { favorites.insert(item, at: 0) }
        persist()
    }
}

struct FilesHome: View {
    let directory: DeviceDirectory
    @Environment(Workspace.self) private var workspace
    @State private var locations = FileLocations()
    @State private var selected: FileLocation?
    @State private var choosing = false
    @State private var local: URL?
    @State private var securityURL: URL?
    @State private var issue: String?

    private var computers: [AccountDevice] {
        directory.others.filter { !$0.revoked && directory.verifiedIDs.contains($0.id) }
    }

    var body: some View {
        List {
            Section {
                Button { choosing = true } label: { Label("On this iPhone", systemImage: "iphone") }
                ForEach(computers) { peer in
                    Button { selected = FileLocation(device: peer.id, computer: peer.name) } label: {
                        HStack(spacing: 14) {
                            Image(systemName: "desktopcomputer")
                            VStack(alignment: .leading) {
                                Text(peer.name).foregroundStyle(.primary)
                                Text(peer.presence(after: directory.sampledAt.duration(to: .now).components.seconds)
                                     + " · " + String(peer.id.wireID.prefix(6)))
                                    .font(.footnote).foregroundStyle(.secondary)
                            }
                            Spacer()
                            Image(systemName: "chevron.right").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            } header: { Text("Locations") } footer: {
                Text("Choose Share folder in Files on your computer and select this iPhone. Only folders you approve are visible here.")
            }
            Section {
                Button {
                    workspace.projectHost = nil
                    workspace.tab = .projects
                } label: { Label("Project results", systemImage: "photo.stack") }
            }
            Section("Shared Inbox") {
                NavigationLink {
                    MessageInbox(directory: directory)
                } label: {
                    Label("Messages", systemImage: "text.bubble")
                }.accessibilityIdentifier("inboxMessages")
                NavigationLink {
                    FileInbox(directory: directory)
                } label: {
                    Label("Transfers", systemImage: "tray.and.arrow.down")
                }.accessibilityIdentifier("fileTransfers")
            }
            let hosts = computers.filter { !(workspace.projectNames[$0.id] ?? []).isEmpty }
            if !hosts.isEmpty {
                Section("Project galleries") {
                    ForEach(hosts) { host in
                        ForEach(Array((workspace.projectNames[host.id] ?? []).prefix(4))) { project in
                            Button {
                                workspace.openProjects(on: host.id, results: project)
                            } label: {
                                Label {
                                    VStack(alignment: .leading) {
                                        Text(project.title).foregroundStyle(.primary)
                                        Text(host.name).font(.footnote).foregroundStyle(.secondary)
                                    }
                                } icon: { Image(systemName: "photo.stack") }
                            }.privacySensitive()
                        }
                    }
                }
            }
            links("Favorites", locations.favorites)
            links("Recent folders", locations.recent.filter { item in !locations.favorites.contains { $0.id == item.id } })
            if let warning = locations.warning { Text(warning).font(.footnote) }
            if let issue { Text(issue).font(.footnote) }
        }
        .navigationTitle("Files")
        .task(id: directory.local.id) {
            locations.restore(owner: directory.local.id, verified: directory.verifiedIDs)
        }
        .refreshable { await workspace.refresh() }
        .fileImporter(isPresented: $choosing, allowedContentTypes: [.item]) { result in
            do {
                let url = try result.get()
                if url.startAccessingSecurityScopedResource() { securityURL = url }
                issue = nil
                local = url
            } catch { issue = "Couldn’t open this file." }
        }
        .quickLookPreview($local)
        .onChange(of: local) {
            if local == nil { securityURL?.stopAccessingSecurityScopedResource(); securityURL = nil }
        }
        .onChange(of: directory.verifiedIDs) {
            locations.favorites.removeAll { !directory.verifiedIDs.contains($0.device) }
            locations.persist()
            locations.recent.removeAll { !directory.verifiedIDs.contains($0.device) }
            if let selected, !directory.verifiedIDs.contains(selected.device) { self.selected = nil }
        }
        .fullScreenCover(item: $selected) { place in
            RemoteFiles(start: place, locations: locations)
        }
    }

    @ViewBuilder private func links(_ title: String, _ items: [FileLocation]) -> some View {
        if !items.isEmpty {
            Section(title) {
                ForEach(items) { place in
                    Button { selected = place } label: {
                        Label {
                            VStack(alignment: .leading) {
                                Text(place.name).lineLimit(1)
                                Text(place.computer).font(.footnote).foregroundStyle(.secondary)
                            }
                        } icon: { Image(systemName: "folder") }
                    }.swipeActions {
                        Button("Remove", role: .destructive) {
                            if title == "Favorites" { locations.toggle(place) }
                            else { locations.recent.removeAll { $0.id == place.id } }
                        }
                    }
                }
            }.privacySensitive()
        }
    }
}

private struct RemoteFiles: View {
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var place: FileLocation
    @State private var stream: TerminalStream?
    @State private var error: String?
    @State private var attempt = UUID()
    let locations: FileLocations

    init(start: FileLocation, locations: FileLocations) {
        _place = State(initialValue: start)
        self.locations = locations
    }

    var body: some View {
        Group {
            if let stream {
                ResultsGallery(stream: stream, scope: place.scope, location: place, locations: locations,
                               navigate: { place = $0 }).id(place.id)
            } else {
                NavigationStack {
                    Group {
                        if let error {
                            ContentUnavailableView {
                                Label("Files unavailable", systemImage: "wifi.exclamationmark")
                            } description: { Text(error) } actions: { Button("Retry") { attempt = UUID() } }
                        } else { ProgressView("Connecting to \(place.computer)…") }
                    }.toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("Done") { dismiss() } }
                    }
                }
            }
        }
        .task(id: attempt) {
            guard phase != .background else { return }
            error = nil
            let current = TerminalStream()
            let generation = attempt
            do {
                try await current.run(computerID: place.device, selected: nil) { event in
                    guard generation == attempt, !Task.isCancelled else { return }
                    if case .directory = event { stream = current }
                }
            } catch {
                guard !Task.isCancelled, generation == attempt else { return }
                stream = nil
                self.error = "Check your connection and verify this computer on Home."
            }
        }
        .onChange(of: phase) { old, new in
            if old == .background || new == .background { stream = nil; attempt = UUID() }
        }
    }
}
