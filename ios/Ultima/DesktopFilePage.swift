import Foundation

// The existing desktop helper owns paths, grants and file operations. Never turn
// text from the terminal (including names and paths) into a shell command.
enum DesktopFilePage: Equatable {
    struct Entry: Identifiable, Equatable {
        let id: Int
        let name: String
        let bytes: Int?
    }

    enum Action: Equatable {
        case start, up, previous, next, refresh, quit, uploads
        case open(Int), download(Int), save(Int)
    }

    case listing(path: String, writable: Bool, page: Int, entries: [Entry])
    case uploads([Entry])
    case preview(String)

    static func parse(_ lines: [String]) -> Self? {
        guard let last = lines.last else { return nil }
        if last == "Enter to return > ",
           let index = lines.lastIndex(where: { $0.hasPrefix("Files > ") }) {
            return .preview(lines[(index + 1)...].dropLast().joined(separator: "\n"))
        }
        if last == "Save number here (Enter cancels) > ",
           let index = lines.lastIndex(of: "Files > u") {
            var entries: [Entry] = []
            for line in lines[(index + 1)...].dropLast() {
                guard let match = line.wholeMatch(of: /([0-9]+) (.+) ([0-9]+) bytes/),
                      let id = Int(match.1), id == entries.count + 1, let size = Int(match.3) else { return nil }
                entries.append(Entry(id: id, name: String(match.2), bytes: size))
            }
            return entries.isEmpty ? nil : .uploads(entries)
        }
        guard last == "Files > ",
              let index = lines.lastIndex(where: { $0.hasPrefix("Ultima Files ") }),
              let header = lines[index].wholeMatch(of: /Ultima Files (.+) · (read|write) · page ([0-9]+)/),
              let page = Int(header.3), (1...84).contains(page) else { return nil }
        var body = lines[(index + 1)...].dropLast()
        let writable = header.2 == "write"
        if writable {
            guard body.last?.hasPrefix("u receive upload · ") == true else { return nil }
            body = body.dropLast()
        }
        guard body.last?.hasPrefix("Number opens · d N downloads via Inbox") == true else { return nil }
        body = body.dropLast()
        if body.first == "Listing limited to 1001 entries." { body = body.dropFirst() }
        guard body.count <= 12 else { return nil }
        var entries: [Entry] = []
        for line in body {
            guard let match = line.wholeMatch(of: /[ ]*([0-9]+) +([0-9]+ B|folder)  (.+)/),
                  let id = Int(match.1), id == (page - 1) * 12 + entries.count + 1, id <= 1001 else { return nil }
            let bytes = Int(match.2.dropLast(2))
            guard bytes != nil || match.2 == "folder" else { return nil }
            entries.append(Entry(id: id, name: String(match.3), bytes: bytes))
        }
        return .listing(path: String(header.1), writable: writable, page: page, entries: entries)
    }

    static func input(_ action: Action, lines: [String]) -> Data? {
        let command: String
        switch (parse(lines), action) {
        case (nil, .start) where !lines.isEmpty: command = "ultima files"
        case (.listing, .up): command = ".."
        case (.listing, .previous): command = "["
        case (.listing, .next): command = "]"
        case (.listing, .quit): command = "q"
        case (.listing(_, true, _, _), .uploads): command = "u"
        case (.listing(_, _, _, let entries), .open(let id)) where entries.contains(where: { $0.id == id }):
            command = String(id)
        case (.listing(_, _, _, let entries), .download(let id))
            where entries.contains(where: { $0.id == id && $0.bytes != nil }):
            command = "d \(id)"
        case (.uploads(let entries), .save(let id)) where entries.contains(where: { $0.id == id }):
            command = String(id)
        case (.listing, .refresh), (.preview, .refresh), (.uploads, .refresh): command = ""
        default: return nil
        }
        return Data((command + "\r").utf8)
    }
}
