import SwiftUI

// One ordered sender per grant. Coalesce only adjacent moves so a slow socket
// never turns the end of one swipe into the start of another.
@MainActor @Observable
final class SharedAppControls {
    private let stream: TerminalStream
    let epoch: UUID
    private var queue: [ScreenInput] = []
    private var worker: Task<Void, Never>?
    private(set) var failed = false
    private(set) var touching = false
    private var stopped = false

    init(stream: TerminalStream, epoch: UUID) {
        self.stream = stream
        self.epoch = epoch
    }

    var busy: Bool { touching || worker != nil }

    func stop() {
        stopped = true
        worker?.cancel()
        queue.removeAll()
        touching = false
    }

    func send(_ event: ScreenInput) {
        guard !stopped else { return }
        if case .touch(let phase, _) = event {
            guard (phase == .down) != touching else { return }
            touching = phase == .down || phase == .move
            if phase == .move, case .touch(.move, _) = queue.last {
                queue[queue.count - 1] = event
                return
            }
        }
        guard queue.count < 32 else {
            failed = true
            stop()
            return
        }
        queue.append(event)
        guard worker == nil else { return }
        worker = Task {
            defer { worker = nil }
            do {
                while !queue.isEmpty {
                    try Task.checkCancellation()
                    try await stream.submit(queue.removeFirst(), epoch: epoch)
                    // The relay allows up to 120 events in one second.
                    try await Task.sleep(for: .milliseconds(10))
                }
            } catch {
                if !stopped { failed = true }
                stop()
            }
        }
    }
}

struct SharedAppToolbar: View {
    let controls: SharedAppControls
    @State private var draft = ""
    @State private var typing = false
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: 6) {
            HStack {
                key(.back, "Android back", "chevron.backward")
                key(.home, "Android home", "circle")
                key(.recents, "Recent apps", "square.on.square")
                Spacer()
                Button(typing ? "Hide keyboard" : "Show keyboard",
                       systemImage: typing ? "keyboard.chevron.compact.down" : "keyboard") {
                    typing.toggle()
                    if !typing { draft = "" }
                }
            }
            if typing {
                HStack {
                    TextField("Text for shared app", text: $draft)
                        .textFieldStyle(.roundedBorder).autocorrectionDisabled()
                        .textInputAutocapitalization(.never).focused($focused)
                        .onSubmit { sendText() }
                    Button("Send text", systemImage: "paperplane", action: sendText)
                        .disabled(draft.isEmpty || draft.utf16.count > 500)
                    key(.delete, "Backspace", "delete.left")
                    key(.enter, "Enter", "return")
                }
                if draft.utf16.count > 500 {
                    Text("Shorten the message to 500 UTF-16 units.").font(.caption)
                }
            }
        }
        .onChange(of: typing) { focused = typing }
        .labelStyle(.iconOnly).buttonStyle(.bordered)
        .padding(.horizontal).padding(.bottom, 4)
        .privacySensitive()
    }

    private func key(_ key: ScreenInput.Key, _ name: String, _ symbol: String) -> some View {
        Button(name, systemImage: symbol) { controls.send(.key(key)) }
    }

    private func sendText() {
        guard (1...500).contains(draft.utf16.count) else { return }
        controls.send(.text(draft))
        draft = ""
    }
}
