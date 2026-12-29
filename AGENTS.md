# EZcall project instructions

## Workspace and Git

- On the owner's Windows workspace, `G:\ezcall\applications` is the main checkout and `G:\ezcall\designs` holds editable design sources and exported publication graphics. Keep existing unfinished worktrees in `applications/.worktrees/<branch>` and retained snapshots and build artifacts in `applications/.local-archive`. Exclude `/.worktrees/` and `/.local-archive/` from the main checkout with the repository's local Git excludes.
- Do all new application work directly on local `main`. Use the main checkout for implementation, commits, verification, and release preparation. Create no new local development branches or worktrees. Existing unfinished worktrees keep their local branches until their intended changes are integrated into `main`.
- Keep `main` as the sole long-lived branch on GitHub and preserve its branch protection. GitHub requires a pull request and the required checks for publication. Ask the owner before creating a temporary remote branch for a pull request, then remove that branch after merge.
- Before removing a worktree, check its tracked changes, untracked and ignored files, and whether its intended changes are in the target branch. Preserve local changes and any artifacts that are still needed.

## Graphic design and Telegram

- For all EZcall Telegram and Instagram artwork, including feed posts, Reels covers and Stories, use the [approved cloud server image](../designs/ezcall-cloud-server-telegram-v3.png) as the fixed visual reference. Inspect it before designing. Match its translucent icy blue 3D glass, rounded edges, highlights, lighting and blue brand background across formats. Change the subject to fit the topic and follow the [design guide](../designs/EZcall-Telegram-Design-Style.md) for layout. Keep this style until the owner explicitly changes it.

- Use Meem (میم) for Persian text and DM Sans for English text in design assets. Apply both fonts to their respective text in bilingual designs. Preserve the typography of approved platform lockups documented in the style guide. These font choices apply only to graphic design deliverables. Application and website UI typography follows its own project conventions.
- For low-text posts, Stories, and Reels covers, use the [owner-edited Hanofer Story](../designs/ezcall-hanofer-5300-story-layout-reference.png) as the layout reference. Match the shared visual edges of the text lines with natural Persian kashida and English tracking, and keep the EZcall logo and the relevant companion mark together in the higher top row. Use the design guide for the square adaptation.
- For an EZcall Telegram publication, first design the post image in VectorCraft. Save the editable `.vectorcraft` source and exported image under `G:\ezcall\designs`, then use that export in the Telegram post. If VectorCraft or a required design font is unavailable, report the blocker.
- ImageGen is optional for supporting artwork such as a transparent cutout. When used, bring the asset into VectorCraft and complete the publication graphic there. Continue in VectorCraft if ImageGen is unavailable.

## Mobile app interfaces

- Both Android apps, Sender and Receiver, must follow Material Design throughout. Use Material components and patterns for navigation, controls, dialogs, typography, color, and interaction states.
- The iPhone app must follow Apple's iOS design conventions using native SwiftUI components and patterns for navigation, controls, sheets, lists, and system interactions.
- Apply these standards when designing, implementing, and reviewing mobile UI. For UI changes, check the affected screens for platform conventions and accessibility.

## Android APK builds

- For every standalone Sender or Receiver build for distribution or physical device testing, produce two optimized APKs per requested app. Keep the usual filename for the general ARM build (`armeabi-v7a` and `arm64-v8a`) and add `-arm64` to the separate 64-bit build (`arm64-v8a` only). Prefer the smaller ARM64 file for confirmed ARM64 devices such as the Galaxy S22 Ultra.
- Follow the [Android build instructions](android/README.md). Copy each APK before the next build overwrites it. Verify the native libraries, size and signing certificate of each deliverable. Keep WebRTC and call features intact.
- Include x86 and x86_64 in standalone distribution APKs only when explicitly requested. Preserve emulator support in debug builds and the existing Google Play bundle configuration.

## iOS capabilities

The owner removed CarPlay support on 27 December 2026 after the communication entitlement was not granted. Keep it out of the app, scene manifest and signing profiles unless the owner explicitly restores it. Preserve CallKit, Siri and default calling and messaging.

## Release integration

- Start release preparation from the current `origin/main`. Track each approved change through its source commit or local diff and its verification. Account for duplicates and dependencies before integrating existing work.
- Integrate and verify approved changes on local `main`, then publish them through GitHub's protected `main` workflow. Run the relevant Android and iOS checks and record any device tests still pending. Build releases from the verified commit on GitHub `main` or a tag on that commit.
