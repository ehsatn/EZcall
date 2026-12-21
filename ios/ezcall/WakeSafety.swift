import Foundation

/// The push server accepts only these APNs environments. Debug builds use a development provisioning profile.
enum PushRouteEnvironment {
    static func serverValue(development: Bool) -> String {
        development ? "sandbox" : "production"
    }

    #if DEBUG
    static let current = serverValue(development: true)
    #else
    static let current = serverValue(development: false)
    #endif
}

enum WakeDecision {
    case ignore, end, present

    static func fresh(_ at: Int64, now: Int64) -> Bool {
        let (age, overflow) = now.subtractingReportingOverflow(at)
        return !overflow && (-15_000...30_000).contains(age)
    }

    static func decide(verified: Bool, live: Bool, finished: Bool, mustReport: Bool) -> Self {
        if !mustReport && (!verified || live || finished) { return .ignore }
        if !verified || finished { return .end }
        return .present
    }
}

/// Keep only digests, including when switching between two concurrent calls.
struct RecentAudioKeys {
    private var digests: [Data] = []

    func contains(_ digest: Data) -> Bool { digests.contains(digest) }

    mutating func record(_ digest: Data) {
        digests.append(digest)
        if digests.count > 256 { digests.removeFirst() }
    }
}
