import SwiftUI
import UIKit

// Shared across grid lifetimes without publishing a SwiftUI update on every scroll.
final class TerminalPosition {
    var offset = CGPoint.zero
}

struct TerminalDisplay: View {
    let screen: TerminalScreen
    let writable: Bool
    @Environment(\.verticalSizeClass) private var vertical
    @AppStorage("terminalFontSize") private var size = 14.0
    @GestureState private var scale = 1.0
    @Binding var frozen: TerminalScreen?
    @Binding var keyboardOpen: Bool
    @Binding var following: Bool
    let fullScreen: Bool
    let original: SharedTerminal?
    let resize: (Int, Int) async throws -> Void
    let epoch: UUID?
    let wheel: (Int, Int, Int) -> Void
    enum Mode { case mobile, original, fit }
    @Binding var mode: Mode
    let position: TerminalPosition
    private struct ResizeKey: Equatable {
        let target: CGSize?
        let epoch: UUID?
        let cols: Int
        let rows: Int
    }
    @State private var resizeFailed = false
    @State private var viewport = CGSize.zero
    private var fit: Bool { mode == .fit }

    private var target: CGSize? {
        guard let original, writable, frozen == nil, scale == 1, viewport.width > 40, viewport.height > 40 else { return nil }
        guard mode == .mobile else { return CGSize(width: original.cols, height: original.rows) }
        let font = UIFont.monospacedSystemFont(ofSize: points, weight: .regular)
        let cell = ("M" as NSString).size(withAttributes: [.font: font]).width
        return CGSize(width: min(1000, max(10, floor((viewport.width - 20) / cell) - 1)),
                      height: min(500, max(3, floor((viewport.height - 20) / ceil(font.lineHeight)))))
    }

    @State private var available: CGFloat = 0

    private var points: CGFloat {
        guard fit, available > 20 else { return min(28, max(8, size * scale)) }
        let cell = ("M" as NSString).size(withAttributes: [.font: UIFont.monospacedSystemFont(ofSize: 14, weight: .regular)]).width
        return min(28, max(1, (available - 20) * 14 / (CGFloat(screen.width + 1) * cell)))
    }

    var body: some View {
        VStack(spacing: 0) {
            if !keyboardOpen && !fullScreen {
                HStack(spacing: 12) {
                    Label(frozen != nil ? "Paused" : writable ? "Typing allowed" : "View only", systemImage: "lock.fill")
                        .foregroundStyle(.mint)
                    Spacer()
                    if frozen != nil {
                        Button("Resume live") { frozen = nil }.foregroundStyle(.mint)
                    } else {
                        Button("Search and copy history", systemImage: "magnifyingglass") { frozen = screen }.labelStyle(.iconOnly)
                    }
                    Menu {
                        if original != nil {
                            Button("Mobile", systemImage: "iphone") { mode = .mobile; following = true }
                        }
                        Button("Original size", systemImage: "rectangle") { mode = .original; following = true }
                        Button("Fit width", systemImage: "arrow.left.and.right") { mode = .fit; following = true }
                        Button("Larger text", systemImage: "plus") { if fit { mode = .original }; size = min(28, size + 2) }
                        Button("Smaller text", systemImage: "minus") { if fit { mode = .original }; size = max(8, size - 2) }
                        Button("Reset zoom") { if fit { mode = .original }; size = 14 }
                    } label: { Text(fit ? "Fit" : mode == .mobile && original != nil ? "Mobile" : "\(Int(points)) pt").monospacedDigit() }
                    .accessibilityLabel("Terminal size")
                    .accessibilityValue(fit ? "Fit width" : "\(Int(points)) points")
                }
                .font(.footnote.weight(.medium)).padding(.horizontal, 12)
                .frame(minHeight: vertical == .compact ? 34 : 44)
                .background(.white.opacity(0.06))
            }

            if let frozen {
                SelectableOutput(text: frozen.transcript, points: max(12, points))
            } else {
                TerminalGrid(screen: screen, points: points, following: $following, position: position,
                             epoch: writable ? epoch : nil, wheel: wheel) {
                    guard writable else { return }
                    following = true
                    keyboardOpen = true
                } select: {
                    frozen = screen
                }
                .onGeometryChange(for: CGSize.self) { $0.size } action: { viewport = $0 }
                .task(id: ResizeKey(target: target, epoch: epoch, cols: screen.width, rows: screen.lines.count)) { [target] in
                    guard let target else { return }
                    resizeFailed = false
                    do {
                        try await Task.sleep(for: .milliseconds(400))
                        let cols = Int(target.width), rows = Int(target.height)
                        if screen.width != cols || screen.lines.count != rows { try await resize(cols, rows) }
                    } catch {
                        if !Task.isCancelled { resizeFailed = true }
                    }
                }
                .overlay(alignment: .top) {
                    if resizeFailed {
                        Button("Resize unavailable · Fit locally") { mode = .fit; resizeFailed = false }
                            .font(.caption).buttonStyle(.borderedProminent)
                    }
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
                if fit { mode = .original }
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

    let position: TerminalPosition
    let epoch: UUID?
    let wheel: (Int, Int, Int) -> Void
    let tap: () -> Void
    let select: () -> Void

    func makeUIView(context: Context) -> Grid {
        let grid = Grid()
        grid.position = position
        let tap = UITapGestureRecognizer(target: grid, action: #selector(Grid.tapped))
        let hold = UILongPressGestureRecognizer(target: grid, action: #selector(Grid.held))
        tap.require(toFail: hold)
        grid.addGestureRecognizer(tap)
        grid.addGestureRecognizer(hold)
        grid.wheelPan.maximumNumberOfTouches = 1
        grid.addGestureRecognizer(grid.wheelPan)
        grid.panGestureRecognizer.require(toFail: grid.wheelPan)
        grid.panGestureRecognizer.addTarget(grid, action: #selector(Grid.dragged))
        grid.isDirectionalLockEnabled = true
        grid.indicatorStyle = .white
        grid.contentInsetAdjustmentBehavior = .never
        grid.accessibilityIdentifier = "terminalGrid"
        return grid
    }

    func updateUIView(_ grid: Grid, context: Context) {
        grid.wheel = wheel
        grid.epoch = epoch
        grid.tap = tap
        grid.selectText = select
        grid.pause = { following = false }
        grid.update(screen, points: points, following: following)
    }

    final class Grid: UIScrollView {
        var wheel: ((Int, Int, Int) -> Void)?
        var epoch: UUID?
        private var dragEpoch: UUID?
        lazy var wheelPan = UIPanGestureRecognizer(target: self, action: #selector(scrolled(_:)))

        override func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            if gestureRecognizer === wheelPan {
                let v = wheelPan.velocity(in: self)
                return epoch != nil && screen?.acceptsWheel == true && abs(v.y) > abs(v.x)
            }
            return super.gestureRecognizerShouldBegin(gestureRecognizer)
        }

        @objc private func scrolled(_ pan: UIPanGestureRecognizer) {
            if pan.state == .began { dragEpoch = epoch }
            guard pan.state == .began || pan.state == .changed, dragEpoch != nil, dragEpoch == epoch,
                  let screen, screen.acceptsWheel, cellWidth > 0 else { return }
            let delta = pan.translation(in: self).y
            let distance = max(14, rowHeight)
            let steps = Int(delta / distance)
            guard steps != 0 else { return }
            pan.setTranslation(CGPoint(x: 0, y: delta.truncatingRemainder(dividingBy: distance)), in: self)
            let point = pan.location(in: self)
            let column = 1 + Int((point.x - 10) / cellWidth)
            let row = 1 + Int((point.y - 10) / rowHeight) - screen.history.count
            wheel?(steps, min(screen.width, max(1, column)), min(screen.lines.count, max(1, row)))
        }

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
        var position: TerminalPosition?
        private var restored = false

        private var recycled: [UILabel] = []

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
                                height: rowHeight * CGFloat(next.history.count + next.lines.count) + 20)
            if contentSize != extent { contentSize = extent }
            if !following, let previous, next.discarded > previous.discarded {
                contentOffset.y = max(0, contentOffset.y - CGFloat(next.discarded - previous.discarded) * rowHeight)
            }
            for (row, label) in labels where row < next.history.count + next.lines.count {
                let current = row - next.history.count
                if !resized, let previous, previous.width == next.width,
                   previous.history.count == next.history.count, previous.discarded == next.discarded,
                   previous.y != current, next.y != current,
                   current < 0 ? previous.history[row] == next.history[row] :
                    (previous.lines.indices.contains(current) && previous.lines[current] == next.lines[current]) { continue }
                configure(label, row, next)
            }
            revealCursor()
            setNeedsLayout()
        }

        private func revealCursor() {
            guard trackingCursor, let screen, screen.cursor, bounds.width > 0, bounds.height > 0 else { return }
            let cursor = CGRect(x: 10 + CGFloat(screen.x) * cellWidth, y: 10 + CGFloat(screen.history.count + screen.y) * rowHeight,
                                width: cellWidth, height: rowHeight)
            scrollRectToVisible(cursor.insetBy(dx: -min(32, bounds.width / 8), dy: -6), animated: false)
        }

        override func layoutSubviews() {
            super.layoutSubviews()
            guard let screen else { return }
            guard bounds.width > 0, bounds.height > 0 else { return }
            if !restored {
                restored = true
                if !trackingCursor, let position {
                    contentOffset = CGPoint(x: min(max(0, contentSize.width - bounds.width), position.offset.x),
                                            y: min(max(0, contentSize.height - bounds.height), position.offset.y))
                }
            }
            if !trackingCursor {
                position?.offset = CGPoint(x: max(0, contentOffset.x), y: max(0, contentOffset.y))
            }
            if lastSize != bounds.size {
                lastSize = bounds.size
                revealCursor()
            }
            let first = max(0, Int((bounds.minY - 10) / rowHeight))
            let end = max(first, min(screen.history.count + screen.lines.count, Int(bounds.maxY / rowHeight) + 1))
            for (row, label) in labels where !(first..<end).contains(row) {
                label.removeFromSuperview()
                label.attributedText = nil
                if recycled.count < 64 { recycled.append(label) }
                labels[row] = nil
            }
            for row in first..<end where labels[row] == nil {
                let label = recycled.popLast() ?? UILabel()
                labels[row] = label
                configure(label, row, screen)
                addSubview(label)
            }
        }

        private func configure(_ label: UILabel, _ index: Int, _ screen: TerminalScreen) {
            label.frame = CGRect(x: 10, y: 10 + CGFloat(index) * rowHeight,
                                 width: contentSize.width - 20, height: rowHeight)
            label.lineBreakMode = .byClipping
            if index < screen.history.count {
                label.attributedText = NSAttributedString(string: screen.history[index],
                    attributes: [.font: font, .foregroundColor: UIColor.white])
                return
            }
            let cells = screen.lines[index - screen.history.count]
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
            if screen.cursor && screen.history.count + screen.y == index {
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

// A stable, searchable copy of the transcript. No escape sequences or clipboard reads.
private struct SelectableOutput: UIViewRepresentable {
    let text: String
    let points: CGFloat

    func makeUIView(context: Context) -> UITextView {
        let view = UITextView()
        view.isEditable = false
        view.isSelectable = true
        view.isFindInteractionEnabled = true
        view.backgroundColor = .clear
        view.textColor = .white
        view.tintColor = .systemMint
        view.text = text
        view.accessibilityLabel = "Terminal history, paused for selection"
        DispatchQueue.main.async { [weak view] in
            guard let view, view.window != nil else { return }
            view.scrollRangeToVisible(NSRange(location: (view.text as NSString).length, length: 0))
            view.findInteraction?.presentFindNavigator(showingReplace: false)
        }
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        if view.font?.pointSize != points {
            view.font = .monospacedSystemFont(ofSize: points, weight: .regular)
        }
    }
}
