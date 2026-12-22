import Foundation

// A bounded, view-only VT screen. Never forward OSC/DCS commands to the OS.
struct TerminalScreen {
    struct Cell: Equatable {
        var scalar: Unicode.Scalar = " "
        var color: Int?
    }

    private(set) var lines: [[Cell]]
    private(set) var history: [String] = []
    private(set) var discarded = 0
    private var alternate = false
    private var mouseModes = Set<Int>()
    var acceptsWheel: Bool {
        alternate && mouseModes.contains(1006) && !mouseModes.isDisjoint(with: [1000, 1002, 1003])
    }

    // Positive steps mean dragging the transcript down to see earlier messages.
    func wheelInput(steps: Int, column: Int, row: Int) -> Data? {
        guard acceptsWheel, steps != 0, (1...width).contains(column), (1...lines.count).contains(row) else { return nil }
        let event = "\u{1B}[<\(steps > 0 ? 64 : 65);\(column);\(row)M"
        return Data(String(repeating: event, count: abs(max(-6, min(6, steps)))).utf8)
    }

    var transcript: String { (history + [plainText]).joined(separator: "\n") }

    var plainText: String {
        guard let last = lines.lastIndex(where: { !$0.isEmpty }) else { return "" }
        return lines[...last].map { String(String.UnicodeScalarView($0.map(\.scalar))) }.joined(separator: "\n")
    }

    private(set) var x = 0
    private(set) var y = 0
    private(set) var cursor = true
    private(set) var width: Int
    private var foreground: Int?
    private var escape = ""
    private var ignoring = false
    // Recognize an OSC 9 signal without storing or forwarding its payload.
    private enum NotificationPrefix { case command, separator, body, digit, message }
    private var notificationPrefix: NotificationPrefix?
    private(set) var notificationCount = 0
    private var pending = Data()
    private(set) var expected: Int64?
    private var continuations: Set<Int> = []

    // Reconstruct hard lines up to the cursor, including output that wrapped on a narrow phone.
    var promptLines: [String] {
        guard !alternate, cursor, x == lines[y].count else { return [] }
        return recentLines
    }

    var recentLines: [String] {
        guard !alternate else { return [] }
        let start = max(0, history.count + y - 512)
        var result: [String] = []
        for i in start...(history.count + y) {
            let text = i < history.count ? history[i] :
                String(String.UnicodeScalarView(lines[i - history.count].map(\.scalar)))
            if continuations.contains(discarded + i), !result.isEmpty {
                result[result.count - 1].append(text)
            } else {
                result.append(text)
            }
        }
        return result
    }
    private var saved: (Int, Int) = (0, 0)

    init(cols: Int, rows: Int) throws {
        guard (1...1000).contains(cols), (1...500).contains(rows) else { throw StreamError.invalidFrame }
        width = cols
        lines = Array(repeating: [], count: rows)
    }

    mutating func apply(_ data: Data, seq: Int64, snapshot: Bool) throws {
        guard seq >= 0, seq <= Int64.max - Int64(data.count),
              data.count <= (snapshot ? 262144 : 8192) else { throw StreamError.invalidFrame }
        if snapshot { self = try Self(cols: width, rows: lines.count) }
        let start = expected ?? seq
        guard seq <= start else { throw StreamError.gap }
        if !snapshot && expected == nil { return }
        guard start <= seq + Int64(data.count) else { return }
        expected = seq + Int64(data.count)
        pending.append(data.dropFirst(Int(start - seq)))
        // Keep only an incomplete trailing UTF-8 scalar for the next frame.
        var tail = 0
        for byte in pending.suffix(4).reversed() {
            if byte & 0xc0 == 0x80 { tail += 1; continue }
            let length = byte < 0xc2 ? 1 : byte < 0xe0 ? 2 : byte < 0xf0 ? 3 : byte < 0xf5 ? 4 : 1
            tail = length > tail + 1 ? tail + 1 : 0
            break
        }
        let split = pending.count - (tail > 3 ? 0 : tail)
        let text = String(decoding: pending.prefix(split), as: UTF8.self)
        pending = Data(pending.suffix(pending.count - split))
        for scalar in text.unicodeScalars { consume(scalar) }
        if snapshot {
            // Neither old messages nor a partial notification may alert on attach or resize.
            notificationCount = 0
            notificationPrefix = nil
        }
    }

    private mutating func advance(wrapped: Bool = false) {
        defer {
            let index = discarded + history.count + y
            if wrapped { continuations.insert(index) } else { continuations.remove(index) }
        }
        if y + 1 < lines.count { y += 1 }
        else {
            let row = lines.removeFirst()
            lines.append([])
            guard !alternate else { return }
            if history.count == 1000 {
                history.removeFirst(100)
                discarded += 100
                continuations = continuations.filter { $0 >= discarded }
            }
            history.append(String(String.UnicodeScalarView(row.map(\.scalar))))
        }
    }

    private mutating func consume(_ s: Unicode.Scalar) {
        if ignoring {
            if s.value == 7 || (escape == "\u{1b}" && s == "\\") {
                if notificationPrefix == .message || notificationPrefix == .digit { notificationCount += 1 }
                notificationPrefix = nil
                ignoring = false
            } else if let prefix = notificationPrefix, s.value != 27 {
                switch prefix {
                case .command: notificationPrefix = s == "9" ? .separator : nil
                case .separator: notificationPrefix = s == ";" ? .body : nil
                case .body: notificationPrefix = (48...57).contains(s.value) ? .digit : .message
                case .digit: notificationPrefix = s == ";" ? nil : .message // Exclude OSC 9;4 progress updates.
                case .message: break
                }
            }
            escape = s.value == 27 ? "\u{1b}" : ""
            return
        }
        if s.value == 27 {
            escape = "\u{1b}"
            notificationPrefix = .command
            return
        }
        if !escape.isEmpty {
            if escape.count == 1 {
                escape = ""
                if s != "]" { notificationPrefix = nil }
                switch s {
                case "[": escape = "\u{1b}["
                case "]", "P", "_", "^", "X": ignoring = true
                case "7": saved = (x, y)
                case "8": (x, y) = saved
                default: break
                }
            } else if (64...126).contains(s.value) {
                csi(s, String(escape.dropFirst(2)))
                escape = ""
            } else if escape.utf8.count < 128 { escape.unicodeScalars.append(s) }
            else { escape = "" }
            return
        }
        switch s.value {
        case 8: x = max(0, x - 1)
        case 9: x = min(width - 1, (x / 8 + 1) * 8)
        case 10...12: advance()
        case 13: x = 0
        case 0...31, 127...159: break
        default:
            if x >= width { x = 0; advance(wrapped: true) }
            while lines[y].count <= x { lines[y].append(Cell()) }
            lines[y][x] = Cell(scalar: s, color: foreground)
            x += 1
        }
    }

    private mutating func csi(_ op: Unicode.Scalar, _ body: String) {
        if body.hasPrefix("?") {
            guard op == "h" || op == "l" else { return }
            for field in body.dropFirst().split(separator: ";") {
                guard let mode = Int(field) else { continue }
                switch mode {
                case 25: cursor = op == "h"
                case 1000, 1002, 1003, 1006:
                    if op == "h" { mouseModes.insert(mode) } else { mouseModes.remove(mode) }
                case 47, 1047, 1049:
                    alternate = op == "h"
                    continuations = continuations.filter { $0 < discarded + history.count }
                    lines = Array(repeating: [], count: lines.count)
                    x = 0
                    y = 0
                default: break
                }
            }
            return
        }
        let args = body.split(separator: ";", omittingEmptySubsequences: false).map { min(1000, max(0, Int($0) ?? 0)) }
        let mode = args.first ?? 0
        let n = max(1, mode)
        switch op {
        case "H", "f":
            y = min(lines.count, n) - 1
            x = min(width, max(1, args.dropFirst().first ?? 1)) - 1
        case "A": y = max(0, y - n)
        case "B": y = min(lines.count - 1, y + n)
        case "C": x = min(width - 1, x + n)
        case "D": x = max(0, x - n)
        case "G": x = min(width, n) - 1
        case "d": y = min(lines.count, n) - 1
        case "J", "K":
            if op == "J", mode == 3 {
                discarded += history.count
                history.removeAll()
                continuations = continuations.filter { $0 >= discarded }
            }
            if op == "J", mode == 2 {
                continuations = continuations.filter { $0 < discarded + history.count }
            }
            if op == "J" {
                if mode == 0 || mode == 2 { for i in (y + 1)..<lines.count { lines[i] = [] } }
                if mode == 1 || mode == 2 { for i in 0..<y { lines[i] = [] } }
            }
            if mode == 0 { lines[y].removeLast(max(0, lines[y].count - x)) }
            if mode == 1 { for i in 0..<min(x + 1, lines[y].count) { lines[y][i] = Cell() } }
            if mode == 2 { lines[y] = [] }
        case "m":
            var i = 0
            while i < args.count {
                switch args[i] {
                case 0, 39: foreground = nil
                case 30...37: foreground = args[i] - 30
                case 90...97: foreground = args[i] - 90 + 8
                case 38, 48:
                    if i + 2 < args.count, args[i + 1] == 5 {
                        if args[i] == 38 { foreground = min(255, args[i + 2]) }
                        i += 2
                    } else if i + 4 < args.count, args[i + 1] == 2 {
                        if args[i] == 38 {
                            foreground = 256 + (min(255, args[i+2]) << 16) + (min(255, args[i+3]) << 8) + min(255, args[i+4])
                        }
                        i += 4
                    }
                default: break
                }
                i += 1
            }
        default: break
        }
    }
}
