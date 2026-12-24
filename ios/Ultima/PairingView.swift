import SwiftUI

struct PairingView: View {
    @Environment(Workspace.self) private var workspace
    @Environment(\.dismiss) private var dismiss
    @Environment(\.scenePhase) private var phase
    @State private var client = PairingClient()
    @State private var input = ""
    @State private var link: PairingLink?
    @State private var device = UUID()
    @State private var account: Enrollment?
    @State private var busy = false
    @State private var loaded = false
    @State private var message = ""
    @State private var confirmLogout = false
    @State private var vpnDraft = ""
    @State private var vpnActive = ""
    @State private var needsPublication = false

    var body: some View {
        NavigationStack {
            Form {
                if let account {
                    Section("Enrolled server") {
                        Text(account.origin.absoluteString)
                        Text("Device ID").font(.caption)
                        Text(account.identity.deviceId.wireID).font(.footnote.monospaced())
                        Button("Check identity") { check() }
                        Button("Sign out", role: .destructive) { confirmLogout = true }
                    }
                    if VPNRoute.supported(account.origin, pin: account.pin) {
                        Section {
                            TextField("Server VPN address", text: $vpnDraft)
                                .keyboardType(.numbersAndPunctuation).autocorrectionDisabled()
                            Button("Verify and enable auto-switching") { setRoute(vpnDraft, account) }
                                .disabled(vpnDraft.isEmpty)
                            if !vpnActive.isEmpty {
                                Button("Use direct connection") { setRoute("", account) }
                            }
                        } header: {
                            Text(vpnActive.isEmpty ? "VPN route" : "Auto · LAN or VPN · \(vpnActive)")
                        } footer: {
                            Text("Enter the private IP of the computer running the Ultima bridge. Ultima tries LAN first, then VPN, using the paired certificate for both.")
                        }
                    }
                } else if let link {
                    Section("Review server before joining") {
                        Text(link.origin.absoluteString)
                        if !link.fingerprint.isEmpty {
                            Text("Certificate SHA-256").font(.caption)
                            Text(link.fingerprint).font(.footnote.monospaced())
                        }
                        Text(link.secret == nil ? "Version 1 can enroll this device only." :
                            "Version 2 can confirm the computer’s keys. Keep this sheet open until verification finishes.")
                        Button("Check server") {
                            perform {
                                try await client.checkServer(link.origin, pin: link.fingerprint)
                                message = "Ultima server reachable. No pairing code was sent."
                            }
                        }
                        Button("Join or check approval") { check() }
                        Button("Discard link", role: .cancel) { clear() }
                    }
                } else if loaded {
                    Section {
                        NavigationLink {
                            NumberPairingView(target: nil, onConnected: { dismiss() })
                        } label: {
                            Label("Use Account ID", systemImage: "number")
                        }
                    }
                    Section {
                        SecureField("One-use pairing link", text: $input)
                            .textInputAutocapitalization(.never).autocorrectionDisabled()
                        Button("Review link") {
                            device = UUID()
                            link = PairingLink(input)
                            input = ""
                            message = link == nil ? "Invalid link. Copy a new Ultima link from your computer." : ""
                        }.disabled(input.isEmpty)
                    } header: {
                        Text("Or use a one-use link")
                    } footer: {
                        Text("Use Add a device on your computer. Joining connects this iPhone to your account. Verify the computer’s keys to view shared terminals.")
                    }
                }
                if busy { ProgressView() }
                if !message.isEmpty { Text(message) }
                if !loaded && !busy { Button("Retry") { load() } }
            }
            .disabled(busy)
            .navigationTitle("Pair device")
            .toolbar { Button("Done") { dismiss() }.disabled(busy) }
            .interactiveDismissDisabled(busy)
            .confirmationDialog("Sign out and stop task reminders? Unsynced changes will stay on this iPhone and may become inaccessible. Revoke this device separately on your computer.",
                                isPresented: $confirmLogout, titleVisibility: .visible) {
                Button("Sign out locally", role: .destructive) {
                    perform {
                        try await client.forget()
                        workspace.signedOut()
                        account = nil
                        clear()
                    }
                }
            }
        }
        .onAppear { load() }
        .onChange(of: phase) {
            if phase == .background {
                input = ""
                link = nil
                message = ""
            }
        }
        .task(id: device) {
            guard link != nil else { return }
            do {
                try await Task.sleep(for: .seconds(300))
                guard link != nil else { return }
                input = ""
                link = nil
                message = "Link session expired. Check your enrollment before retrying."
            } catch is CancellationError { return }
            catch { link = nil }
        }
    }

    private func clear() {
        link = nil
        input = ""
        device = UUID()
        message = ""
        needsPublication = false
        vpnDraft = ""
        vpnActive = ""
    }

    private func setRoute(_ address: String, _ saved: Enrollment) {
        perform {
            try await client.setVPNRoute(address, for: saved)
            vpnActive = address
            vpnDraft = address
            message = address.isEmpty ? "Using direct connections." : "VPN verified. Automatic switching enabled."
        }
    }

    private func load() {
        perform {
            account = try await client.load()
            if let account {
                vpnActive = account.vpnAddress ?? ""
                vpnDraft = vpnActive
            }
            loaded = true
            if account != nil { message = "Saved enrollment. Check identity to refresh its status." }
        }
    }

    private func check() {
        perform {
            if account == nil, let link {
                account = try await client.join(link, id: device)
                needsPublication = true
            }
            guard let saved = account else { return }
            do {
                account = try await client.verify(saved, secret: link?.secret, publish: needsPublication)
            } catch PairingError.waiting {
                needsPublication = false
                throw PairingError.waiting
            }
            needsPublication = false
            link = nil
            message = account?.peer == nil ? "Account checked. Computer keys remain unverified." :
                "Account checked. The computer’s keys match the signed link confirmation."
        }
    }

    private func perform(_ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        busy = true
        message = ""
        Task { @MainActor in
            defer { busy = false }
            do { try await action() }
            catch let failure as PairingError { message = failure.rawValue }
            catch { message = PairingError.transport.rawValue }
        }
    }
}
