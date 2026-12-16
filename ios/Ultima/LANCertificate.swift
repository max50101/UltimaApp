import Foundation
import Security
import Network

// backend/scripts/lan-certificate.sh creates a self-issued ten-year EC leaf with
// a subject key identifier and SAN, without EKU. Only consider this profile
// after matching the complete DER fingerprint from a user-reviewed link.
enum LANCertificate {
    static func matches(_ leaf: SecCertificate, host: String) -> Bool {
        guard let ip = IPv4Address(host) else { return false }
        let octets = Array(ip.rawValue)
        guard octets[0] == 10 || (octets[0] == 172 && (16...31).contains(octets[1]))
                || (octets[0] == 192 && octets[1] == 168),
              SecCertificateCopySubjectSummary(leaf) as String? == "Ultima LAN server",
              let issuer = SecCertificateCopyNormalizedIssuerSequence(leaf),
              issuer == SecCertificateCopyNormalizedSubjectSequence(leaf),
              let start = SecCertificateCopyNotValidBeforeDate(leaf) as Date?,
              let end = SecCertificateCopyNotValidAfterDate(leaf) as Date?,
              start <= Date(), Date() <= end,
              end.timeIntervalSince(start) == 3650 * 86400 else { return false }
        let der = SecCertificateCopyData(leaf) as Data
        return hasAddress(der, ip: ip.rawValue)
    }

    // Read only the v3 TBSCertificate extension list. Never search arbitrary
    // certificate bytes for an address or accept an unknown extension.
    static func hasAddress(_ der: Data, ip: Data) -> Bool {
        var input = Fields(bytes: der)
        guard var certificate = input.take(0x30), input.bytes.isEmpty,
              var tbs = certificate.take(0x30), tbs.take(0xa0)?.bytes == Data([2, 1, 2]) else { return false }
        for tag: UInt8 in [0x02, 0x30, 0x30, 0x30, 0x30, 0x30] {
            guard tbs.take(tag) != nil else { return false }
        }
        guard var wrapper = tbs.take(0xa3), tbs.bytes.isEmpty,
              var extensions = wrapper.take(0x30), wrapper.bytes.isEmpty else { return false }
        var found = false
        var seen = Set<Data>()
        while !extensions.bytes.isEmpty {
            guard var item = extensions.take(0x30), let oid = item.take(0x06)?.bytes,
                  seen.insert(oid).inserted, var value = item.take(0x04), item.bytes.isEmpty else { return false }
            if oid == Data([0x55, 0x1d, 0x0e]) { continue } // Subject key identifier
            guard oid == Data([0x55, 0x1d, 0x11]), var names = value.take(0x30),
                  value.bytes.isEmpty else { return false }
            while let tag = names.bytes.first {
                guard tag == 0x82 || tag == 0x87, let name = names.take(tag) else { return false }
                if tag == 0x87 && name.bytes == ip { found = true }
            }
        }
        return found
    }

    private struct Fields {
        var bytes: Data

        mutating func take(_ tag: UInt8) -> Fields? {
            guard bytes.popFirst() == tag, let first = bytes.popFirst() else { return nil }
            var count = Int(first)
            if first >= 128 {
                guard first == 129 || first == 130, bytes.first != 0 else { return nil }
                count = 0
                for _ in 0..<(first - 128) {
                    guard let next = bytes.popFirst() else { return nil }
                    count = count * 256 + Int(next)
                }
                guard count >= 128 else { return nil }
            }
            guard bytes.count >= count else { return nil }
            defer { bytes = bytes.dropFirst(count) }
            return Fields(bytes: bytes.prefix(count))
        }
    }
}
