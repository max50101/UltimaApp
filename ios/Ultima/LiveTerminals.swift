import AVFoundation
import SwiftUI

struct LiveTerminals: View {
    let computer: AccountDevice?
    @Environment(Workspace.self) private var workspace

    init(computer: AccountDevice? = nil, initial: SharedTerminal? = nil) {
        self.computer = computer
        _selected = State(initialValue: initial.map(ViewerTarget.terminal))
    }

    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var editingTitle = false
    @State private var confirmEnd = false
    @State private var management: Task<Void, Never>?
    @State private var editError: String?
    @State private var tabName = ""
    @State private var selected: ViewerTarget?
    @State private var apps: [SharedApp] = []
    @State private var player: VideoPlayerView?
    @State private var controls: SharedAppControls?
    @State private var sources: [SharedTerminal]?
    @State private var frozen: TerminalScreen?
    @State private var screen: TerminalScreen?
    @State private var stream: TerminalStream?
    @State private var inputEpoch: UUID?
    @State private var failure: String?
    @State private var reconnecting = false
    @State private var attempt = UUID()
    @State private var starter: TerminalStartGrant?
    @State private var showStart = false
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
                if let failure {
                    ContentUnavailableView {
                        Label("Viewer unavailable", systemImage: "lock.trianglebadge.exclamationmark")
                    } description: {
                        Text(failure)
                    } actions: {
                        Button("Reconnect") { restart() }.buttonStyle(.borderedProminent)
                    }
                } else if reconnecting {
                    VStack(spacing: 16) {
                        ProgressView("Reconnecting…")
                        Button("Reconnect now") { restart() }
                    }
                } else if let player, phase == .active {
                    VStack {
                        HStack {
                            Label(controls == nil ? "Encrypted · View only" : "Encrypted · Controlling",
                                  systemImage: "lock.fill").font(.footnote)
                            Spacer()
                            if let controls {
                                Button("Stop control") { setControls(nil) }.disabled(controls.busy || operation != nil)
                            } else if let stream, let inputEpoch {
                                Button("Enable control") {
                                    setControls(SharedAppControls(stream: stream, epoch: inputEpoch))
                                }
                            }
                        }.padding(.horizontal)
                        SharedAppDisplay(player: player, controls: operation == nil ? controls : nil).privacySensitive()
                        if operation != nil { ProgressView("Stopping emulator…") }
                        if let emulatorMessage { Text(emulatorMessage).font(.footnote) }
                        if let controls {
                            if controls.failed {
                                Text("Control interrupted. Check the app before trying again.").font(.caption)
                            } else {
                                SharedAppToolbar(controls: controls).id(controls.epoch).disabled(operation != nil)
                            }
                        }
                    }
                } else if let screen, phase == .active {
                    VStack(spacing: 0) {
                        if management != nil { ProgressView("Updating terminal…") }
                        TerminalDisplay(screen: screen, writable: inputEpoch != nil, frozen: $frozen)
                        if management == nil, let stream, let inputEpoch {
                            TerminalKeyboard(stream: stream, epoch: inputEpoch).id(inputEpoch)
                                .disabled(frozen != nil)
                        }
                    }
                } else if let sources, selected == nil {
                    directory(sources).disabled(startTask != nil)
                } else {
                    ProgressView(selected == nil ? "Checking paired computer…" : "Verifying stream…")
                }
            }
            .alert("Terminal update", isPresented: Binding(get: { editError != nil }, set: { if !$0 { editError = nil } })) {
                Button("OK", role: .cancel) {}
            } message: { Text(editError ?? "") }
            .navigationTitle(heading)
            .toolbar(screen == nil ? .automatic : .hidden, for: .tabBar)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                if selected != nil {
                    ToolbarItem(placement: .topBarLeading) {
                        Button("Back", systemImage: "chevron.left") {
                            selected = nil
                            restart()
                        }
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
        .onDisappear { restart() }
        .onChange(of: phase) { restart() }
        .task(id: attempt) {
            guard phase == .active else { return }
            await connect(attempt)
        }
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

    private var invalidPassword: Bool {
        starter?.password == true && (password.isEmpty || password.utf16.count > 256)
    }

    @ViewBuilder private var editPassword: some View {
        if starter?.password == true {
            SecureField("Remote start password", text: $password)
                .textInputAutocapitalization(.never).autocorrectionDisabled()
        }
    }

    private func closeTab(_ terminal: SharedTerminal) {
        workspace.history.withdrawn(terminal)
        let previous = workspace.history.tabs.last { $0.sourceDeviceId == terminal.sourceDeviceId }
        selected = previous.map(ViewerTarget.terminal)
        restart()
    }

    private func manage(_ terminal: SharedTerminal, title: String?) {
        defer { password = "" }
        guard let stream, let starter, let inputEpoch, management == nil else { return }
        let generation = attempt
        management = Task { [password] in
            defer { if attempt == generation { management = nil } }
            do {
                _ = try await stream.perform(.manage(terminal, title: title, epoch: inputEpoch),
                                             grant: starter.id, password: password)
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
        confirmStop = false
        controls?.stop()
        controls = value
    }

    private func updateGrant(_ epoch: UUID?) {
        guard epoch != inputEpoch else { return }
        setControls(nil)
        inputEpoch = epoch
    }

    private func resetStart() {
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

    private func startTerminal(_ grant: TerminalStartGrant) {
        defer { password = "" }
        guard let stream, starter == grant, startTask == nil, operation == nil else { return }
        startMessage = nil
        startTask = Task { [password] in
            defer { if starter == grant { startTask = nil } }
            do {
                let result = try await stream.perform(.terminal, grant: grant.id, password: password)
                guard let id = result.first else { throw StartError.invalid }
                // The relay can publish the new session before or after its signed result.
                for _ in 0..<50 {
                    guard !Task.isCancelled, starter == grant else { return }
                    if let terminal = sources?.first(where: { $0.sessionId == id }) {
                        selected = .terminal(terminal)
                        restart()
                        return
                    }
                    try await Task.sleep(for: .milliseconds(100))
                }
                startMessage = "Terminal started. Open it when it appears in the list."
            } catch {
                guard !Task.isCancelled, starter == grant else { return }
                switch error {
                case StartError.limit: startMessage = "Six terminals are open. Close one on the computer first."
                case StartError.busy: startMessage = "The computer is busy. Try again in a few seconds."
                case StartError.denied: startMessage = "Start refused. Check the password and desktop settings."
                default: startMessage = "Couldn’t confirm the start. Check the terminal list before trying again."
                }
            }
        }
    }

    private func restart() {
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
        reconnecting = false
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
                case .terminal, .manage: return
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
                Label("Paired computer", systemImage: "lock.shield")
                    .foregroundStyle(.secondary)
                if let starter {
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
                            if starter.password {
                                SecureField("Remote start password", text: $password)
                                    .textInputAutocapitalization(.never).autocorrectionDisabled()
                            }
                            Button("Start") { startTerminal(starter) }
                                .disabled(starter.password && (password.isEmpty || password.utf16.count > 256))
                            Button("Cancel", role: .cancel) { password = "" }
                        } message: {
                            Text(starter.password ? "Enter the desktop remote start password. Five wrong attempts disable remote starts." :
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
                    guard generation == attempt, !Task.isCancelled else { return }
                    switch event {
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
                        updateGrant(epoch)
                        let view = player ?? VideoPlayerView()
                        try view.display(packet)
                        if player == nil { player = view }
                    case .sessions(let list, let grant):
                        if starter != grant {
                            resetStart()
                            starter = grant
                        }
                        sources = list
                        workspace.history.reconcile(list, computer: computer?.id)
                    case .directory(let list, let shares, let grant):
                        if starter != grant {
                            let interrupted = startTask != nil
                            resetStart()
                            starter = grant
                            if interrupted { startMessage = "Access changed. Check the terminal list before trying again." }
                        }
                        apps = shares
                        sources = list
                        workspace.history.reconcile(list, computer: computer?.id)
                    case .screen(let value, let epoch):
                        inputEpoch = epoch
                        if screen == nil, case .terminal(let terminal) = selected {
                            workspace.history.viewed(activeTerminal ?? terminal, verifiedID: computer?.id)
                        }
                        screen = value
                    }
                }
                return
            } catch {
                guard generation == attempt, !Task.isCancelled else { return }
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
                    reconnecting = true
                    do { try await Task.sleep(for: delay) } catch { return }
                    guard generation == attempt, !Task.isCancelled else { return }
                    reconnecting = false
                    continue
                }
                switch error {
                case is URLError where pending, StreamError.timeout where pending, StreamError.gap where pending:
                    failure = "Connection interrupted. Check the computer before repeating the action."
                case StreamError.gap where retries < 2:
                    retries += 1
                    continue
                case StreamError.unpaired, StreamError.unverified:
                    failure = "Pair and verify a computer using + on Home first."
                case StreamError.inputRefused:
                    failure = "The computer refused input. Reconnect to check access. No input will be retried."
                case StreamError.withdrawn:
                    if case .terminal(let terminal) = selected { workspace.history.withdrawn(terminal) }
                    failure = wasStopping
                        ? "Sharing ended before the stop was confirmed. Check the computer."
                        : "This stream is no longer shared with your iPhone."
                case StreamError.timeout, StreamError.gap:
                    failure = "The stream was interrupted. Reconnect for a fresh screen."
                case let error as PairingError: failure = error.rawValue
                case is URLError: failure = "Connection lost. Check the server and your network."
                default: failure = "Unable to verify the encrypted stream."
                }
                return
            }
        }
    }
}

private struct SharedAppDisplay: UIViewRepresentable {
    let player: VideoPlayerView
    let controls: SharedAppControls?
    func makeUIView(context: Context) -> VideoPlayerView { player }
    func updateUIView(_ uiView: VideoPlayerView, context: Context) {
        uiView.controls = controls
    }
    static func dismantleUIView(_ uiView: VideoPlayerView, coordinator: ()) {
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
    private var picture = CGSize.zero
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
