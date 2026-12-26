import SwiftUI
import ImageIO
import PDFKit

struct ChatAttachment: Identifiable, Sendable {
    let id = UUID()
    let name: String
    let image: Data?
    let text: String?

    static func picture(_ data: Data, name: String = "Photo") throws -> Self {
        guard data.count <= 24 * 1024 * 1024,
              let source = CGImageSourceCreateWithData(data as CFData, nil) else { throw StartError.invalid }
        for edge in [2048, 1600, 1200, 900, 600] {
            let options: [CFString: Any] = [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: edge
            ]
            guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { throw StartError.invalid }
            let image = UIImage(cgImage: cg)
            if edge == 2048, let png = image.pngData(), png.count <= 384 * 1024 {
                return Self(name: name, image: png, text: nil)
            }
            if let jpeg = image.jpegData(compressionQuality: 0.8), jpeg.count <= 384 * 1024 {
                return Self(name: name, image: jpeg, text: nil)
            }
        }
        throw StartError.invalid
    }

    static func file(_ url: URL) throws -> Self {
        let scoped = url.startAccessingSecurityScopedResource()
        defer { if scoped { url.stopAccessingSecurityScopedResource() } }
        let info = try url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        guard info.isRegularFile == true, let size = info.fileSize, (1...(24 * 1024 * 1024)).contains(size)
        else { throw StartError.invalid }
        let name = url.lastPathComponent
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        if CGImageSourceCreateWithData(data as CFData, nil) != nil && url.pathExtension.lowercased() != "pdf" {
            return try picture(data, name: name)
        }
        let text: String?
        if url.pathExtension.lowercased() == "pdf" {
            guard let pdf = PDFDocument(data: data), pdf.pageCount <= 100, !pdf.isLocked else { throw StartError.invalid }
            text = pdf.string
        } else {
            text = String(data: data, encoding: .utf8)
        }
        guard let text, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              text.utf16.count <= 64000, !text.contains("\0") else { throw StartError.invalid }
        return Self(name: name, image: nil, text: text)
    }

    var prompt: String {
        guard let text else { return "" }
        let longest = text.split(whereSeparator: { $0 != "`" }).map(\.count).max() ?? 0
        let fence = String(repeating: "`", count: max(3, longest + 1))
        return "\n\nFile: \(name)\n\(fence)\n\(text)\n\(fence)"
    }
}

struct ChatPicture: View {
    let stream: TerminalStream
    let scope: String
    let file: PublishedResult
    let sent: Bool
    @State private var image: UIImage?
    @State private var showing = false
    @State private var failed = false

    var body: some View {
        Group {
            if let image {
                Button { showing = true } label: {
                    Image(uiImage: image).resizable().scaledToFit().clipShape(.rect(cornerRadius: 12))
                }.buttonStyle(.plain)
                .sheet(isPresented: $showing) {
                    NavigationStack {
                        ScrollView([.horizontal, .vertical]) { Image(uiImage: image) }
                            .toolbar { Button("Done") { showing = false } }
                    }
                }
            } else if failed {
                Label("Preview unavailable", systemImage: "photo").font(.caption)
            } else { ProgressView() }
        }
        .frame(maxWidth: sent ? 180 : 320, maxHeight: 240)
        .task(id: file.id) {
            image = nil
            failed = false
            do {
                guard file.size <= (sent ? 2_100_000 : 16_777_216) else { throw StartError.invalid }
                var bytes = Data()
                while bytes.count < file.size {
                    try Task.checkCancellation()
                    let prefix = sent ? "photo-read" : "image-read"
                    let value = try await stream.results(scope, "\(prefix) \(file.id) \(bytes.count)")
                    guard let next = Data(base64Encoded: value), next.count == min(196608, file.size - bytes.count)
                    else { throw StartError.invalid }
                    bytes.append(next)
                }
                guard let loaded = UIImage(data: bytes), loaded.size.width * loaded.size.height <= 32_000_000
                else { throw StartError.invalid }
                image = loaded
            } catch { if !Task.isCancelled { failed = true } }
        }
    }
}
