import SwiftUI
import Photos
import ImageIO
import QuickLook
import UIKit
import UniformTypeIdentifiers

struct ResultScope: Identifiable {
    let id: String
}

struct ResultPoll: Equatable {
    let session: String?
    let epoch: UUID?
    let paused: Bool
}

struct PublishedResult: Identifiable, Sendable, Codable {
    let id: String
    let size: Int
    let date: Date
    let session: String
    let name: String
    var folder: Bool { size == -1 }
    private var fileExtension: String { (name as NSString).pathExtension.lowercased() }
    // Only formats supported by the host thumbnail decoder use the inline viewer.
    var image: Bool { !folder && ["png", "jpg", "jpeg"].contains(fileExtension) }

    static func parse(_ text: String, browsing: Bool = false) throws -> [Self] {
        if text.isEmpty { return [] }
        let lines = text.components(separatedBy: "\n")
        guard lines.count <= (browsing ? 201 : 100) else { throw StartError.invalid }
        var seen = Set<String>()
        return try lines.map { line in
            let row = line.components(separatedBy: "\t")
            guard row.count == 5, UUID(uuidString: row[0])?.wireID == row[0], seen.insert(row[0]).inserted,
                  let size = Int(row[1]), (1...67108864).contains(size) || (browsing && size == -1), let time = Int64(row[2]),
                  UUID(uuidString: row[3])?.wireID == row[3], (1...200).contains(row[4].utf8.count),
                  !row[4].hasPrefix("."), row[4].rangeOfCharacter(from: .controlCharacters) == nil,
                  row[4].rangeOfCharacter(from: CharacterSet(charactersIn: "/\\:")) == nil,
                  !row[4].unicodeScalars.contains(where: { $0.properties.generalCategory == .format })
            else { throw StartError.invalid }
            return Self(id: row[0], size: size, date: Date(timeIntervalSince1970: Double(time) / 1000),
                        session: row[3], name: row[4])
        }
    }

    func download(from stream: TerminalStream, scope: String,
                  progress: (@MainActor @Sendable (Int) -> Void)? = nil) async throws -> Data {
        var data = Data()
        while data.count < size {
            try Task.checkCancellation()
            let text = try await stream.results(scope, "read \(id) \(data.count)")
            guard let block = Data(base64Encoded: text), block.count == min(196608, size - data.count)
            else { throw StartError.invalid }
            data.append(block)
            await progress?(data.count)
        }
        return data
    }
}

private struct ExportBatch: Identifiable {
    let id = UUID()
    let urls: [URL]
    let share: Bool
}

private struct ResultExport: UIViewControllerRepresentable {
    let batch: ExportBatch
    func makeUIViewController(context: Context) -> UIViewController {
        if batch.share { return UIActivityViewController(activityItems: batch.urls, applicationActivities: nil) }
        return UIDocumentPickerViewController(forExporting: batch.urls, asCopy: true)
    }
    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

private struct CodexPublishButton: View {
    let stream: TerminalStream
    let scope: String
    @Environment(\.scenePhase) private var phase
    @State private var copying = false
    @State private var message = ""

    var body: some View {
        VStack(spacing: 4) {
            Button(copying ? "Preparing…" : "Copy for Codex", systemImage: "doc.on.doc") {
                message = ""
                copying = true
            }
            .buttonStyle(.bordered)
            .disabled(copying || phase != .active)
            if !message.isEmpty {
                Text(message).font(.footnote).foregroundStyle(.secondary).multilineTextAlignment(.center)
            }
        }
        .padding(.horizontal)
        .onChange(of: phase) { if phase != .active { copying = false } }
        .task(id: copying) {
            guard copying, phase == .active else { return }
            defer { if !Task.isCancelled { copying = false } }
            do {
                let reply = try await stream.results(scope, "publish-helper")
                let prompt = try CodexPublishing.instructions(scope: scope, reply: reply)
                guard !Task.isCancelled, phase == .active else { return }
                UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: prompt]],
                    options: [.localOnly: true, .expirationDate: Date().addingTimeInterval(300)])
                message = "Copied for 5 minutes. Paste into this Codex chat and name the files to publish."
            } catch {
                if !Task.isCancelled {
                    message = "Update and restart Ultima on the computer, then reopen a terminal with typing enabled."
                }
            }
        }
    }
}

struct ResultsGallery: View {
    let stream: TerminalStream
    let scope: String
    var prepareHistory: (@MainActor () async -> String?)? = nil
    @State private var preparedRevision: Int?
    @State private var historyNotice: String?
    var location: FileLocation? = nil
    var locations: FileLocations? = nil
    var navigate: ((FileLocation) -> Void)? = nil
    @State private var page = 0
    @State private var more = false
    @State private var progress = 0.0
    @State private var filter = ResultFilter.all
    @State private var query = ""
    @State private var newest = false
    @State private var document: URL?
    @Environment(\.dismiss) private var dismiss
    @State private var files: [PublishedResult] = []
    @State private var thumbs: [String: UIImage] = [:]
    @State private var selected = Set<String>()
    @State private var selecting = false
    @State private var preview: String?
    @State private var fullImage: UIImage?
    @State private var original: (id: String, data: Data)?
    @State private var status = ""
    @State private var loading = true
    @State private var revision = 0
    @State private var export: ExportBatch?
    @State private var saving: Task<Void, Never>?
    @State private var folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    private var visible: [PublishedResult] {
        let matches = files.filter {
            (location != nil || filter.matches($0.name)) && (query.isEmpty || $0.name.localizedCaseInsensitiveContains(query))
        }
        return newest ? matches.sorted { $0.date > $1.date } : matches
    }
    private var images: [PublishedResult] { visible.filter(\.image) }
    private var batch: [PublishedResult] {
        if let preview { return files.filter { $0.id == preview } }
        return visible.filter { !$0.folder && (!selecting || selected.contains($0.id)) }
    }

    private var filters: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(ResultFilter.allCases, id: \.self) { type in
                    let active = type == filter
                    let count = files.filter { type.matches($0.name) }.count
                    Button {
                        if filter != type {
                            selected.removeAll()
                            filter = type
                        }
                    } label: {
                        HStack(spacing: 6) {
                            Text(type.rawValue)
                            Text(count, format: .number).monospacedDigit()
                        }
                        .font(.subheadline.weight(.medium))
                        .foregroundStyle(active ? Color.white : Color.primary)
                        .padding(.horizontal, 12).padding(.vertical, 7)
                        .background(active ? Color.accentColor : Color(uiColor: .secondarySystemBackground), in: Capsule())
                        .frame(minHeight: 44).contentShape(Rectangle())
                    }
                    .buttonStyle(.plain)
                    .accessibilityAddTraits(active ? .isSelected : [])
                }
            }.padding(.horizontal)
        }.disabled(saving != nil)
    }

    var body: some View {
        NavigationStack {
            VStack(spacing: 8) {
                if preview == nil, location == nil, scope.hasPrefix("S:"), saving == nil, !selecting {
                    CodexPublishButton(stream: stream, scope: scope).id(scope)
                }
                if preview == nil, let location, let locations {
                    browserControls(location, locations)
                } else if preview == nil, location == nil, !files.isEmpty {
                    filters
                }
                if let preview {
                    viewer(preview)
                } else if files.isEmpty {
                    if loading { Spacer(); ProgressView(); Spacer() }
                    else {
                        if let location {
                            ContentUnavailableView(location.path.isEmpty ? "No folders shared" : "No visible files",
                                systemImage: "folder", description: Text(location.path.isEmpty
                                    ? "On the computer, choose Files → Share folder and select this iPhone."
                                    : "Hidden files, links and files above 64 MiB are excluded."))
                        } else { ContentUnavailableView("No results yet", systemImage: "photo.stack",
                            description: Text(scope.hasPrefix("S:")
                                ? "For project files, open Projects → Results on this iPhone, then return here. To publish new files, use Copy for Codex."
                                : "Open a project terminal and ask Codex to publish the files to Results.")) }
                    }
                } else if visible.isEmpty {
                    if location == nil && query.isEmpty {
                        ContentUnavailableView("No files in \(filter.rawValue)", systemImage: "line.3.horizontal.decrease.circle")
                    } else { ContentUnavailableView.search(text: query) }
                } else {
                    ScrollView {
                        if locations?.grid == false {
                            LazyVStack(spacing: 0) {
                                ForEach(visible) { file in
                                    listRow(file)
                                    Divider()
                                }
                            }.padding(.horizontal)
                        } else {
                            LazyVGrid(columns: [GridItem(.adaptive(minimum: 146), spacing: 12)], spacing: 18) {
                                ForEach(visible) { file in tile(file) }
                            }.padding()
                        }
                    }.id(filter).refreshable { revision += 1 }
                }
                if let historyNotice { Text(historyNotice).font(.footnote).padding(.horizontal) }
                if !status.isEmpty { Text(status).font(.footnote).padding(.horizontal) }
                if saving != nil {
                    HStack {
                        ProgressView(value: progress)
                        Text(progress, format: .percent.precision(.fractionLength(0))).monospacedDigit()
                        Button("Cancel") { saving?.cancel() }
                    }.frame(minHeight: 44).padding(.horizontal)
                } else if !batch.isEmpty {
                    HStack(spacing: 20) {
                        Button("Share", systemImage: "square.and.arrow.up") { save(batch, share: true) }
                            .labelStyle(.iconOnly).frame(minWidth: 44, minHeight: 44)
                        Spacer()
                        Menu {
                            if batch.allSatisfy(\.image) {
                                Button("Save to Photos", systemImage: "photo") { save(batch, photos: true) }
                            }
                            Button("Save to Files", systemImage: "folder") { save(batch) }
                        } label: {
                            if preview != nil { Text("Save") }
                            else if selecting { Text("Save (\(batch.count))") }
                            else if location == nil && filter != .all { Text("Save all (\(batch.count))") }
                            else { Text("Save all") }
                        }.buttonStyle(.borderedProminent)
                    }.padding(.horizontal)
                }
            }
            .navigationTitle(preview == nil ? (location?.name ?? "Results") : (batch.first?.name ?? "Preview"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(preview == nil ? "Done" : "Back") {
                        if preview == nil { dismiss() } else { preview = nil; fullImage = nil; original = nil }
                    }.disabled(saving != nil)
                }
                if preview == nil {
                    ToolbarItem(placement: .primaryAction) {
                        Button(selecting ? "Cancel" : "Select") {
                            selected.removeAll()
                            selecting.toggle()
                        }.disabled(files.isEmpty || saving != nil)
                    }
                    ToolbarItem(placement: .primaryAction) {
                        Button("Refresh", systemImage: "arrow.clockwise") { revision += 1 }.disabled(saving != nil)
                    }
                }
            }
            .privacySensitive()
            .task(id: ResultRefresh(revision: revision, preview: preview, saving: saving != nil)) {
                if saving != nil { return }
                if let preview { await loadPreview(preview) }
                else {
                    if preparedRevision != revision, let prepareHistory {
                        let notice = await prepareHistory()
                        guard !Task.isCancelled else { return }
                        historyNotice = notice
                        preparedRevision = revision
                    }
                    while !Task.isCancelled {
                        await refresh()
                        do { try await Task.sleep(for: .seconds(6)) } catch { return }
                    }
                }
            }
            .quickLookPreview($document)
            .onChange(of: document) { if document == nil { clearFolder() } }
            .sheet(item: $export, onDismiss: clearFolder) { ResultExport(batch: $0) }
        }
        .onDisappear {
            saving?.cancel()
            if export == nil && document == nil && saving == nil { clearFolder() }
        }
    }

    private struct ResultRefresh: Equatable {
        let revision: Int
        let preview: String?
        let saving: Bool
    }

    private func open(_ file: PublishedResult) {
        if file.folder, var next = location {
            next.path.append(file)
            locations?.visit(next)
            navigate?(next)
        } else if selecting {
            if !selected.insert(file.id).inserted { selected.remove(file.id) }
        } else if file.image { preview = file.id }
        else { save([file], inspect: true) }
    }

    private func browserControls(_ place: FileLocation, _ model: FileLocations) -> some View {
        VStack {
            HStack {
                if !place.path.isEmpty {
                    Button("Back", systemImage: "chevron.left") {
                        var parent = place
                        parent.path.removeLast()
                        navigate?(parent)
                    }
                }
                Spacer()
                if page > 0 {
                    Button("Previous") { changePage(-1) }
                }
                if more { Button("Next") { changePage(1) } }
                Menu {
                    Button(model.grid ? "List view" : "Grid view", systemImage: model.grid ? "list.bullet" : "square.grid.2x2") {
                        model.grid.toggle()
                    }
                    Button(newest ? "Sort by name" : "Newest first", systemImage: "arrow.up.arrow.down") {
                        newest.toggle()
                    }
                    if !place.path.isEmpty {
                        Button(model.favorites.contains { $0.id == place.id } ? "Remove from Favorites" : "Add to Favorites",
                               systemImage: "star") { model.toggle(place) }
                    }
                } label: { Image(systemName: "ellipsis.circle").frame(width: 44, height: 44) }
                    .accessibilityLabel("Folder options")
            }
            TextField(more || page > 0 ? "Search this page" : "Search this folder", text: $query)
                .textFieldStyle(.roundedBorder).autocorrectionDisabled().textInputAutocapitalization(.never)
        }.padding(.horizontal).disabled(saving != nil)
    }

    private func changePage(_ step: Int) {
        page += step
        files = []
        selected.removeAll()
        thumbs = [:]
        query = ""
        loading = true
        more = false
        revision += 1
    }

    private func listRow(_ file: PublishedResult) -> some View {
        Button { open(file) } label: {
            HStack(spacing: 12) {
                Group {
                    if let image = thumbs[file.id] { Image(uiImage: image).resizable().scaledToFit() }
                    else { Image(systemName: file.folder ? "folder.fill" : "doc").font(.title2).foregroundStyle(Color.accentColor) }
                }.frame(width: 46, height: 46)
                VStack(alignment: .leading) {
                    Text(file.name).lineLimit(1).truncationMode(.middle)
                    if !file.folder {
                        Text(Int64(file.size).formatted(.byteCount(style: .file))).font(.caption).foregroundStyle(.secondary)
                    }
                }
                Spacer()
                if file.folder { Image(systemName: "chevron.right").foregroundStyle(.secondary) }
                else if selecting { Image(systemName: selected.contains(file.id) ? "checkmark.circle.fill" : "circle") }
            }.padding(.vertical, 7).contentShape(Rectangle())
        }.buttonStyle(.plain).disabled(saving != nil)
    }

    private func tile(_ file: PublishedResult) -> some View {
        Button { open(file) } label: {
            VStack(alignment: .leading, spacing: 6) {
                ZStack {
                    RoundedRectangle(cornerRadius: 14).fill(Color(uiColor: .secondarySystemBackground))
                    if let image = thumbs[file.id] { Image(uiImage: image).resizable().scaledToFit().padding(5) }
                    else if file.folder { Image(systemName: "folder.fill").font(.system(size: 56)).foregroundStyle(Color.accentColor) }
                    else { Image(systemName: file.image ? "photo" : "doc").font(.largeTitle).foregroundStyle(.secondary) }
                }.frame(height: 200).overlay(alignment: .topTrailing) {
                    if selecting && !file.folder {
                        Image(systemName: selected.contains(file.id) ? "checkmark.circle.fill" : "circle")
                            .font(.title2).foregroundStyle(Color.accentColor).background(.background, in: Circle()).padding(8)
                    }
                }
                Text(file.name).font(.subheadline.weight(.medium)).lineLimit(1).truncationMode(.middle)
                Text(file.folder ? "Folder" : file.date.formatted(date: .abbreviated, time: .shortened)).font(.caption).foregroundStyle(.secondary)
            }
        }.buttonStyle(.plain).disabled(saving != nil)
    }

    private func viewer(_ id: String) -> some View {
        TabView(selection: Binding(get: { id }, set: { fullImage = nil; original = nil; preview = $0 })) {
            ForEach(images) { file in
                ZStack {
                    Color.black
                    if file.id == id, let fullImage {
                        ZoomedResult(image: fullImage).id(id)
                    } else if let thumbnail = thumbs[file.id] {
                        Image(uiImage: thumbnail).resizable().scaledToFit()
                    }
                    if file.id == id && loading { ProgressView().tint(.white) }
                }.tag(file.id)
            }
        }.tabViewStyle(.page).disabled(saving != nil)
    }

    private func refresh() async {
        defer { loading = false }
        do {
            let text = try await stream.results(scope, location?.list(page) ?? "list")
            let rows = try PublishedResult.parse(text, browsing: location != nil)
            try Task.checkCancellation()
            more = rows.count > 200
            let list = Array(rows.prefix(200))
            if status.hasPrefix("Results unavailable") || status.hasPrefix("Folder unavailable") { status = "" }
            files = list
            selected.formIntersection(list.map(\.id))
            thumbs = thumbs.filter { pair in list.contains { $0.id == pair.key } }
            for file in list where file.image && thumbs[file.id] == nil {
                try Task.checkCancellation()
                guard let text = try? await stream.results(scope, "thumb \(file.id) 0"),
                      let bytes = Data(base64Encoded: text), let image = UIImage(data: bytes) else { continue }
                try Task.checkCancellation()
                thumbs[file.id] = image
            }
        } catch {
            if !Task.isCancelled {
                files = []
                thumbs = [:]
                status = location == nil ? "Results unavailable. Check your connection and reopen Results." :
                    "Folder unavailable. Check the connection and folder access."
            }
        }
    }

    private func loadPreview(_ id: String) async {
        guard let file = files.first(where: { $0.id == id }), fullImage == nil else { return }
        loading = true
        defer { loading = false }
        do {
            let data = try await file.download(from: stream, scope: scope)
            try Task.checkCancellation()
            guard let source = CGImageSourceCreateWithData(data as CFData, nil),
                  let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [String: Any],
                  let w = properties[kCGImagePropertyPixelWidth as String] as? Int,
                  let h = properties[kCGImagePropertyPixelHeight as String] as? Int,
                  (1...16384).contains(w), (1...16384).contains(h), w * h <= 32000000,
                  let image = UIImage(data: data) else { throw StartError.invalid }
            fullImage = image
            original = (id, data)
            if status.hasPrefix("Full preview") { status = "" }
        } catch {
            if !Task.isCancelled { status = "Full preview unavailable. Try saving to Files." }
        }
    }

    private func clearFolder() {
        try? FileManager.default.removeItem(at: folder)
        folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
    }

    private func save(_ items: [PublishedResult], photos: Bool = false, share: Bool = false, inspect: Bool = false) {
        guard saving == nil else { return }
        progress = 0
        saving = Task {
            defer { saving = nil }
            let total = Double(items.reduce(0) { $0 + $1.size })
            var completed = 0
            do {
                try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: false)
                var urls: [URL] = []
                for (i, file) in items.enumerated() {
                    status = "Downloading \(i + 1) of \(items.count)"
                    let bytes: Data
                    if let original, original.id == file.id { bytes = original.data }
                    else {
                        let previous = completed
                        bytes = try await file.download(from: stream, scope: scope) { count in
                            progress = Double(previous + count) / total
                        }
                    }
                    completed += file.size
                    progress = Double(completed) / total
                    try Task.checkCancellation()
                    var url = folder.appendingPathComponent(file.name)
                    var counter = 0
                    while FileManager.default.fileExists(atPath: url.path) {
                        counter += 1
                        url = folder.appendingPathComponent("\(counter)-" + file.name)
                    }
                    try bytes.write(to: url, options: [.withoutOverwriting, .completeFileProtection])
                    urls.append(url)
                }
                status = ""
                if inspect { document = urls.first }
                else if photos {
                    let targets = urls
                    try await PHPhotoLibrary.shared().performChanges {
                        for url in targets { PHAssetChangeRequest.creationRequestForAssetFromImage(atFileURL: url) }
                    }
                    status = "Saved to Photos"
                    clearFolder()
                } else { export = ExportBatch(urls: urls, share: share) }
            } catch {
                clearFolder()
                status = Task.isCancelled ? "" : "Couldn’t save. Check the connection, storage and Photos access."
            }
        }
    }
}

private struct ZoomedResult: View {
    let image: UIImage
    @State private var zoom: CGFloat = 1
    @State private var previous: CGFloat = 1
    @State private var pan = CGSize.zero
    @State private var base = CGSize.zero

    var body: some View {
        Image(uiImage: image).resizable().scaledToFit().scaleEffect(zoom).offset(pan)
            .gesture(MagnifyGesture().onChanged { zoom = min(6, max(1, previous * $0.magnification)) }
                .onEnded { _ in previous = zoom; if zoom == 1 { pan = .zero; base = .zero } })
            .gesture(DragGesture().onChanged {
                pan = CGSize(width: base.width + $0.translation.width, height: base.height + $0.translation.height)
            }.onEnded { _ in base = pan }, isEnabled: zoom > 1)
            .onTapGesture(count: 2) {
                zoom = zoom > 1 ? 1 : 2.5
                previous = zoom
                pan = .zero
                base = .zero
            }
    }
}
