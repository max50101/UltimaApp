import Network
import SwiftUI

struct NumberPairingView: View {
    let target: AccountDevice?
    var onConnected: (() -> Void)? = nil
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var client = PairingClient()
    @State private var address = ""
    @State private var number = ""
    @State private var servers: [String] = []
    @State private var browser: NWBrowser?
    @State private var work: Task<Void, Never>?
    @State private var pending: PendingComparison?
    @State private var code: String?
    @State private var message = ""
    @State private var connected = false

    var body: some View {
        Form {
            if connected {
                Label("Computer verified", systemImage: "checkmark.shield.fill")
                Button("Done") { close() }
            } else {
                if let target {
                    Section("Verify computer") {
                        Text(target.name)
                        Text(target.id.wireID).font(.caption.monospaced())
                    }
                } else if work == nil && pending == nil {
                    Section("Account ID") {
                        TextField("Nine-digit Account ID", text: $number).keyboardType(.numberPad)
                    }
                    Section {
                        TextField("HTTPS server address", text: $address)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                        if browser == nil {
                            Button("Find local servers") { discover() }
                        } else if servers.isEmpty {
                            Text("Searching… You can also enter the address manually.")
                        }
                        ForEach(servers, id: \.self) { server in
                            Button(server) { address = server }
                        }
                    } footer: {
                        Text("Check the server address against the one shown in Ultima on your computer.")
                    }
                }
                if let code {
                    Section("Compare all six digits") {
                        Text("\(code.prefix(3)) \(code.suffix(3))")
                            .font(.largeTitle.monospacedDigit().bold()).privacySensitive()
                        if pending != nil {
                            if work == nil {
                                Button("Numbers match") { confirm() }
                            } else {
                                ProgressView("Verifying computer…")
                            }
                        } else {
                            Text("If both numbers match, choose Allow on the computer.")
                        }
                        if work == nil || pending == nil {
                            Button("Numbers don’t match", role: .destructive) { stop(); close() }
                        }
                    }
                } else if work != nil {
                    ProgressView("Waiting for the computer…")
                    Text("Open Server in Ultima on your computer and choose Show the number.")
                } else {
                    Section {
                        Button(target == nil ? "Join my account" : "Compare numbers") { start() }
                            .disabled(target == nil && (NumberPairing.digits(number) == nil ||
                                NumberPairing.endpoint(address, discovered: false) == nil))
                    } footer: {
                        Text("Keep Ultima open on both devices. You’ll compare a six-digit number before verifying the computer.")
                    }
                }
                if !message.isEmpty { Text(message) }
            }
        }
        .navigationTitle(target == nil ? "Account ID" : "Verify computer")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !connected { Button("Cancel") { stop(); close() } }
        }
        .onDisappear { stop() }
        .onChange(of: phase) {
            if phase == .background && !connected { stop(); number = "" }
        }
        .task(id: pending?.deadline) {
            guard let deadline = pending?.deadline else { return }
            do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
            stop()
            message = NumberError.expired.rawValue
        }
    }

    private func close() {
        if let onConnected { onConnected() } else { dismiss() }
    }

    private func discover() {
        let search = NWBrowser(for: .bonjourWithTXTRecord(type: "_ultima._tcp", domain: "local."), using: .tcp)
        search.browseResultsChangedHandler = { results, _ in
            let urls = results.compactMap { result -> String? in
                guard case .bonjour(let txt) = result.metadata, txt.dictionary["v"] == "1",
                      let url = txt.dictionary["url"] else { return nil }
                return NumberPairing.endpoint(url, discovered: true)?.absoluteString
            }
            Task { @MainActor in
                guard browser != nil else { return }
                servers = Set(urls).sorted()
            }
        }
        browser = search
        search.start(queue: .main)
    }

    private func stop() {
        browser?.cancel()
        browser = nil
        servers = []
        work?.cancel()
        work = nil
        pending = nil
        code = nil
    }

    private func start() {
        stop()
        message = ""
        work = Task {
            do {
                let result = try await client.compare(origin: NumberPairing.endpoint(address, discovered: false),
                    digits: NumberPairing.digits(number), target: target) { value in
                        if !Task.isCancelled { code = value }
                    }
                guard !Task.isCancelled else { return }
                pending = result
                work = nil
            } catch { failed(error) }
        }
    }

    private func confirm() {
        guard let pending else { return }
        work = Task {
            do {
                _ = try await client.confirm(pending)
                guard !Task.isCancelled else { return }
                connected = true
                stop()
            } catch { failed(error) }
        }
    }

    private func failed(_ error: Error) {
        guard !Task.isCancelled else { return }
        let confirming = pending != nil
        stop()
        if let reason = error as? NumberError {
            message = reason.rawValue
        } else if let reason = error as? PairingError, reason != .unavailable {
            message = reason.rawValue
        } else {
            message = "Couldn’t complete the request. Check the Account ID and server address."
        }
        if confirming && target == nil { message += " Check Home for your computer before retrying." }
    }
}
