import SwiftUI

struct TimerSection: View {
    let board: TaskBoardStore
    @State private var taking: String?
    @State private var finishing: PausedSession?

    private func duration(_ millis: Int64) -> String {
        Duration.milliseconds(millis).formatted(.time(pattern: .hourMinuteSecond))
    }

    var body: some View {
        let timer = board.state.timer
        let current = timer.authority
        if let message = timer.warning {
            Text(message).font(.footnote).foregroundStyle(.secondary)
        }
        if timer.provisional > 0 {
            Text("\(duration(timer.provisional)) awaiting review on desktop").font(.footnote)
        }
        if let interval = timer.local {
            Section("On this iPhone") {
                Text(interval.activity).font(.headline)
                TimelineView(.periodic(from: .now, by: 1)) { _ in
                    Text(duration(interval.displayMillis())).font(.title.monospacedDigit())
                        .accessibilityLabel("Elapsed time")
                        .accessibilityValue(Duration.milliseconds(interval.displayMillis()).formatted(.units(
                            allowed: [.hours, .minutes, .seconds], width: .wide)))
                }
                if interval.status == "RUNNING" {
                    HStack {
                        Button("Pause", systemImage: "pause") { board.change { try $0.timer.close(stop: false) } }
                        Spacer()
                        Button("Stop", systemImage: "stop") { board.change { try $0.timer.close(stop: true) } }
                    }.buttonStyle(.borderless)
                } else {
                    Text(interval.status == "PAUSED" ? "Paused · Waiting to sync" : "Stopped · Waiting to sync")
                }
            }
        } else if let id = current.sessionId {
            Section("Account timer") {
                Text(current.activity ?? "Running")
                Label(current.deviceName ?? "Another device", systemImage: "timer")
                if let started = current.startedAt {
                    Text(Date(timeIntervalSince1970: Double(started) / 1000), style: .timer).monospacedDigit()
                }
                Button("Continue on iPhone") { taking = id }.disabled(timer.command != nil)
            }
            .confirmationDialog("Take over this timer?", isPresented: .init(get: { taking != nil },
                set: { if !$0 { taking = nil } }), presenting: taking) { session in
                Button("Take over") { board.change { try $0.timer.request("take", session: session) } }
            } message: { _ in Text("This moves the active session to this iPhone when connected.") }
        }
        if timer.command != nil { Text("Timer change waiting for server confirmation").font(.caption) }
        if !timer.paused.isEmpty {
            Section("Paused") {
                ForEach(timer.paused) { session in
                    VStack(alignment: .leading) {
                        Text(session.activity)
                        Text(duration(session.elapsedMillis)).monospacedDigit().foregroundStyle(.secondary)
                        HStack {
                            Button("Resume") { board.change { try $0.timer.request("resume", session: session.id) } }
                            Spacer()
                            Button("Finish") { finishing = session }
                        }.buttonStyle(.borderless)
                    }
                }
            }
            .disabled(timer.local != nil || current.sessionId != nil || timer.command != nil)
            .confirmationDialog("Finish this paused session?", isPresented: .init(get: { finishing != nil },
                set: { if !$0 { finishing = nil } }), presenting: finishing) { session in
                Button("Finish", role: .destructive) { board.change { try $0.timer.request("finish", session: session.id) } }
            }
        }
    }
}
