# EZcall project instructions

## Workspace and Git

- On the owner's Windows workspace, `G:\ezcall\applications` is the main checkout and `G:\ezcall\designs` holds editable design sources and exported publication graphics. Keep existing unfinished worktrees in `applications/.worktrees/<branch>` and retained snapshots and build artifacts in `applications/.local-archive`. Exclude `/.worktrees/` and `/.local-archive/` from the main checkout with the repository's local Git excludes.
- Do all new application work directly on local `main`. Use the main checkout for implementation, commits, verification, and release preparation. Create no new local development branches or worktrees. Existing unfinished worktrees keep their local branches until their intended changes are integrated into `main`.
- Keep `main` as the sole long-lived branch on GitHub and preserve its branch protection. GitHub requires a pull request and the required checks for publication. Ask the owner before creating a temporary remote branch for a pull request, then remove that branch after merge.
- Before removing a worktree, check its tracked changes, untracked and ignored files, and whether its intended changes are in the target branch. Preserve local changes and any artifacts that are still needed.

## Graphic design and Telegram

- For EZcall graphics, use the [EZcall design style guide](../designs/EZcall-Telegram-Design-Style.md) by default. It records the approved VectorCraft layout, Persian text justification and kashida, logo sizing, typography hierarchy, blue glass artwork, and brand arcs.

- Use Meem (میم) for Persian text and DM Sans for English text in design assets. Apply both fonts to their respective text in bilingual designs. Preserve the typography of approved platform lockups documented in the style guide. These font choices apply only to graphic design deliverables. Application and website UI typography follows its own project conventions.
- For an EZcall Telegram publication, first design the post image in VectorCraft. Save the editable `.vectorcraft` source and exported image under `G:\ezcall\designs`, then use that export in the Telegram post. If VectorCraft or a required design font is unavailable, report the blocker.
- ImageGen is optional for supporting artwork such as a transparent cutout. When used, bring the asset into VectorCraft and complete the publication graphic there. Continue in VectorCraft if ImageGen is unavailable.

## Mobile app interfaces

- Both Android apps, Sender and Receiver, must follow Material Design throughout. Use Material components and patterns for navigation, controls, dialogs, typography, color, and interaction states.
- The iPhone app must follow Apple's iOS design conventions using native SwiftUI components and patterns for navigation, controls, sheets, lists, and system interactions.
- Apply these standards when designing, implementing, and reviewing mobile UI. For UI changes, check the affected screens for platform conventions and accessibility.

## Release integration

- Start release preparation from the current `origin/main`. Track each approved change through its source commit or local diff and its verification. Account for duplicates and dependencies before integrating existing work.
- Integrate and verify approved changes on local `main`, then publish them through GitHub's protected `main` workflow. Run the relevant Android and iOS checks and record any device tests still pending. Build releases from the verified commit on GitHub `main` or a tag on that commit.
