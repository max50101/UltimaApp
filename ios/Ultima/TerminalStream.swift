import Foundation
import CryptoKit

enum ViewerEvent {
    case route(String)
    case latency(RelayLatency)
    case sessions([SharedTerminal], TerminalStartGrant?)
    case directory([SharedTerminal], [SharedApp], TerminalStartGrant?)
    case video(VideoPacket, UUID?)
    case control(UUID?)
    case emulators(UUID?, SharedApp?)
    case screen(TerminalScreen, UUID?)
}

actor TerminalStream {
    private let client = PairingClient()
    private var channel: TerminalChannel?
    private var lastKeyRequest: ContinuousClock.Instant?
    private var sending = false
    private var welcomed = false
    private var receivedDirectory = false
    private var pingStarted: ContinuousClock.Instant?
    private var waitingForSession = false
    private var socket: URLSessionWebSocketTask?
    private var starter: (grant: TerminalStartGrant, account: Enrollment, peer: PeerKeys)?
    private var emulatorHost: (id: UUID, account: Enrollment, peer: PeerKeys)?
    private var ending: String?
    private var stopTarget: SharedApp?
    private var pending: (id: String, emulator: Bool, replies: AsyncThrowingStream<RelayFrame, Error>.Continuation)?
    private var savedDevices: [String] = []
    private var activityScopes: Set<String> = []
    private var fragment: ChatFragmentReply?
    private var resultHost: (Enrollment, PeerKeys)?
    private var resultPending: (id: String, replies: AsyncThrowingStream<RelayFrame, Error>.Continuation)?

    func results(_ scope: String, _ query: String) async throws -> String {
        try Task.checkCancellation()
        guard let (account, peer) = resultHost, socket?.state == .running else { throw StartError.unavailable }
        // A preview or save can replace the grid while its last thumbnail is being cancelled.
        // Wait for that exchange to unwind without dropping the new user action.
        let deadline = ContinuousClock.now.advanced(by: .seconds(15))
        while resultPending != nil {
            if ContinuousClock.now >= deadline { throw StartError.busy }
            try await Task.sleep(for: .milliseconds(20))
        }
        try Task.checkCancellation()
        let epoch = channel?.inputEpoch
        let grant = starter?.grant.id
        func authorized() -> Bool {
            guard resultHost != nil else { return false }
            if scope == "A:" + ProjectQuery.root, query == "overview" || query == "activity" {
                return channel == nil && grant != nil && starter?.grant.id == grant
            }
            if query == "activity", channel == nil { return activityScopes.contains(scope) }
            if scope.hasPrefix("F:") { return channel == nil }
            if scope.hasPrefix("P:") || scope.hasPrefix("C:") { return channel == nil && grant != nil && starter?.grant.id == grant }
            guard let channel, !channel.source.isVideo, epoch != nil, channel.inputEpoch == epoch else { return false }
            return scope == "S:" + channel.source.streamID
        }
        guard authorized() else { throw StartError.denied }
        var request = query
        if let grant, scope.hasPrefix("C:"), query.utf8.count > 960, query.hasPrefix("part ") || query.hasPrefix("last ") {
            let ticket = UUID().wireID
            fragment = try ChatFragmentReply(host: account.identity.deviceId.wireID, viewer: peer.deviceId.wireID,
                                             ticket: ticket, part: query, grant: grant)
            request = "fragment " + ticket
        }
        defer { fragment = nil }
        var operation = try StartExchange(action: .terminal, account: account.identity.accountId,
            own: account.publicKeys(), peer: peer, signer: .init(rawRepresentation: account.signing),
            fileRequest: scope + " " + request)
        let (responses, replies) = AsyncThrowingStream<RelayFrame, Error>.makeStream(bufferingPolicy: .bufferingOldest(2))
        resultPending = (operation.id, replies)
        let timeout = Task {
            try await Task.sleep(for: .seconds(15))
            replies.finish(throwing: StartError.timeout)
        }
        defer {
            timeout.cancel()
            replies.finish()
            resultPending = nil
        }
        var iterator = responses.makeAsyncIterator()
        try await send(operation.offer)
        guard let answer = try await iterator.next(), authorized() else { throw StartError.unavailable }
        try Task.checkCancellation()
        try await send(operation.request(after: answer))
        guard let result = try await iterator.next(), authorized(),
              let value = try operation.finish(result).first else { throw StartError.unavailable }
        return value
    }

    // A short-lived directory connection. Never attach a terminal or request its contents.
    func checkActivity(_ watch: ProjectWatch) async throws -> ProjectActivity {
        try await withThrowingTaskGroup(of: ProjectActivity.self) { jobs in
            jobs.addTask {
                try await self.run(computerID: watch.host, selected: nil) { _ in }
                throw StartError.unavailable
            }
            jobs.addTask { try await self.readActivity(watch) }
            jobs.addTask {
                try await Task.sleep(for: .seconds(12))
                throw StartError.timeout
            }
            defer { jobs.cancelAll() }
            guard let result = try await jobs.next() else { throw StartError.unavailable }
            return result
        }
    }

    private func readActivity(_ watch: ProjectWatch) async throws -> ProjectActivity {
        while !receivedDirectory { try await Task.sleep(for: .milliseconds(50)) }
        guard resultHost?.0.identity.deviceId == watch.owner,
              resultHost?.1.deviceId == watch.host else { throw StartError.unavailable }
        let text = try await results("S:" + watch.session.wireID, "activity")
        return try ProjectActivity(text)
    }

    func run(computerID: UUID?, selected: ViewerTarget?, update: @escaping @Sendable @MainActor (ViewerEvent) throws -> Void) async throws {
        guard let saved = try await client.load() else { throw StreamError.unpaired }
        let account = try await client.verify(saved, secret: nil, publish: false)
        guard let peer = account.peers.first(where: { computerID == nil || computerID == $0.deviceId })
        else { throw StreamError.unverified }
        guard var url = URLComponents(url: account.origin, resolvingAgainstBaseURL: false),
              url.scheme == "https" else { throw StreamError.protocolMismatch }
        url.scheme = "wss"
        url.path = "/v1/terminals/stream"
        guard let endpoint = url.url else { throw StreamError.protocolMismatch }
        var request = URLRequest(url: endpoint)
        request.setValue("Bearer " + account.credential, forHTTPHeaderField: "Authorization")
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.httpCookieStorage = nil
        config.urlCredentialStorage = nil
        let address = try await client.route(account.origin, pin: account.pin)
        try VPNRoute.apply(config, origin: account.origin, pin: account.pin, candidate: address)
        try await update(.route(address.isEmpty ? (VPNRoute.supported(account.origin, pin: account.pin) ? "LAN" : "Direct") : "VPN"))
        let session = URLSession(configuration: config, delegate: ServerTrust(account.pin), delegateQueue: nil)
        let task = session.webSocketTask(with: request)
        task.maximumMessageSize = 512 * 1024
        socket = task
        defer {
            channel = nil
            task.cancel(with: .goingAway, reason: nil)
            session.invalidateAndCancel()
            socket = nil
        }
        try Task.checkCancellation()
        task.resume()
        try await withTaskCancellationHandler {
            try await withThrowingTaskGroup(of: Void.self) { jobs in
                jobs.addTask {
                    try await self.receive(task, account: account, peer: peer, selected: selected, update: update)
                }
                jobs.addTask {
                    try await self.monitor(account, peer: peer, selected: selected != nil)
                }
                jobs.addTask { try await self.measureLatency(update) }
                jobs.addTask { [client] in
                    while true {
                        try await Task.sleep(for: .seconds(12))
                        // Keep a responsive socket during isolated health probe failures.
                        let next = try? await client.route(account.origin, pin: account.pin)
                        if let next, next != address { throw StreamError.timeout }
                    }
                }
                defer {
                    task.cancel(with: .goingAway, reason: nil)
                    jobs.cancelAll()
                }
                try await jobs.next()
            }
        } onCancel: { task.cancel(with: .goingAway, reason: nil) }
    }

    private func measureLatency(_ update: @escaping @Sendable @MainActor (ViewerEvent) throws -> Void) async throws {
        defer { pingStarted = nil }
        while !Task.isCancelled {
            try await Task.sleep(for: .seconds(1))
            guard welcomed, let socket else { continue }
            if let started = pingStarted {
                if started.duration(to: .now) >= .seconds(10) { throw StreamError.timeout }
                continue
            }
            let start = ContinuousClock.now
            pingStarted = start
            socket.sendPing { [weak self] error in
                guard error == nil else { return }
                let sample = RelayLatency(start.duration(to: .now))
                Task { await self?.pong(start, sample: sample, update: update) }
            }
            try await Task.sleep(for: .seconds(4))
        }
    }

    private func pong(_ start: ContinuousClock.Instant, sample: RelayLatency,
                      update: @Sendable @MainActor (ViewerEvent) throws -> Void) async {
        guard socket != nil, pingStarted == start else { return }
        pingStarted = nil
        try? await update(.latency(sample))
    }

    private func monitor(_ account: Enrollment, peer: PeerKeys, selected: Bool) async throws {
        try await Task.sleep(for: .seconds(15))
        if waitingForSession { throw StreamError.withdrawn }
        guard receivedDirectory, !selected || channel?.hasPicture == true else { throw StreamError.timeout }
        var waiting = false
        while !Task.isCancelled {
            if selected, channel?.hasPicture == false || channel?.awaitingSnapshot == true {
                if waiting { throw StreamError.timeout }
                waiting = true
            } else { waiting = false }
            guard let current = try await client.load(), current.identity.deviceId == account.identity.deviceId,
                  current.identity.accountId == account.identity.accountId,
                  current.peers.contains(peer),
                  try await client.verify(current, secret: nil, publish: false).peers.contains(peer)
            else { throw StreamError.unverified }
            try await Task.sleep(for: .seconds(15))
        }
    }

    func resize(cols: Int, rows: Int, epoch: UUID) async throws {
        try Task.checkCancellation()
        guard socket?.state == .running,
              let frame = try channel?.resize(cols: cols, rows: rows, epoch: epoch) else { throw StreamError.inputRefused }
        try await send(frame)
        // Updated hosts acknowledge by publishing the resized grid. Older hosts ignore this record.
        for _ in 0..<30 {
            try await Task.sleep(for: .milliseconds(100))
            guard channel?.inputEpoch == epoch else { throw StreamError.inputRefused }
            if channel?.screen?.width == cols, channel?.screen?.lines.count == rows { return }
        }
        throw StreamError.timeout
    }

    func submitFileAction(_ action: DesktopFilePage.Action, sequence: Int64, epoch: UUID) async throws {
        guard let screen = channel?.screen, screen.expected == sequence, channel?.awaitingSnapshot == false,
              let bytes = DesktopFilePage.input(action, lines: screen.promptLines) else { throw StreamError.inputRefused }
        try await submit(bytes, epoch: epoch)
    }

    // Drop stale or excess motion. A drag must never turn into shell input after Codex exits.
    func wheel(steps: Int, column: Int, row: Int, epoch: UUID) async {
        guard !sending, channel?.inputEpoch == epoch, channel?.awaitingSnapshot == false,
              let bytes = channel?.screen?.wheelInput(steps: steps, column: column, row: row) else { return }
        try? await submit(bytes, epoch: epoch)
    }

    func submit(_ bytes: Data, epoch: UUID) async throws {
        try Task.checkCancellation()
        guard !sending, socket?.state == .running,
              let frame = try channel?.input(bytes, epoch: epoch) else { throw StreamError.inputRefused }
        try await transmit(frame)
    }

    func submit(_ event: ScreenInput, epoch: UUID) async throws {
        try Task.checkCancellation()
        guard !sending, socket?.state == .running,
              let frame = try channel?.control(event, epoch: epoch) else { throw StreamError.inputRefused }
        try await transmit(frame)
    }

    private func transmit(_ frame: RelayFrame) async throws {
        sending = true
        defer { sending = false }
        do {
            try await send(frame)
        } catch {
            // Delivery may be ambiguous. Close the stream, never resend.
            channel = nil
            socket?.cancel(with: .goingAway, reason: nil)
            throw error
        }
    }

    private func withdrawEmulators() {
        emulatorHost = nil
        stopTarget = nil
        savedDevices = []
        if pending?.emulator == true { pending?.replies.finish(throwing: StartError.unavailable) }
    }

    private func check(_ action: StartAction, grant: UUID, historyEpoch: UUID?) throws {
        try Task.checkCancellation()
        let currentID = action.emulator ? emulatorHost?.id : starter?.grant.id
        guard currentID == grant, socket?.state == .running else { throw StartError.unavailable }
        if let historyEpoch {
            // The one project request permitted while a terminal is attached. Recheck
            // this grant at each step of the same authenticated start exchange.
            guard case .project(let query) = action, query.op == .results,
                  let channel, !channel.source.isVideo, channel.inputEpoch == historyEpoch,
                  channel.source.sourceDeviceId == starter?.peer.deviceId.wireID else { throw StartError.denied }
            return
        }
        switch action {
        case .terminal, .list, .project, .computer: guard channel == nil else { throw StartError.denied }
        case .manage(let terminal, _, let epoch):
            guard channel?.inputEpoch == epoch, channel?.source.streamID == terminal.sessionId,
                  terminal.sourceDeviceId == starter?.peer.deviceId.wireID else { throw StartError.denied }
        case .start(let name, _):
            guard channel == nil, savedDevices.contains(name) else { throw StartError.denied }
        case .stop(let app, let epoch):
            guard stopTarget == app, channel?.inputEpoch == epoch else { throw StartError.denied }
        }
    }

    func perform(_ action: StartAction, grant: UUID, password: String = "",
                 historyEpoch: UUID? = nil) async throws -> [String] {
        try check(action, grant: grant, historyEpoch: historyEpoch)
        guard pending == nil else { throw StartError.busy }
        let host: (account: Enrollment, peer: PeerKeys)
        if action.emulator, let emulatorHost {
            host = (emulatorHost.account, emulatorHost.peer)
        } else if !action.emulator, let starter, starter.grant.password == !password.isEmpty {
            host = (starter.account, starter.peer)
        } else { throw StartError.denied }
        var operation = try StartExchange(action: action, account: host.account.identity.accountId,
            own: host.account.publicKeys(), peer: host.peer, signer: .init(rawRepresentation: host.account.signing))
        let (responses, replies) = AsyncThrowingStream<RelayFrame, Error>.makeStream(bufferingPolicy: .bufferingOldest(2))
        pending = (operation.id, action.emulator, replies)
        let deadline = ContinuousClock.now.advanced(by: .seconds(15))
        var timeout = Task {
            try await Task.sleep(for: .seconds(10))
            replies.finish(throwing: StartError.timeout)
        }
        var confirmedEnd = false
        defer {
            timeout.cancel()
            replies.finish()
            pending = nil
            // The desktop can unpublish either side of the signed reply. Keep
            // ignoring the expected withdrawal until the viewer switches tabs.
            if !confirmedEnd { ending = nil }
        }
        var iterator = responses.makeAsyncIterator()
        try await send(operation.offer)
        guard let answer = try await iterator.next() else { throw StartError.unavailable }
        timeout.cancel()
        try check(action, grant: grant, historyEpoch: historyEpoch)
        let request = try operation.request(after: answer, password: password)
        timeout = Task {
            if !action.emulator {
                try await Task.sleep(until: deadline, clock: .continuous)
            } else {
                try await Task.sleep(for: .seconds(action == .list ? 5 : 320))
            }
            replies.finish(throwing: StartError.timeout)
        }
        try check(action, grant: grant, historyEpoch: historyEpoch)
        if case .manage(let item, nil, _) = action { ending = item.sessionId }
        try await send(request)
        guard let result = try await iterator.next() else { throw StartError.unavailable }
        let names = try operation.finish(result)
        confirmedEnd = ending != nil
        if action == .list, emulatorHost?.id == grant { savedDevices = names }
        return names
    }

    private func send(_ frame: RelayFrame) async throws {
        guard let socket else { throw StreamError.withdrawn }
        if frame.type == "screen_key_request" { lastKeyRequest = .now }
        try await socket.send(.string(String(decoding: JSONEncoder().encode(frame), as: UTF8.self)))
    }

    private func receive(_ task: URLSessionWebSocketTask, account: Enrollment, peer: PeerKeys,
                         selected: ViewerTarget?, update: @Sendable @MainActor (ViewerEvent) throws -> Void) async throws {
        defer {
            channel = nil
            withdrawEmulators()
            resultHost = nil
            activityScopes = []
            resultPending?.replies.finish(throwing: StartError.unavailable)
            starter = nil
            pending?.replies.finish(throwing: StartError.unavailable)
        }
        var emulatorStarts = false
        try await send(RelayFrame(type: "client_hello", protocol: 4))
        let decoder = JSONDecoder()
        while !Task.isCancelled {
            let text: String
            switch try await task.receive() {
            case .data(let bytes):
                guard welcomed, selected?.isVideo == true, channel != nil else { throw StreamError.invalidFrame }
                if let packet = try channel?.video(bytes) {
                    try await update(.video(packet, channel?.inputEpoch))
                } else {
                    try await update(.control(nil))
                    if let lastKeyRequest, lastKeyRequest.duration(to: .now) >= .seconds(1),
                       case .app(let app) = selected {
                        try await send(RelayFrame(type: "screen_key_request", sourceDeviceId: app.sourceDeviceId,
                                                  screenId: app.screenId))
                    }
                }
                continue
            case .string(let value): text = value
            @unknown default: throw StreamError.invalidFrame
            }
            let bytes = Data(text.utf8)
            let frame = try decoder.decode(RelayFrame.self, from: bytes)
            if !welcomed {
                guard frame.type == "hello", frame.protocol == 4 else { throw StreamError.protocolMismatch }
                emulatorStarts = frame.emulatorStarts == true
                if frame.results == true { resultHost = (account, peer) }
                welcomed = true
                continue
            }
            switch frame.type {
            case "failure" where frame.code == "files_unavailable":
                resultPending?.replies.finish(throwing: StartError.unavailable)
            case "start_exchange" where frame.kind?.hasPrefix("files_") == true:
                if var upload = fragment, starter?.grant.id == upload.grant, channel == nil,
                   frame.kind == "files_offer" || frame.kind == "files_request" {
                    if let response = try? upload.receive(frame, account: account.identity.accountId,
                        own: account.publicKeys(), peer: peer, signer: .init(rawRepresentation: account.signing)) {
                        fragment = frame.kind == "files_request" ? nil : upload
                        try await send(response)
                    }
                } else if let resultPending, resultPending.id == frame.requestId { resultPending.replies.yield(frame) }
            case "start_exchange":
                if let pending, (frame.emulator ?? false) == pending.emulator, frame.requestId == pending.id {
                    pending.replies.yield(frame)
                }
            case "failure" where frame.code == "avd_busy" || frame.code == "avd_unavailable":
                if let pending, pending.emulator {
                    pending.replies.finish(throwing: frame.code == "avd_busy" ? StartError.busy : StartError.unavailable)
                }
            case "failure" where frame.code == "start_busy" || frame.code == "start_unavailable":
                if let pending, !pending.emulator {
                    pending.replies.finish(throwing: frame.code == "start_busy" ? StartError.busy : StartError.unavailable)
                }
            case "directory":
                struct Directory: Decodable {
                    let sources: [SharedTerminal]
                    let screens: [SharedApp]?
                    struct Host: Decodable {
                        let deviceId: String
                        let password: Bool?
                    }
                    let starters: [Host]?
                    let emulatorHosts: [Host]?
                }
                let directory = try decoder.decode(Directory.self, from: bytes)
                let apps = (directory.screens ?? []).filter {
                    $0.sourceDeviceId == peer.deviceId.wireID && (1...64).contains($0.screenId.utf8.count)
                        && (1...80).contains($0.title.utf16.count) && (1...8192).contains($0.width)
                        && (1...8192).contains($0.height)
                }
                guard apps.count <= 2, Set(apps.map(\.id)).count == apps.count else { throw StreamError.invalidFrame }
                let sources = directory.sources.filter {
                    $0.sourceDeviceId == peer.deviceId.wireID && (1...64).contains($0.sessionId.utf8.count)
                        && (1...80).contains($0.title.utf16.count) && (1...1000).contains($0.cols)
                        && (1...500).contains($0.rows)
                }
                guard sources.count <= 6, Set(sources.map(\.id)).count == sources.count else { throw StreamError.invalidFrame }
                let advertised = directory.emulatorHosts?.contains { $0.deviceId == peer.deviceId.wireID } == true
                if emulatorStarts && advertised {
                    if emulatorHost == nil { emulatorHost = (UUID(), account, peer) }
                    if case .app(let selectedApp) = selected {
                        stopTarget = apps.first {
                            $0.id == selectedApp.id && $0.title == selectedApp.title && StartAction.canStop($0)
                        }
                    }
                } else { withdrawEmulators() }
                try await update(.emulators(emulatorHost?.id, stopTarget))
                if selected?.isVideo != true {
                    let hosts = directory.starters?.filter { $0.deviceId == peer.deviceId.wireID } ?? []
                    let password = hosts.count == 1 ? hosts.first?.password : nil
                    if starter?.grant.password != password {
                        if pending?.emulator == false { pending?.replies.finish(throwing: StartError.unavailable) }
                        starter = password.map {
                            (TerminalStartGrant(account: account.identity.accountId, viewer: account.identity.deviceId,
                                                peer: peer, password: $0), account, peer)
                        }
                    }
                }
                if let selected {
                    let current: ViewerTarget
                    switch selected {
                    case .terminal(let terminal):
                        if ending == terminal.sessionId && !sources.contains(where: { $0.id == terminal.id }) {
                            channel = nil
                            continue
                        }
                        // A desktop may re-publish later than the viewer reconnects.
                        // Keep the initial handshake deadline, without authorizing input.
                        guard let item = sources.first(where: { $0.id == terminal.id }) else {
                            if !receivedDirectory { waitingForSession = true; continue }
                            throw StreamError.withdrawn
                        }
                        waitingForSession = false
                        try await update(.sessions(sources, starter?.grant))
                        current = .terminal(item)
                    case .app(let app):
                        guard let item = apps.first(where: { $0.id == app.id }) else {
                            if !receivedDirectory { waitingForSession = true; continue }
                            throw StreamError.withdrawn
                        }
                        waitingForSession = false
                        current = .app(item)
                    }
                    if !receivedDirectory {
                        channel = try TerminalChannel(source: current, account: account.identity.accountId,
                            own: account.publicKeys(), peer: peer, signer: .init(rawRepresentation: account.signing))
                        guard let offer = channel?.offer else { throw StreamError.authentication }
                        if current.isVideo {
                            try await send(RelayFrame(type: "screen_attach", sourceDeviceId: current.sourceDeviceId,
                                                      screenId: current.streamID))
                        } else {
                            try await send(RelayFrame(type: "attach", sourceDeviceId: current.sourceDeviceId,
                                                      sessionId: current.streamID))
                        }
                        try await send(offer)
                    } else if case .terminal(let terminal) = current {
                        channel?.permission(terminal.input == true)
                        if let screen = channel?.screen { try await update(.screen(screen, channel?.inputEpoch)) }
                    } else if case .app(let app) = current {
                        channel?.permission(app.control == true)
                        try await update(.control(channel?.inputEpoch))
                    }
                } else {
                    activityScopes = Set(sources.filter { $0.input == true }.map { "S:" + $0.sessionId })
                    try await update(.directory(sources, apps, starter?.grant))
                }
                receivedDirectory = true
            case "failure" where frame.code == "input_refused": throw StreamError.inputRefused
            case "failure", "hello": throw StreamError.invalidFrame
            default:
                guard let selected, frame.sourceDeviceId == selected.sourceDeviceId else { continue }
                if frame.type == "exchange" {
                    if let response = try channel?.receiveExchange(frame) {
                        if selected.isVideo { try await update(.control(nil)) }
                        try await send(response)
                    }
                    if let screen = channel?.screen { try await update(.screen(screen, channel?.inputEpoch)) }
                } else if selected.isVideo {
                    if frame.type == "screen_closed", frame.screenId == selected.streamID { throw StreamError.withdrawn }
                } else if frame.sessionId == selected.streamID {
                    switch frame.type {
                    case "closed":
                        if ending == selected.streamID { channel = nil; continue }
                        throw StreamError.withdrawn
                    case "resync": throw StreamError.gap
                    case "snapshot", "output", "resized":
                        try channel?.apply(frame)
                        if let screen = channel?.screen { try await update(.screen(screen, channel?.inputEpoch)) }
                    default: break
                    }
                }
            }
        }
    }
}
