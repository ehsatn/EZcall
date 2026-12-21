import Foundation

@main
struct WakeSafetyChecks {
    static func main() {
        let now: Int64 = 1_800_000_000_000
        precondition(WakeDecision.fresh(now - 30_000, now: now))
        precondition(WakeDecision.fresh(now + 15_000, now: now))
        for at in [now - 30_001, now + 15_001, Int64.min, Int64.max] {
            precondition(!WakeDecision.fresh(at, now: now))
        }
        for required in [true, false] {
            let discard: WakeDecision = required ? .end : .ignore
            precondition(WakeDecision.decide(verified: false, live: false, finished: false, mustReport: required) == discard)
            precondition(WakeDecision.decide(verified: true, live: false, finished: true, mustReport: required) == discard)
            precondition(WakeDecision.decide(verified: true, live: false, finished: false, mustReport: required) == .present)
        }
        precondition(WakeDecision.decide(verified: true, live: true, finished: false, mustReport: false) == .ignore)
        precondition(PushRouteEnvironment.serverValue(development: true) == "sandbox")
        precondition(PushRouteEnvironment.serverValue(development: false) == "production")
        var keys = RecentAudioKeys()
        let first = Data(repeating: 1, count: 32)
        precondition(!keys.contains(first))
        keys.record(first)
        keys.record(Data(repeating: 2, count: 32))
        precondition(keys.contains(first))
        print("Wake safety checks passed.")
    }
}
