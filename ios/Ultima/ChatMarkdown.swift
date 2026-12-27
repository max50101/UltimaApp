import SwiftUI

enum ChatBlock: Equatable {
    case text(String), heading(String), check(String, Bool), code(String, String), table([[String]])

    private static func cells(_ line: String) -> [String]? {
        let line = line.trimmingCharacters(in: .whitespaces)
        guard line.contains("|") else { return nil }
        var values: [String] = []
        var value = ""
        var escaped = false, code = false, separator = false
        for (index, char) in line.enumerated() {
            if escaped {
                if char != "|" && char != "\\" { value.append("\\") }
                value.append(char)
                escaped = false
                separator = false
            } else if char == "\\" {
                escaped = true
                separator = false
            } else if char == "|" && !code {
                if index > 0 { values.append(value.trimmingCharacters(in: .whitespaces)) }
                value = ""
                separator = true
            } else {
                if char == "`" { code.toggle() }
                value.append(char)
                separator = false
            }
        }
        if escaped { value.append("\\") }
        if !separator { values.append(value.trimmingCharacters(in: .whitespaces)) }
        return values.isEmpty ? nil : values
    }

    static func parse(_ source: String) -> [Self] {
        let lines = source.replacingOccurrences(of: "\r\n", with: "\n").components(separatedBy: "\n")
        var blocks: [Self] = []
        var paragraph: [String] = []
        func flush() {
            if !paragraph.isEmpty { blocks.append(.text(paragraph.joined(separator: "\n"))); paragraph.removeAll() }
        }
        var i = 0
        while i < lines.count {
            let line = lines[i].trimmingCharacters(in: .whitespaces)
            i += 1
            if line.isEmpty { flush(); continue }
            if line.hasPrefix("```") {
                flush()
                let start = i
                while i < lines.count && !lines[i].hasPrefix("```") { i += 1 }
                blocks.append(.code(String(line.dropFirst(3)), lines[start..<i].joined(separator: "\n")))
                i += 1
            } else if i < lines.count, let header = cells(line), header.count <= 32,
                      let rule = cells(lines[i]), rule.count == header.count,
                      rule.allSatisfy({ $0.range(of: "^:?-+:?$", options: .regularExpression) != nil }) {
                flush()
                i += 1
                var rows = [header]
                while i < lines.count, rows.count * header.count < 2048,
                      let row = cells(lines[i]), row.count == header.count { rows.append(row); i += 1 }
                blocks.append(.table(rows))
            } else if let marker = line.range(of: #"^[-*+]\s+\[[ xX]\]\s+"#, options: .regularExpression) {
                flush()
                blocks.append(.check(String(line[marker.upperBound...]), line[marker].lowercased().contains("[x]")))
            } else if let heading = line.range(of: #"^#{1,6}\s+"#, options: .regularExpression) {
                flush()
                blocks.append(.heading(String(line[heading.upperBound...])))
            } else {
                paragraph.append(line.hasPrefix("- ") ? "• " + String(line.dropFirst(2)) : line)
            }
        }
        flush()
        return blocks
    }
}

struct ChatMarkdown: View, Equatable {
    let source: String
    let results: () -> Void

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool { lhs.source == rhs.source }

    private func inline(_ value: String) -> Text {
        let options = AttributedString.MarkdownParsingOptions(interpretedSyntax: .inlineOnlyPreservingWhitespace)
        return Text((try? AttributedString(markdown: value, options: options)) ?? AttributedString(value))
    }

    private func table(_ rows: [[String]]) -> some View {
        let columns = rows.first?.count ?? 1
        let compact = (0..<columns).map { column in
            column > 0 && rows.dropFirst().allSatisfy { $0[column].count < 4 }
        }
        return ScrollView(.horizontal, showsIndicators: true) {
            Grid(alignment: .leading, horizontalSpacing: 0, verticalSpacing: 0) {
                ForEach(rows.indices, id: \.self) { r in
                    GridRow {
                        ForEach(rows[r].indices, id: \.self) { c in
                            let status = compact[c]
                            inline(rows[r][c]).font(.subheadline).fontWeight(r == 0 ? .semibold : .regular)
                                .frame(width: status ? 72 : columns == 2 ? 155 : 132, alignment: status ? .center : .leading)
                                .fixedSize(horizontal: false, vertical: true).padding(10)
                        }
                    }.background(r == 0 ? Color.secondary.opacity(0.13) : Color.clear)
                    Divider().gridCellUnsizedAxes(.horizontal)
                }
            }
            .clipShape(.rect(cornerRadius: 12))
            .overlay(RoundedRectangle(cornerRadius: 12).stroke(Color.secondary.opacity(0.22)))
        }
    }

    @ViewBuilder private func block(_ block: ChatBlock) -> some View {
        switch block {
        case .heading(let title): inline(title).font(.headline).padding(.top, 6)
        case .text(let value): inline(value).lineSpacing(3)
        case .check(let title, let done):
            HStack(alignment: .firstTextBaseline, spacing: 9) {
                Image(systemName: done ? "checkmark.square.fill" : "square")
                    .foregroundStyle(done ? Color.green : Color.secondary)
                    .accessibilityLabel(done ? "Completed" : "Not completed")
                inline(title)
            }
        case .table(let rows): table(rows)
        case .code(let language, let code):
            VStack(alignment: .leading) {
                HStack {
                    Text(language.isEmpty ? "Code" : language).foregroundStyle(.secondary)
                    Spacer()
                    Button("Copy code", systemImage: "doc.on.doc") { UIPasteboard.general.string = code }
                }.font(.caption)
                ScrollView(.horizontal) { Text(verbatim: code).font(.system(.footnote, design: .monospaced)) }
            }.padding(12).background(Color.secondary.opacity(0.08), in: .rect(cornerRadius: 14))
        }
    }

    var body: some View {
        // Measure the real content on the first layout pass, even when a lazy row reappears.
        let blocks = ChatBlock.parse(source)
        VStack(alignment: .leading, spacing: 10) {
            ForEach(blocks.indices, id: \.self) { i in block(blocks[i]) }
        }.textSelection(.enabled)
        .environment(\.openURL, OpenURLAction { url in
            if url.scheme == "https" || url.scheme == "http" { return .systemAction }
            results()
            return .handled
        })
    }
}
