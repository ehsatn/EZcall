# Security Policy

EZcall handles phone calls, SMS, contacts, pairing secrets and device-to-device
links. Please report suspected security vulnerabilities privately rather than
opening a public issue with exploit details, secrets or personal data.

## Reporting a vulnerability

Use GitHub private vulnerability reporting:

<https://github.com/ehsatn/EZcall/security/advisories/new>

If private reporting is unavailable, open a minimal public issue asking for a
private contact channel and do not include vulnerability details or secrets.
Never post pairing QR payloads/secrets, APNs keys, relay/issuer/TURN/admin
tokens, signing certificates or provisioning profiles, user messages, call
recordings, phone numbers or full connection logs in a public issue.

Please include, where possible:

- Affected component: Android Sender/Receiver, iOS app, desktop client,
  protocol, relay/TURN, Guard, Guard edge, push service, audio test service or
  CI/tooling.
- Affected version, release tag or commit.
- A concise description of the issue and its security impact.
- Reproduction steps or a minimal proof of concept using synthetic data.
- Relevant logs with tokens, keys, identifiers, addresses and personal data
  removed or redacted.

We aim to acknowledge reports within 5 business days and to follow up after an
initial assessment. Fix timing depends on severity, affected platforms and
release coordination; we do not promise a fixed disclosure deadline. Please
allow us to investigate and prepare updates before public disclosure, and tell
us if you plan to publish. Credit can be included if you want it.

## Supported versions

Security fixes are made on the current `main` branch and published in the
latest GitHub release for each component. Older releases and standalone builds
from forks are not separately supported. Android builds target Android 8 or
later, iOS builds target iOS and iPadOS 16 or later, and desktop/service
components follow the requirements in their README files; minimum OS support
does not by itself guarantee security updates for old app versions.

## Scope

In scope:

- Android Sender and Receiver apps, iOS app and extensions, and the desktop
  client in this repository.
- EZcall protocol implementations, shared test vectors and pairing,
  authentication, encryption, replay-protection and LAN/Bluetooth transports.
- Services in `services/` (relay/TURN, Guard, Guard edge, push and audio test)
  and their deployment/configuration files in this repository.
- GitHub Actions workflows, dependency lockfiles and release/packaging scripts.

Usually out of scope:

- Vulnerabilities in third-party dependencies or platforms that are not
  exploitable through EZcall's usage (still report those upstream).
- Issues requiring a compromised device, OS, browser, keychain or root access,
  or physical access to an unlocked device.
- Spam, social engineering, denial-of-service without a demonstrated security
  impact, or missing hardening headers without an exploitable consequence.
- Known prototype limitations documented in component READMEs and
  [docs/security.md](docs/security.md), unless you find a new impact.

## Security model and secrets

See [docs/security.md](docs/security.md) for the threat model, pairing and
protocol details, and [docs/protocol-v1.md](docs/protocol-v1.md) for the wire
specification. In short: pairing secrets and message content stay on the
phones or encrypted links; services must never be given signing keys, APNs
keys, admin tokens or user plaintext in source control.

No secrets belong in the repository, including local `.env` files, `.p8`/APNs
keys, PEM/private keys, keystores, provisioning profiles, TURN credentials,
issuer/admin tokens, pairing secrets or real user data. Use GitHub Actions
secrets or the deployment platform's secret store for runtime configuration.
If you discover a committed secret, report it privately so it can be revoked
and rotated; do not copy it into an issue or pull request.

Please do not test against other people's devices, phone numbers, accounts or
production data. Use your own paired devices, synthetic fixtures and a local
or isolated service deployment.
