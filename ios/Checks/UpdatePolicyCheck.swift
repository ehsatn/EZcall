import Foundation

@main
struct UpdatePolicyCheck {
    static func main() throws {
        let shippedPolicy = try Data(contentsOf: URL(fileURLWithPath: "docs/ios-update.json"))
        precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(from: shippedPolicy) != nil)
        precondition(IOSUpdatePolicy.requiresUpdate(installedBuild: 47, minimumSupportedBuild: 48))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 48, minimumSupportedBuild: 48))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 49, minimumSupportedBuild: 48))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 47, minimumSupportedBuild: 0))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: nil, minimumSupportedBuild: 48))
        let update = Data(#"{"minimumSupportedBuild":48}"#.utf8)
        precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(from: update) == 48)
        let cap = IOSUpdatePolicy.maximumSupportedBuild
        precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(
            from: Data(#"{"minimumSupportedBuild":\#(cap)}"#.utf8)) == cap)
        precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(
            from: Data(#"{"minimumSupportedBuild":0}"#.utf8)) == 0)
        for invalid in [#"{}"#, #"{"minimumSupportedBuild":-1}"#, #"{"minimumSupportedBuild":"48"}"#,
                        #"{"minimumSupportedBuild":48.5}"#, #"{"minimumSupportedBuild":true}"#,
                        #"{"minimumSupportedBuild":null}"#, #"{"minimumSupportedBuild":[48]}"#,
                        #"{"minimumSupportedBuild":999999999999999999999999}"#] {
            precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(from: Data(invalid.utf8)) == nil)
        }
        precondition(IOSUpdatePolicy.decodeMinimumSupportedBuild(
            from: Data(#"{"minimumSupportedBuild":\#(cap + 1)}"#.utf8)) == nil)
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 47, minimumSupportedBuild: -1))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 47, minimumSupportedBuild: Int.max))
        precondition(!IOSUpdatePolicy.requiresUpdate(installedBuild: 0, minimumSupportedBuild: 48))
    }
}
