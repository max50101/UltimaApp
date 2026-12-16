import SwiftUI
import UIKit

struct TerminalDisplay: View {
    let screen: TerminalScreen
    let writable: Bool
    @Environment(\.verticalSizeClass) private var vertical
    @AppStorage("terminalFontSize") private var size = 14.0
    @GestureState private var scale = 1.0
    @Binding var frozen: TerminalScreen?

    private var points: CGFloat { min(28, max(8, size * scale)) }

    var body: some View {
        VStack(spacing: 0) {
            HStack(spacing: 12) {
                Label(frozen != nil ? "Paused" : writable ? "Typing allowed" : "View only", systemImage: "lock.fill")
                    .foregroundStyle(.mint)
                Spacer()
                if frozen != nil {
                    Button("Resume live") { frozen = nil }.foregroundStyle(.mint)
                } else {
                    Button("Select text", systemImage: "text.cursor") { frozen = screen }.labelStyle(.iconOnly)
                }
                Menu {
                    Button("Larger text", systemImage: "plus") { size = min(28, size + 2) }
                    Button("Smaller text", systemImage: "minus") { size = max(8, size - 2) }
                    Button("Reset zoom") { size = 14 }
                } label: { Text("\(Int(points)) pt").monospacedDigit() }
            }
            .font(.footnote.weight(.medium)).padding(.horizontal, 12)
            .frame(height: vertical == .compact ? 30 : 40)
            .background(.white.opacity(0.06))

            if let frozen {
                SelectableOutput(text: frozen.plainText, points: points)
            } else {
                ScrollView([.horizontal, .vertical]) {
                    LazyVStack(alignment: .leading, spacing: 0) {
                        ForEach(screen.lines.indices, id: \.self) { row in
                            Text(line(row)).font(.system(size: points, design: .monospaced)).fixedSize()
                        }
                    }.padding(10)
                }
                .onLongPressGesture { frozen = screen }
            }
        }
        .simultaneousGesture(MagnifyGesture()
            .updating($scale) { value, state, _ in state = value.magnification }
            .onEnded { value in size = min(28, max(8, size * value.magnification)) })
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .foregroundStyle(.white)
        .background(Color(red: 0.045, green: 0.07, blue: 0.12))
        .privacySensitive()
    }

    private func line(_ index: Int) -> AttributedString {
        let cells = screen.lines[index]
        var result = AttributedString()
        var start = 0
        while start < cells.count {
            let color = cells[start].color
            var end = start + 1
            while end < cells.count && cells[end].color == color { end += 1 }
            var run = AttributedString(String(String.UnicodeScalarView(cells[start..<end].map(\.scalar))))
            if let color { run.foregroundColor = Self.ink(color) }
            result.append(run)
            start = end
        }
        if screen.cursor && screen.y == index {
            if screen.x >= cells.count {
                result.append(AttributedString(String(repeating: " ", count: screen.x - cells.count + 1)))
            }
            let scalars = result.unicodeScalars
            let pos = scalars.index(scalars.startIndex, offsetBy: screen.x)
            result[pos..<scalars.index(after: pos)].backgroundColor = Color.mint.opacity(0.55)
        }
        return result.characters.isEmpty ? AttributedString(" ") : result
    }

    private static func ink(_ code: Int) -> Color {
        let base: [Color] = [.gray, .red, .green, .yellow, .blue, .purple, .cyan, .white,
                             .gray, .pink, .mint, .yellow, .indigo, .purple, .cyan, .white]
        if code < 16 { return base[code] }
        if code >= 256 {
            let rgb = code - 256
            return Color(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255,
                         blue: Double(rgb & 255) / 255)
        }
        if code >= 232 { return Color(white: Double(8 + 10 * (code - 232)) / 255) }
        let cube = code - 16
        func level(_ n: Int) -> Double { n == 0 ? 0 : Double(55 + n * 40) / 255 }
        return Color(red: level(cube / 36), green: level(cube / 6 % 6), blue: level(cube % 6))
    }
}

// A stable, selectable copy of the visible grid. No escape sequences or clipboard reads.
private struct SelectableOutput: UIViewRepresentable {
    let text: String
    let points: CGFloat

    func makeUIView(context: Context) -> UITextView {
        let view = UITextView()
        view.isEditable = false
        view.isSelectable = true
        view.backgroundColor = .clear
        view.textColor = .white
        view.tintColor = .systemMint
        view.text = text
        view.accessibilityLabel = "Terminal output, paused for selection"
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        if view.font?.pointSize != points {
            view.font = .monospacedSystemFont(ofSize: points, weight: .regular)
        }
    }
}
