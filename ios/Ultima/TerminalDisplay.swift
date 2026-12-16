import SwiftUI
import UIKit

struct TerminalDisplay: View {
    let screen: TerminalScreen
    let writable: Bool
    @Environment(\.verticalSizeClass) private var vertical
    @AppStorage("terminalFontSize") private var size = 14.0
    @GestureState private var scale = 1.0
    @Binding var frozen: TerminalScreen?
    @Binding var keyboardOpen: Bool
    @Binding var following: Bool
    @State private var fit = false
    @State private var available: CGFloat = 0

    private var points: CGFloat {
        guard fit, available > 20 else { return min(28, max(8, size * scale)) }
        let cell = ("M" as NSString).size(withAttributes: [.font: UIFont.monospacedSystemFont(ofSize: 14, weight: .regular)]).width
        return min(28, max(1, (available - 20) * 14 / (CGFloat(screen.width + 1) * cell)))
    }

    var body: some View {
        VStack(spacing: 0) {
            if !keyboardOpen {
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
                        Button(fit ? "Original size" : "Fit width", systemImage: "arrow.left.and.right") {
                            fit.toggle()
                            following = true
                        }
                        Button("Larger text", systemImage: "plus") { fit = false; size = min(28, size + 2) }
                        Button("Smaller text", systemImage: "minus") { fit = false; size = max(8, size - 2) }
                        Button("Reset zoom") { fit = false; size = 14 }
                    } label: { Text(fit ? "Fit" : "\(Int(points)) pt").monospacedDigit() }
                }
                .font(.footnote.weight(.medium)).padding(.horizontal, 12)
                .frame(height: vertical == .compact ? 30 : 40)
                .background(.white.opacity(0.06))
            }

            if let frozen {
                SelectableOutput(text: frozen.plainText, points: points)
            } else {
                TerminalGrid(screen: screen, points: points, following: $following) {
                    guard writable else { return }
                    following = true
                    keyboardOpen = true
                } select: {
                    frozen = screen
                }
                .overlay(alignment: .bottomTrailing) {
                    if !following && screen.cursor {
                        Button("Jump to cursor", systemImage: "scope") { following = true }
                            .font(.caption.bold()).buttonStyle(.borderedProminent).padding(6)
                    }
                }
            }
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { available = $0 }
        .simultaneousGesture(MagnifyGesture()
            .updating($scale) { value, state, _ in state = value.magnification }
            .onEnded { value in
                size = min(28, max(8, (fit ? points : size) * value.magnification))
                fit = false
            })
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .foregroundStyle(.white)
        .background(Color(red: 0.045, green: 0.07, blue: 0.12))
        .privacySensitive()
    }
}

// Keep the grid at a stable width, even when the longest row scrolls away.
private struct TerminalGrid: UIViewRepresentable {
    let screen: TerminalScreen
    let points: CGFloat
    @Binding var following: Bool

    let tap: () -> Void
    let select: () -> Void

    func makeUIView(context: Context) -> Grid {
        let grid = Grid()
        let tap = UITapGestureRecognizer(target: grid, action: #selector(Grid.tapped))
        let hold = UILongPressGestureRecognizer(target: grid, action: #selector(Grid.held))
        tap.require(toFail: hold)
        grid.addGestureRecognizer(tap)
        grid.addGestureRecognizer(hold)
        grid.panGestureRecognizer.addTarget(grid, action: #selector(Grid.dragged))
        grid.isDirectionalLockEnabled = true
        grid.indicatorStyle = .white
        grid.contentInsetAdjustmentBehavior = .never
        grid.accessibilityIdentifier = "terminalGrid"
        return grid
    }

    func updateUIView(_ grid: Grid, context: Context) {
        grid.tap = tap
        grid.selectText = select
        grid.pause = { following = false }
        grid.update(screen, points: points, following: following)
    }

    final class Grid: UIScrollView {
        var tap: (() -> Void)?
        var selectText: (() -> Void)?
        var pause: (() -> Void)?
        private var screen: TerminalScreen?
        private var font = UIFont.monospacedSystemFont(ofSize: 14, weight: .regular)
        private var rowHeight: CGFloat { ceil(font.lineHeight) }
        private var cellWidth: CGFloat = 0
        private var labels: [Int: UILabel] = [:]
        private var trackingCursor = true
        private var lastSize = CGSize.zero

        @objc func tapped() { tap?() }
        @objc func held(_ gesture: UILongPressGestureRecognizer) {
            if gesture.state == .began { selectText?() }
        }

        @objc func dragged() {
            guard panGestureRecognizer.state == .began else { return }
            trackingCursor = false
            pause?()
        }

        func update(_ next: TerminalScreen, points: CGFloat, following: Bool) {
            let previous = screen
            screen = next
            let resized = font.pointSize != points || cellWidth == 0
            if resized {
                font = .monospacedSystemFont(ofSize: points, weight: .regular)
                cellWidth = ("M" as NSString).size(withAttributes: [.font: font]).width
            }
            if following && !trackingCursor { stopScrollingAndZooming() }
            trackingCursor = following
            let extent = CGSize(width: cellWidth * CGFloat(next.width + 1) + 20,
                                height: rowHeight * CGFloat(next.lines.count) + 20)
            if contentSize != extent { contentSize = extent }
            for (row, label) in labels where next.lines.indices.contains(row) {
                if !resized, let previous, previous.width == next.width, previous.y != row, next.y != row,
                   previous.lines.indices.contains(row), previous.lines[row] == next.lines[row] { continue }
                configure(label, row, next)
            }
            revealCursor()
            setNeedsLayout()
        }

        private func revealCursor() {
            guard trackingCursor, let screen, screen.cursor, bounds.width > 0, bounds.height > 0 else { return }
            let cursor = CGRect(x: 10 + CGFloat(screen.x) * cellWidth, y: 10 + CGFloat(screen.y) * rowHeight,
                                width: cellWidth, height: rowHeight)
            scrollRectToVisible(cursor.insetBy(dx: -min(32, bounds.width / 8), dy: -6), animated: false)
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let screen else { return }
            if lastSize != bounds.size {
                lastSize = bounds.size
                revealCursor()
            }
            let first = max(0, Int((bounds.minY - 10) / rowHeight))
            let end = max(first, min(screen.lines.count, Int(bounds.maxY / rowHeight) + 1))
            for (row, label) in labels where !(first..<end).contains(row) {
                label.removeFromSuperview()
                labels[row] = nil
            }
            for row in first..<end where labels[row] == nil {
                let label = UILabel()
                labels[row] = label
                configure(label, row, screen)
                addSubview(label)
            }
        }

        private func configure(_ label: UILabel, _ index: Int, _ screen: TerminalScreen) {
            label.frame = CGRect(x: 10, y: 10 + CGFloat(index) * rowHeight,
                                 width: contentSize.width - 20, height: rowHeight)
            label.lineBreakMode = .byClipping
            let cells = screen.lines[index]
            let result = NSMutableAttributedString()
            var start = 0
            while start < cells.count {
                let color = cells[start].color
                var end = start + 1
                while end < cells.count && cells[end].color == color { end += 1 }
                let text = String(String.UnicodeScalarView(cells[start..<end].map(\.scalar)))
                result.append(NSAttributedString(string: text, attributes: [
                    .foregroundColor: color.map(TerminalGrid.ink) ?? UIColor.white, .font: font
                ]))
                start = end
            }
            if screen.cursor && screen.y == index {
                if screen.x >= cells.count {
                    result.append(NSAttributedString(string: String(repeating: " ", count: screen.x - cells.count + 1),
                                                     attributes: [.font: font]))
                }
                let scalars = result.string.unicodeScalars
                let pos = scalars.index(scalars.startIndex, offsetBy: screen.x)
                result.addAttribute(.backgroundColor, value: UIColor.systemMint.withAlphaComponent(0.55),
                                    range: NSRange(pos..<scalars.index(after: pos), in: result.string))
            }
            label.attributedText = result
        }
    }

    private static func ink(_ code: Int) -> UIColor {
        let base: [UIColor] = [.gray, .red, .green, .yellow, .blue, .purple, .cyan, .white,
                             .gray, .systemPink, .systemMint, .yellow, .systemIndigo, .purple, .cyan, .white]
        if code < 16 { return base[code] }
        if code >= 256 {
            let rgb = code - 256
            return UIColor(red: CGFloat(rgb >> 16) / 255, green: CGFloat((rgb >> 8) & 255) / 255,
                           blue: CGFloat(rgb & 255) / 255, alpha: 1)
        }
        if code >= 232 { return UIColor(white: CGFloat(8 + 10 * (code - 232)) / 255, alpha: 1) }
        let cube = code - 16
        func level(_ n: Int) -> CGFloat { n == 0 ? 0 : CGFloat(55 + n * 40) / 255 }
        return UIColor(red: level(cube / 36), green: level(cube / 6 % 6), blue: level(cube % 6), alpha: 1)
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
