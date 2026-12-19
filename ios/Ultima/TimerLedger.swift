import Foundation

struct AccountTimer: Codable, Equatable {
    var generation: Int64 = 0
    var sessionId: String?
    var deviceId: String?
    var deviceName: String?
    var segmentId: String?
    var activity: String?
    var taskId: String?
    var startedAt: Int64?
}

struct TimeOverview: Decodable {
    let authority: AccountTimer
    let provisionalMillis: Int64
}

struct PausedSession: Codable, Identifiable, Equatable {
    let id: String
    let activity: String
    let elapsedMillis: Int64
}

struct PausedPage: Decodable {
    let sessions: [PausedSession]
    let nextCursor: String?
}

struct TimerAction: Codable {
    var commandId = UUID().wireID
    let expectedGeneration: Int64
    let action: String
    let sessionId: String
    var segmentId: String?
}

struct TimerTick {
    var wall = Int64(Date.now.timeIntervalSince1970 * 1000)
    var ticks = Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000)
}

struct PhoneInterval: Codable {
    let session: String
    let segment: String
    let activity: String
    let task: String?
    let started: Int64
    var wall: Int64
    var ticks: Int64
    var priorElapsed: Int64 = 0
    var elapsed: Int64 = 0
    var estimated = false
    var changed = false
    var status = "RUNNING"
    var generation: Int64?

    mutating func sample(_ now: TimerTick) {
        guard status == "RUNNING" else { return }
        let delta = now.wall - wall
        let monotonic = now.ticks - ticks
        if monotonic < 0 { estimated = true }
        if abs(delta - monotonic) > 5000 { changed = true }
        elapsed += max(0, monotonic < 0 ? delta : monotonic)
        wall = now.wall
        ticks = now.ticks
    }

    func displayMillis(_ now: TimerTick = TimerTick()) -> Int64 {
        var copy = self
        copy.sample(now)
        return copy.priorElapsed + copy.elapsed
    }

    func upload(account: String, device: String) throws -> Data {
        guard elapsed <= 31_536_000_000 else { throw BoardFault.invalid }
        let part: [String: Any] = ["id": segment, "deviceId": device, "startedAt": started,
            "endedAt": status == "RUNNING" ? NSNull() : wall as Any, "elapsedMillis": elapsed,
            "estimated": estimated, "clockChanged": changed]
        let payload: [String: Any] = ["id": session, "ownerId": account, "activity": activity,
            "taskId": task as Any? ?? NSNull(), "startedAt": started, "status": status,
            "revision": 1, "segments": [part]]
        return try JSONSerialization.data(withJSONObject: ["operationId": UUID().wireID, "session": payload],
                                          options: .sortedKeys)
    }
}

struct TimerLedger: Codable {
    var authority = AccountTimer()
    var local: PhoneInterval?
    var paused: [PausedSession] = []
    var provisional: Int64 = 0
    var uploads: [Data] = []
    var command: TimerAction?
    var warning: String?

    // A running local interval always needs a new monotonic sample. Idle
    // responses can skip both re-encoding the board and notifying SwiftUI.
    func needsCheckpoint(_ overview: TimeOverview) -> Bool {
        local != nil || command != nil || authority != overview.authority || provisional != overview.provisionalMillis
    }

    mutating func start(_ task: BoardTask, now: TimerTick = TimerTick()) throws {
        guard local == nil, authority.sessionId == nil, command == nil else { throw BoardFault.stale }
        local = PhoneInterval(session: UUID().wireID, segment: UUID().wireID, activity: task.title,
                              task: task.id, started: now.wall, wall: now.wall, ticks: now.ticks)
        warning = nil
    }

    mutating func close(stop: Bool, now: TimerTick = TimerTick()) throws {
        guard var interval = local, interval.status == "RUNNING" else { throw BoardFault.stale }
        interval.sample(now)
        interval.status = stop ? "STOPPED" : "PAUSED"
        local = interval
    }

    mutating func request(_ action: String, session: String) throws {
        guard local == nil, command == nil else { throw BoardFault.stale }
        if action == "take" {
            guard authority.sessionId == session else { throw BoardFault.stale }
        } else {
            guard ["resume", "finish"].contains(action), authority.sessionId == nil,
                  paused.contains(where: { $0.id == session }) else { throw BoardFault.stale }
        }
        command = TimerAction(expectedGeneration: authority.generation, action: action, sessionId: session,
                              segmentId: action == "finish" ? nil : UUID().wireID)
        warning = nil
    }

    // Only attach a new native clock after re-reading the current generation.
    // A cached command response can already have been superseded on another device.
    mutating func reconcile(_ current: AccountTimer, device: String, now: TimerTick = TimerTick()) throws {
        authority = current
        if let sent = command {
            if ["resume", "take", "claim"].contains(sent.action),
               current.generation > sent.expectedGeneration,
               current.sessionId == sent.sessionId, current.segmentId == sent.segmentId,
               current.deviceId == device, let segment = current.segmentId,
               let activity = current.activity, let started = current.startedAt {
                if sent.action != "claim" {
                    local = PhoneInterval(session: sent.sessionId, segment: segment, activity: activity,
                                          task: current.taskId, started: started, wall: now.wall, ticks: now.ticks,
                                          priorElapsed: paused.first { $0.id == sent.sessionId }?.elapsedMillis ?? 0)
                }
                local?.generation = current.generation
            } else if ["resume", "take", "claim"].contains(sent.action) {
                if sent.action == "claim", local?.status == "RUNNING" {
                    try close(stop: false, now: now)
                }
                warning = "Timer ownership changed. Check the current device."
            }
            command = nil
        }
        guard var interval = local else { return }
        interval.sample(now)
        if let generation = interval.generation,
           current.generation != generation || current.segmentId != interval.segment || current.deviceId != device {
            if interval.status == "RUNNING" { interval.status = "PAUSED" }
            warning = "Another device took over. This interval was saved for review."
        } else if interval.generation == nil && current.sessionId != nil {
            if interval.status == "RUNNING" { interval.status = "PAUSED" }
            warning = "An account timer is already running. Local time was saved separately."
        } else if interval.status == "RUNNING" && interval.generation == nil {
            command = TimerAction(expectedGeneration: current.generation, action: "claim",
                                  sessionId: interval.session, segmentId: interval.segment)
        } else if interval.status != "RUNNING", let generation = interval.generation {
            command = TimerAction(expectedGeneration: generation, action: interval.status == "STOPPED" ? "stop" : "pause",
                                  sessionId: interval.session)
        }
        local = interval
    }

    mutating func advanceDemo() {
        if let interval = local, interval.status != "RUNNING" {
            if interval.status == "PAUSED" {
                paused.append(PausedSession(id: interval.session, activity: interval.activity, elapsedMillis: interval.elapsed))
            }
            local = nil
        }
        if let command, let index = paused.firstIndex(where: { $0.id == command.sessionId }) {
            let item = paused.remove(at: index)
            if command.action == "resume", let segment = command.segmentId {
                let now = TimerTick()
                local = PhoneInterval(session: item.id, segment: segment, activity: item.activity, task: nil,
                                      started: now.wall, wall: now.wall, ticks: now.ticks, elapsed: item.elapsedMillis)
            }
            self.command = nil
        }
    }

    mutating func checkpoint(account: String, device: String) throws {
        guard let interval = local else { return }
        uploads.append(try interval.upload(account: account, device: device))
        if interval.estimated || interval.changed { warning = "Clock continuity changed. Review time on the desktop." }
        if interval.status != "RUNNING" { local = nil }
    }
}
