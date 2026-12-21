import AuthenticationServices
import SwiftUI

final class CredentialProviderViewController: ASCredentialProviderViewController {
    @available(iOS 17.0, *)
    override func provideCredentialWithoutUserInteraction(for credentialRequest: any ASCredentialRequest) {
        let identity = credentialRequest.credentialIdentity
        guard #available(iOS 18.0, *), credentialRequest.type == .oneTimeCode, let id = identity.recordIdentifier,
              let domain = domain(of: identity.serviceIdentifier),
              let entry = RelayPasscodeStore.current().first(where: { $0.domain == domain }),
              id == domain || id == entry.id else {
            cancel(.credentialIdentityNotFound)
            return
        }
        complete(entry)
    }

    @available(iOS 17.0, *)
    override func prepareInterfaceToProvideCredential(for credentialRequest: any ASCredentialRequest) {
        provideCredentialWithoutUserInteraction(for: credentialRequest)
    }

    @available(iOS 18.0, *)
    override func prepareOneTimeCodeCredentialList(for serviceIdentifiers: [ASCredentialServiceIdentifier]) {
        let domains = Set(serviceIdentifiers.compactMap(domain))
        let controller = UIHostingController(rootView: NavigationStack {
            // A replacement SMS can arrive or expire while this picker is visible.
            TimelineView(.periodic(from: .now, by: 2)) { _ in
                let entries = RelayPasscodeStore.current().filter { entry in
                    entry.isVisibleForAutoFill(domains: domains)
                }
                List {
                    ForEach(entries) { entry in
                        Button {
                            guard let current = RelayPasscodeStore.current().first(where: { $0.matchesSelection(entry) }) else {
                                self.cancel(.credentialIdentityNotFound)
                                return
                            }
                            self.complete(current)
                        } label: {
                            LabeledContent(entry.domain ?? entry.sender, value: entry.code)
                                .monospacedDigit()
                        }
                    }
                }
                .overlay {
                    if entries.isEmpty { Text("No Recent Codes").foregroundStyle(.secondary) }
                }
            }
            .navigationTitle("SMS Verification Codes")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Cancel") { self.cancel(.userCanceled) }
                }
            }
        })
        addChild(controller)
        controller.view.frame = view.bounds
        controller.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(controller.view)
        controller.didMove(toParent: self)
    }

    private func domain(of service: ASCredentialServiceIdentifier) -> String? {
        if service.type == .domain { return service.identifier.lowercased() }
        return URL(string: service.identifier)?.host?.lowercased()
    }

    @available(iOS 18.0, *)
    private func complete(_ entry: RelayPasscode) {
        extensionContext.completeOneTimeCodeRequest(using: ASOneTimeCodeCredential(code: entry.code), completionHandler: nil)
    }

    private func cancel(_ code: ASExtensionError.Code) {
        extensionContext.cancelRequest(withError: NSError(domain: ASExtensionErrorDomain, code: code.rawValue))
    }
}
