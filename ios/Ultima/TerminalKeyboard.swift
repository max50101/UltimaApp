import SwiftUI

struct TerminalKeyboard: View {
    let stream: TerminalStream
    let epoch: UUID
    @Binding var expanded: Bool
    @Binding var following: Bool
    let fullScreen: Bool
    @State private var composing = false
    @State private var draft = ""
    @State private var queue: [Data] = []
    @State private var pending: Task<Void, Never>?
    @State private var warning: String?
    @State private var interrupted = false
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: 0) {
            if let warning {
                Text(warning).font(.caption).foregroundStyle(.secondary)
            }
            if interrupted {
                Button("Resume typing") { interrupted = false; warning = nil }
            } else if expanded {
                shortcuts
                    .contentShape(Rectangle())
                    .simultaneousGesture(DragGesture(minimumDistance: 24).onEnded {
                        if $0.translation.height > 32 { expanded = false }
                    })
                if composing {
                    draftBar
                } else {
                    DirectKeyboard { text in
                        if let text {
                            if let bytes = TerminalInput.direct(text) { send(bytes) }
                            else { warning = "Use Draft to review pasted text." }
                        }
                        else { send([127]) }
                    }
                    .frame(width: 1, height: 1)
                }
            } else if !fullScreen {
                Button(draft.isEmpty ? "Show keyboard" : "Resume draft", systemImage: "keyboard") {
                    expanded = true
                    following = true
                }.frame(minHeight: 40)
            }
        }
        .padding(.horizontal, 6).background(.bar)
        .privacySensitive()
        .onDisappear {
            pending?.cancel()
            queue.removeAll()
        }
    }

    private var shortcuts: some View {
        HStack(spacing: 0) {
            Button("Esc") { send([27]) }
            Menu("Ctrl") {
                Button("Ctrl-C · Interrupt") { send([3]) }
                ForEach(Array("ABDEFGHIJKLMNOPQRSTUVWXYZ".utf8), id: \.self) { code in
                    Button("Ctrl-\(String(UnicodeScalar(code)))") { send([code - 64]) }
                }
            }
            Button("Tab") { send([9]) }
            arrow("left", 68)
            arrow("up", 65)
            arrow("down", 66)
            arrow("right", 67)
            Menu {
                Button(composing ? "Direct typing" : "Draft command",
                       systemImage: composing ? "keyboard" : "square.and.pencil") {
                    composing.toggle()
                }.disabled(!draft.isEmpty)
                Button("Ctrl-C") { send([3]) }
                Button("Home") { send([27, 91, 72]) }
                Button("End") { send([27, 91, 70]) }
                Button("PgUp") { send([27, 91, 53, 126]) }
                Button("PgDn") { send([27, 91, 54, 126]) }
                Button("Delete") { send([27, 91, 51, 126]) }
                Button("Backspace") { send([127]) }
            } label: { Label("More keys", systemImage: "ellipsis.circle") }
            Button("Hide keyboard", systemImage: "keyboard.chevron.compact.down") { expanded = false }
        }
        .labelStyle(.iconOnly).font(.subheadline.weight(.medium))
        .buttonStyle(TerminalKeyStyle())
        .frame(height: 40)
    }

    private var draftBar: some View {
        HStack {
            TextField("Terminal input", text: $draft)
                .font(.body.monospaced()).textFieldStyle(.roundedBorder)
                .textInputAutocapitalization(.never).autocorrectionDisabled().focused($focused)
                .onAppear { focused = true }
                .onSubmit { submit(enter: true) }
                .onChange(of: draft) { warning = nil }
            PasteButton(payloadType: String.self) { values in
                guard let text = values.first, values.count == 1,
                      TerminalInput.text(draft + text, enter: false) != nil else {
                    warning = "Paste one line of up to 4096 UTF-8 bytes."
                    return
                }
                draft += text
            }
            Button("Send text", systemImage: "paperplane") { submit(enter: false) }.disabled(draft.isEmpty)
            Button("Enter", systemImage: "return") { submit(enter: true) }
        }.labelStyle(.iconOnly).buttonStyle(.bordered)
    }

    private func arrow(_ direction: String, _ code: UInt8) -> some View {
        Button("Arrow \(direction)", systemImage: "arrow.\(direction)") { send([27, 91, code]) }
    }

    private func submit(enter: Bool) {
        guard let bytes = TerminalInput.text(draft, enter: enter) else {
            warning = "Use one line without control characters. The limit is 4096 UTF-8 bytes including Enter."
            return
        }
        if send(bytes) { draft = "" }
    }

    private func send(_ bytes: [UInt8]) { send(Data(bytes)) }

    // Only one write may be in flight per grant. Never retry an uncertain input.
    @discardableResult
    private func send(_ bytes: Data) -> Bool {
        guard expanded, !interrupted else { return false }
        guard queue.count < 64 else {
            interrupt()
            return false
        }
        following = true
        warning = nil
        queue.append(bytes)
        guard pending == nil else { return true }
        pending = Task {
            defer { pending = nil }
            do {
                while !queue.isEmpty {
                    try Task.checkCancellation()
                    try await stream.submit(queue.removeFirst(), epoch: epoch)
                }
            } catch {
                if !Task.isCancelled { interrupt() }
            }
        }
        return true
    }

    private func interrupt() {
        queue.removeAll()
        interrupted = true
        expanded = false
        warning = "Input interrupted. Check the terminal before continuing."
    }
}

struct TerminalKeyStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label.frame(maxWidth: .infinity, minHeight: 40)
            .contentShape(Rectangle())
            .background(.tint.opacity(configuration.isPressed ? 0.18 : 0), in: RoundedRectangle(cornerRadius: 8))
    }
}

// No local text buffer. The remote app owns editing.
struct DirectKeyboard: UIViewRepresentable {
    let input: (String?) -> Void

    func makeUIView(context: Context) -> Receiver { Receiver() }
    func updateUIView(_ view: Receiver, context: Context) { view.input = input }
    static func dismantleUIView(_ view: Receiver, coordinator: ()) {
        view.input = nil
        view.resignFirstResponder()
    }

    final class Receiver: UIView, UIKeyInput {
        var input: ((String?) -> Void)?
        var hasText: Bool { true }
        override var canBecomeFirstResponder: Bool { true }
        var autocorrectionType: UITextAutocorrectionType = .no
        var autocapitalizationType: UITextAutocapitalizationType = .none
        var smartDashesType: UITextSmartDashesType = .no
        var smartQuotesType: UITextSmartQuotesType = .no
        var smartInsertDeleteType: UITextSmartInsertDeleteType = .no
        var spellCheckingType: UITextSpellCheckingType = .no

        override func didMoveToWindow() {
            super.didMoveToWindow()
            if window != nil { becomeFirstResponder() }
        }

        func insertText(_ text: String) { input?(text) }
        func deleteBackward() { input?(nil) }
    }
}
