import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

struct IOSUpdatePolicy: Decodable {
    static let appStoreURL = URL(string: "https://apps.apple.com/app/id6839342016")!
    private static let policyURL = URL(string: "https://ehsatn.github.io/EZcall/ios-update.json")!
    /// Reject implausible policy values instead of bricking clients with a malformed or hostile policy file.
    static let maximumSupportedBuild = 1_000_000_000
    static let installedBuild = (Bundle.main.object(forInfoDictionaryKey: "CFBundleVersion") as? String).flatMap { Int($0) }
    static let minimumBuildKey = "ezcall.minimumSupportedBuild"
    private static let updatedAtKey = "ezcall.minimumSupportedBuildCheckedAt"

    let minimumSupportedBuild: Int

    static func requiresUpdate(installedBuild: Int?, minimumSupportedBuild: Int) -> Bool {
        guard let installedBuild, installedBuild > 0,
              (0...maximumSupportedBuild).contains(minimumSupportedBuild) else { return false }
        return installedBuild < minimumSupportedBuild
    }

    static func decodeMinimumSupportedBuild(from data: Data) -> Int? {
        guard let policy = try? JSONDecoder().decode(Self.self, from: data),
              (0...maximumSupportedBuild).contains(policy.minimumSupportedBuild) else { return nil }
        return policy.minimumSupportedBuild
    }

    @MainActor static var requiresCachedUpdate: Bool {
        let cached = UserDefaults.standard.integer(forKey: minimumBuildKey)
        return requiresUpdate(installedBuild: installedBuild,
                              minimumSupportedBuild: (0...maximumSupportedBuild).contains(cached) ? cached : 0)
    }

    @MainActor static func requiresUpdateForExternalAction() async -> Bool {
        let lastCheck = UserDefaults.standard.double(forKey: updatedAtKey)
        if Date().timeIntervalSince1970 - lastCheck >= 900 {
            await refreshMinimumSupportedBuild()
        }
        return requiresCachedUpdate
    }

    @MainActor static func refreshMinimumSupportedBuild() async {
        guard let minimum = await fetchMinimumSupportedBuild(), !Task.isCancelled else { return }
        UserDefaults.standard.set(minimum, forKey: minimumBuildKey)
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: updatedAtKey)
    }

    private static func fetchMinimumSupportedBuild() async -> Int? {
        #if DEBUG && targetEnvironment(simulator)
        if ProcessInfo.processInfo.arguments.contains("--ui-testing-offline") { return nil }
        #endif
        let request = URLRequest(url: policyURL, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 5)
        guard let (data, response) = try? await URLSession.shared.data(for: request),
              let response = response as? HTTPURLResponse, response.statusCode == 200,
              response.url == policyURL else { return nil }
        return decodeMinimumSupportedBuild(from: data)
    }
}
