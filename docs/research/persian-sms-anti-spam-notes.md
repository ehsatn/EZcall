# Persian SMS anti-spam field notes

## Scope and method

Notes from a static review of a locally installed Persian SMS anti-spam client. The application name, package, version, identifiable class/file names, proprietary rule lists and assets are deliberately omitted. No runtime network traffic was captured, and no third-party lists or data were copied. The goal is to capture the anti-spam architecture and turn it into an independent EZcall design. These are static-analysis observations with confidence limits, not reproduced runtime claims; the reviewed build's exact version/hash is intentionally withheld to avoid identifying it.

## Observed anti-spam pipeline

The reviewed client performs filtering locally, without sending each message or sender to a server.

1. **Input normalization**
   - Persian/Arabic character folding (for example Arabic `ك`/`ي` to Persian `ک`/`ی`, and `ؤ` to `و`).
   - Persian and Arabic-Indic digit variants are handled in checks, parsing and generation of matching keys.
   - Sender numbers are normalized (country/trunk prefixes and separators) before list lookup.

2. **Trusted sender allowlist**
   - A hardcoded allowlist covers major Iranian banks, mobile operators, emergency/government numbers, payment and delivery services, and the application's own service center.
   - Matching senders bypass spam checks entirely. This is the main false-positive safeguard for OTP, bank and service messages.
   - Lists are static in the APK; the design has no remote refresh for this part.

3. **User-controlled lists and global switch**
   - A local SQLite table stores user blacklists and whitelists.
   - Precedence is effectively: user blacklist → user whitelist → global blocker switch → other checks.
   - The user can add/remove numbers manually or from contacts and move blocked conversations back to the inbox.

4. **Script and sender-shape checks**
   - A Persian/Arabic-script check excludes English/Latin messages from spam classification in this design; messages without Persian characters are treated as not spam.
   - Non-standard sender lengths/patterns are used as a weak spam signal unless the sender is a trusted or special service number.
   - A few explicit sender/service exceptions bypass the heuristics.

5. **Deterministic keyword/regex rules**
   - Activation/OTP-related phrases are recognized so legitimate account-verification texts are not blocked.
   - Separate rule groups cover operators (packages, credit, missed calls), bank/account messages, bill payments, tax, net recharge, delivery/parcel, and malware-associated domains.
   - The rules are ordered and return early; most messages are decided before any statistical scoring.

6. **Small offline classifier**
   - Only messages surviving the allowlists and rules reach a tiny vector classifier.
   - It builds a 24-element binary feature vector from:
     - symbols/formatting tokens (for example `*`, `#`, `%`, `?` and line breaks);
     - 18 Persian promotional/urgency keywords (prizes, free, charge, buy, send, amount, code, message, etc.).
   - The vector is compared with 4 class prototype vectors using cosine similarity; a best score above **0.8** marks the message as spam ("detected by ML").
   - This is a tiny static vector model, not a trained language model. It is fast and fully offline but uncalibrated and easy to evade with paraphrasing, spacing, synonyms or non-Persian text.

7. **Bank/operator recognition**
   - Sender-number maps associate known bank/operator service numbers with bank/operator names and icons for display and message categorization.
   - Not a spam decision by itself, but useful metadata for classification and search.

8. **Remote configuration**
   - The client contains remote-config feature flags (including fields named for blocker numbers and online contacts), but static analysis found no active consumer of those two fields in the reviewed build.
   - Effective blocking remains local; treat remote config as an optional signed list/rules update channel, not as proof that filtering happens server-side.

## How blocked messages are handled

- Detected spam is quarantined in a local blocked folder instead of silently deleted.
- The inbox can be scanned in bulk and spam moved to the blocked folder.
- Users get summary reminders and can mark-all-read, delete, move back to inbox, whitelist the sender, or disable the blocker.
- This "quarantine, explain and recover" UX is worth keeping in EZcall.

## Strengths

- **Offline and low-latency**: no per-message API call; works without network.
- **Hard allowlist protection**: known bank/operator/service senders are protected before any model runs.
- **Explainable rule ordering**: most decisions come from deterministic checks.
- **User override**: blacklist/whitelist and inbox recovery prevent permanent lockout.
- **Tiny footprint**: the classifier is just small fixed vectors.

## Weaknesses and gaps

- Hardcoded rules and sender lists go stale; new bank numbers, spelling variants or typo-laden spam evade them.
- The tiny cosine classifier is static and brittle; it does not learn from corrections and lacks calibrated confidence.
- Sender-number length heuristics can misclassify legitimate short codes or foreign numbers.
- OTP/activation keyword rules are fragile by language (spaces, ZWNJ, typos); legitimate promotional-looking bank/service messages are the main false-positive risk.
- No feedback learning from "not spam"/"block sender" beyond list edits.
- Limited multilingual handling (English messages are excluded).
- The reference implementation has no real-time reputation data or server lookup; a reputation layer would need its own privacy and abuse model.
- No evidence of a robust evaluation set, precision/recall metrics or adversarial tests in the app itself.

## EZcall design takeaways

1. **Keep filtering local and layered**
   - Layer 0: normalization + trusted-sender allowlist.
   - Layer 1: explicit user black/white lists and personal rules.
   - Layer 2: deterministic rule engine with reason codes.
   - Layer 3: small trained classifier/embedding model with calibrated confidence.
   - Layer 4: optional small LLM verifier only for genuinely ambiguous cases; never in the hot path by default.

2. **Zero tolerance for OTP/bank false positives**
   - Critical-topic guard: known bank/OTP/service patterns require strong, explicit evidence before being marked spam.
   - Allowlist known service numbers from official sources, with signed snapshot updates.
   - Quarantine rather than delete; always show "why flagged" and one-tap "not spam / trust sender".

3. **Build our own data, not copied lists**
   - Seed bank/operator/government service numbers from official/public sources.
   - Version and sign rule/list snapshots (see Guard RFC); accept user reports only with explicit consent and aggregation.
   - Keep per-user corrections local; no message content upload by default.

4. **Measure before shipping**
   - Held-out tests on Persian/Arabic digit variants, ZWNJ, typos, LTR/English mixed text and adversarial hard negatives.
   - Track spam precision/recall/F1, per-category accuracy, and **OTP/bank false-positive count** separately; target zero critical false positives.
   - Benchmark latency, memory and battery on the Redmi test phone.
   - Build an independently licensed evaluation set (newly generated synthetic messages plus consented, de-identified examples), version it, and keep source/license notes. Never copy third-party rule lists, allowlists or message corpora. Gate any automatic quarantine behind held-out precision checks and zero OTP/bank false positives; otherwise present results as review-only suggestions.

5. **UX**
   - Dedicated folders/categories (OTP, bank/transactions, service, delivery, operator, promo, personal) with search and bulk actions.
   - Blocked folder with move-to-inbox and trust/block actions.
   - Downloadable, updateable Guard snapshot; no ads/analytics inside SMS content handling.
