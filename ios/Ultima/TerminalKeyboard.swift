import SwiftUI

struct TerminalKeyboard: View {
    let stream: TerminalStream
    let epoch: UUID
    @Environment(\.verticalSizeClass) private var vertical
    @State private var expanded = false
    @State private var draft = ""
    @State private var pending: Task<Void, Never>?
    @State private var warning: String?
    @FocusState private var focused: Bool

    var body: some View {
        VStack(spacing: vertical == .compact ? 1 : 6) {
            if let warning {
                Text(warning).font(.caption).foregroundStyle(.secondary)
            }
            if expanded {
                if vertical != .compact {
                    ScrollView(.horizontal) { specialKeys }
                        .scrollIndicators(.hidden).disabled(pending != nil)
                }
                HStack {
                    if vertical == .compact {
                        Menu("Keys", systemImage: "command") { specialKeys }.disabled(pending != nil)
                    }
                    TextField("Terminal input", text: $draft)
                        .font(.body.monospaced()).textFieldStyle(.roundedBorder)
                        .textInputAutocapitalization(.never).autocorrectionDisabled().focused($focused)
                        .onSubmit { submit(enter: true) }
                        .onChange(of: draft) { warning = nil }
                    PasteButton(payloadType: String.self) { values in
                        guard let text = values.first, values.count == 1,
                              TerminalInput.text(draft + text, enter: false) != nil else {
                            warning = "Paste one line of up to 4096 UTF-8 bytes."
                            return
                        }
                        draft += text
                    }.disabled(pending != nil)
                    Button("Send text", systemImage: "paperplane") { submit(enter: false) }
                        .disabled(draft.isEmpty || pending != nil)
                    Button("Enter", systemImage: "return") { submit(enter: true) }
                        .disabled(pending != nil)
                    Button("Hide keyboard", systemImage: "keyboard.chevron.compact.down") {
                        expanded = false
                    }
                }.labelStyle(.iconOnly).buttonStyle(.bordered)
            } else {
                Button(draft.isEmpty ? "Show keyboard" : "Resume draft", systemImage: "keyboard") { expanded = true }
            }
        }
        .padding(.horizontal, 8).padding(.vertical, vertical == .compact ? 1 : 6).background(.bar)
        .privacySensitive()
        .onChange(of: expanded) { focused = expanded }
        .onDisappear { pending?.cancel() }
    }

    private var specialKeys: some View {
        HStack {
            Button("Esc") { send([27]) }
            Button("Ctrl-C") { send([3]) }
            Menu("Ctrl") {
                ForEach(Array("ABCDEFGHIJKLMNOPQRSTUVWXYZ".utf8), id: \.self) { code in
                    Button("Ctrl-\(String(UnicodeScalar(code)))") { send([code - 64]) }
                }
            }
            Button("Tab") { send([9]) }
            arrow("left", 68)
            arrow("up", 65)
            arrow("down", 66)
            arrow("right", 67)
            Button("Home") { send([27, 91, 72]) }
            Button("End") { send([27, 91, 70]) }
            Button("PgUp") { send([27, 91, 53, 126]) }
            Button("PgDn") { send([27, 91, 54, 126]) }
            Button("Delete") { send([27, 91, 51, 126]) }
            Button("Backspace", systemImage: "delete.left") { send([127]) }
        }.buttonStyle(.bordered)
    }

    private func arrow(_ direction: String, _ code: UInt8) -> some View {
        Button("Arrow \(direction)", systemImage: "arrow.\(direction)") { send([27, 91, code]) }
            .labelStyle(.iconOnly)
    }

    private func submit(enter: Bool) {
        guard pending == nil else { return }
        guard let bytes = TerminalInput.text(draft, enter: enter) else {
            warning = "Use one line without control characters. The limit is 4096 UTF-8 bytes including Enter."
            return
        }
        draft = ""
        send(Array(bytes))
    }

    private func send(_ bytes: [UInt8]) {
        guard pending == nil else { return }
        warning = nil
        pending = Task {
            defer { pending = nil }
            do { try await stream.submit(Data(bytes), epoch: epoch) }
            catch { warning = "Delivery uncertain. Check the terminal before typing again." }
        }
    }
}
