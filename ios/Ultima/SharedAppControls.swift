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
    @Binding var typing: Bool
    let desktop: Bool
    @State private var draft = ""
    @State private var direct = false
    @State private var warning: String?
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: 0) {
            if typing, let warning {
                Text(warning).font(.caption).foregroundStyle(.secondary)
            }
            HStack(spacing: 6) {
                if !typing {
                    if !desktop {
                        key(.back, "Android back", "chevron.backward")
                        key(.home, "Android home", "circle")
                        key(.recents, "Recent apps", "square.on.square")
                    }
                    Button {
                        typing = true
                    } label: {
                        Label(draft.isEmpty ? "Show keyboard" : "Resume draft", systemImage: "keyboard")
                            .frame(maxWidth: .infinity, minHeight: 40)
                    }
                } else {
                    Menu {
                        Button(direct ? "Draft text" : "Type directly",
                               systemImage: direct ? "square.and.pencil" : "keyboard") {
                            direct.toggle()
                            warning = nil
                        }.disabled(!draft.isEmpty)
                        key(.delete, "Backspace", "delete.left")
                        key(.left, "Left", "arrow.left")
                        key(.right, "Right", "arrow.right")
                        key(.back, desktop ? "Escape" : "Android back", "escape")
                    } label: {
                        Image(systemName: "ellipsis.circle").frame(width: 36, height: 44)
                    }.accessibilityLabel("Keyboard options")
                    if direct {
                        DirectKeyboard(input: typeKey).frame(width: 1, height: 1)
                        Text("Direct typing").font(.subheadline).frame(maxWidth: .infinity, alignment: .leading)
                        key(.delete, "Backspace", "delete.left")
                    } else {
                        TextField("Text for shared app", text: $draft, axis: .vertical)
                            .lineLimit(1...3).textFieldStyle(.roundedBorder)
                            .focused($focused)
                            .onAppear { focused = true }
                            .onChange(of: draft) { warning = nil }
                    }
                    if draft.isEmpty {
                        key(.enter, "Enter", "return")
                    } else {
                        Button("Insert") { insert() }
                            .disabled(draft.utf16.count > 500)
                    }
                    Button("Hide keyboard", systemImage: "keyboard.chevron.compact.down") {
                        typing = false
                    }.labelStyle(.iconOnly).frame(width: 40, height: 44)
                }
            }
            .simultaneousGesture(DragGesture(minimumDistance: 24).onEnded {
                if $0.translation.height > 32 { typing = false }
            })
            if typing && draft.utf16.count > 500 {
                Text("Shorten the message to 500 UTF-16 units.").font(.caption)
            }
        }
        .padding(.horizontal, 8).padding(.vertical, 3).background(.bar)
        .privacySensitive()
    }

    private func key(_ key: ScreenInput.Key, _ name: String, _ symbol: String) -> some View {
        Button(name, systemImage: symbol) { controls.send(.key(key)) }
            .labelStyle(.iconOnly).frame(minWidth: 36, minHeight: 40)
    }

    private func insert() {
        guard (1...500).contains(draft.utf16.count) else { return }
        guard accepts(draft) else { return }
        controls.send(.text(draft))
        draft = ""
        focused = true
    }

    private func accepts(_ text: String) -> Bool {
        guard !text.unicodeScalars.contains(where: CharacterSet.controlCharacters.union(.newlines).contains) else {
            warning = "Insert one line at a time. Use Enter separately."
            return false
        }
        guard desktop || text.utf8.allSatisfy({ $0 < 128 }) else {
            warning = "The Android emulator only accepts ASCII. Use its on-screen keyboard for other languages."
            return false
        }
        return true
    }

    private func typeKey(_ text: String?) {
        guard typing, direct else { return }
        guard let text else { controls.send(.key(.delete)); return }
        warning = nil
        if text == "\n" || text == "\r" {
            controls.send(.key(.enter))
        } else if (1...500).contains(text.utf16.count) {
            if accepts(text) { controls.send(.text(text)) }
        } else {
            warning = "Use Draft text to review the input."
        }
    }
}
