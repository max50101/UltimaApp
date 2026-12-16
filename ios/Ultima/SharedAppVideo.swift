import AVFoundation
import Foundation

// Desktop capture uses Annex B. Core Media expects length-prefixed NAL units
// and keeps the sequence and picture parameters in the format description.
struct SharedAppVideo {
    private var format: CMVideoFormatDescription?

    static func units(_ bytes: Data) throws -> [Data] {
        var result: [Data] = []
        var start: Int?
        var zeros = 0
        for index in bytes.indices {
            if bytes[index] == 0 {
                zeros += 1
                continue
            }
            if bytes[index] == 1, zeros >= 2 {
                if let start {
                    guard start < index - zeros, result.count < 1024 else { throw StreamError.invalidFrame }
                    result.append(bytes[start..<(index - zeros)])
                } else if index - zeros != bytes.startIndex { throw StreamError.invalidFrame }
                start = index + 1
            }
            zeros = 0
        }
        guard let start, start < bytes.endIndex else { throw StreamError.invalidFrame }
        result.append(bytes[start...])
        return result
    }

    mutating func sample(_ data: Data, keyFrame: Bool) throws -> CMSampleBuffer {
        let units = try Self.units(data)
        var sps: Data?
        var pps: Data?
        var idr = false
        var picture = Data()
        for unit in units {
            guard let header = unit.first, header < 128 else { throw StreamError.invalidFrame }
            switch header & 31 {
            case 7: sps = unit
            case 8: pps = unit
            case 1...5:
                if header & 31 == 5 { idr = true }
                var size = UInt32(unit.count).bigEndian
                withUnsafeBytes(of: &size) { picture.append(contentsOf: $0) }
                picture.append(unit)
            default: continue
            }
        }
        guard !picture.isEmpty, idr == keyFrame else { throw StreamError.invalidFrame }
        if sps != nil || pps != nil {
            guard let sps, let pps, keyFrame else { throw StreamError.invalidFrame }
            var description: CMVideoFormatDescription?
            let status = sps.withUnsafeBytes { sequence in
                pps.withUnsafeBytes { parameters in
                    let pointers = [sequence.bindMemory(to: UInt8.self).baseAddress!,
                                    parameters.bindMemory(to: UInt8.self).baseAddress!]
                    return CMVideoFormatDescriptionCreateFromH264ParameterSets(
                        allocator: nil, parameterSetCount: 2, parameterSetPointers: pointers,
                        parameterSetSizes: [sps.count, pps.count], nalUnitHeaderLength: 4,
                        formatDescriptionOut: &description)
                }
            }
            guard status == noErr, let description else { throw StreamError.invalidFrame }
            let size = CMVideoFormatDescriptionGetDimensions(description)
            guard (1...8192).contains(size.width), (1...8192).contains(size.height)
            else { throw StreamError.invalidFrame }
            format = description
        }
        guard let format else { throw StreamError.gap }
        var block: CMBlockBuffer?
        guard CMBlockBufferCreateWithMemoryBlock(allocator: nil, memoryBlock: nil, blockLength: picture.count,
            blockAllocator: nil, customBlockSource: nil, offsetToData: 0, dataLength: picture.count,
            flags: 0, blockBufferOut: &block) == noErr, let block else { throw StreamError.invalidFrame }
        let status = picture.withUnsafeBytes {
            CMBlockBufferReplaceDataBytes(with: $0.baseAddress!, blockBuffer: block,
                                          offsetIntoDestination: 0, dataLength: $0.count)
        }
        guard status == noErr else { throw StreamError.invalidFrame }
        var timing = CMSampleTimingInfo(duration: .invalid, presentationTimeStamp: CMClockGetTime(CMClockGetHostTimeClock()),
                                        decodeTimeStamp: .invalid)
        var sample: CMSampleBuffer?
        var count = picture.count
        guard CMSampleBufferCreateReady(allocator: nil, dataBuffer: block, formatDescription: format,
            sampleCount: 1, sampleTimingEntryCount: 1, sampleTimingArray: &timing, sampleSizeEntryCount: 1,
            sampleSizeArray: &count, sampleBufferOut: &sample) == noErr, let sample,
            let list = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true)
        else { throw StreamError.invalidFrame }
        let entry = unsafeBitCast(CFArrayGetValueAtIndex(list, 0), to: CFMutableDictionary.self)
        CFDictionarySetValue(entry, Unmanaged.passUnretained(kCMSampleAttachmentKey_DisplayImmediately).toOpaque(),
                             Unmanaged.passUnretained(kCFBooleanTrue).toOpaque())
        return sample
    }
}

extension SharedAppVideo {
    static func position(_ point: CGPoint, in bounds: CGRect, picture: CGSize, starting: Bool) -> CGPoint? {
        guard picture.width > 0, picture.height > 0, bounds.width > 0, bounds.height > 0 else { return nil }
        let rect = AVMakeRect(aspectRatio: picture, insideRect: bounds)
        if starting && !rect.contains(point) { return nil }
        return CGPoint(x: min(1, max(0, (point.x - rect.minX) / rect.width)),
                       y: min(1, max(0, (point.y - rect.minY) / rect.height)))
    }
}

// Keep the visible region inside the picture, centering any axis that still fits.
struct SharedAppViewport {
    // Keep a swipe in the pane where it began, even if it crosses a divider.
    static func scrollAnchor(location: CGPoint, translation: CGPoint, frame: CGRect) -> CGPoint? {
        let start = CGPoint(x: location.x - translation.x, y: location.y - translation.y)
        guard !frame.isEmpty, frame.contains(start) else { return nil }
        return CGPoint(x: (start.x - frame.minX) / frame.width, y: (start.y - frame.minY) / frame.height)
    }

    static func wheelDelta(_ translation: CGPoint) -> (steps: CGSize, remainder: CGPoint) {
        // X11 consumes whole wheel notches. Retain the remainder between samples.
        let step: CGFloat = 18
        func notches(_ distance: CGFloat) -> CGFloat {
            min(10, max(-10, (-distance / step).rounded(.towardZero)))
        }
        let dx = notches(translation.x), dy = notches(translation.y)
        return (CGSize(width: dx, height: dy),
                CGPoint(x: translation.x + dx * step, y: translation.y + dy * step))
    }

    static func moved(_ point: CGPoint, by delta: CGPoint, frame: CGRect, bounds: CGRect) -> CGPoint {
        let visible = frame.intersection(bounds)
        guard !visible.isEmpty else { return point }
        let x = min(visible.maxX, max(visible.minX, frame.minX + point.x * frame.width + delta.x))
        let y = min(visible.maxY, max(visible.minY, frame.minY + point.y * frame.height + delta.y))
        return CGPoint(x: (x - frame.minX) / frame.width, y: (y - frame.minY) / frame.height)
    }

    static let maximum: CGFloat = 5
    let scale: CGFloat
    let offset: CGSize
    let frame: CGRect

    init(picture: CGSize, size: CGSize, zoom: CGFloat = 1, pan: CGSize = .zero) {
        scale = min(Self.maximum, max(1, zoom))
        guard picture.width > 0, picture.height > 0, size.width > 0, size.height > 0 else {
            offset = .zero
            frame = .zero
            return
        }
        let fit = AVMakeRect(aspectRatio: picture, insideRect: CGRect(origin: .zero, size: size))
        let width = fit.width * scale
        let height = fit.height * scale
        let x = max(0, (width - size.width) / 2)
        let y = max(0, (height - size.height) / 2)
        offset = CGSize(width: min(x, max(-x, pan.width)), height: min(y, max(-y, pan.height)))
        frame = CGRect(x: (size.width - width) / 2 + offset.width,
                       y: (size.height - height) / 2 + offset.height, width: width, height: height)
    }
}
