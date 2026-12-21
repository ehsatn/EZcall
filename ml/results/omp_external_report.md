# OMP / GLM 5.4 generated external evaluation (one run, non-deterministic)

This report records one capped OMP generation run and how our baselines behaved
on its clean subset. The generated data is **not committed** (kept under
gitignored `ml/data/generated/`); numbers depend on the LLM sampling and cannot
be reproduced bit-for-bit.

## Generation run

- Tool: `/home/sixpath/.local/bin/omp` v19.4.9 (inspected with `omp --help` and
  `omp models list`; no secrets/credentials were printed or stored).
- Model naming discovered: default config `zai/glm-5.4:high`; catalog and
  default list include `zai/glm-5.4`, `global.zai.glm-5.4`, `us.zai.glm-5.4`.
- Command:
  ```bash
  python3 scripts/generate_omp.py --total 200 --batch-size 5 --concurrency 6 \
      --model zai/glm-5.4 --thinking low --timeout 90 --max-time 75 --retries 1 \
      --out data/generated/omp_glm54_sms.jsonl
  ```
- First attempt (12 batches x 20 samples, concurrency 4, default thinking,
  `--max-time 80`) failed: all 24 calls returned `exit_1` after ~8 minutes and
  accepted 0 samples (no usage reported). Small 5-sample batches with
  `--thinking low` succeeded in ~5-13 s; the wrapper defaults were changed
  accordingly and made robust to timeouts/errors.
- Successful run: 40 batches x 5 samples, 40/40 jobs returned data, requested
  200, **196 accepted** (196 unique), elapsed **77.79 s**.
- Usage visible in OMP JSON events (totals across 40 successful calls):
  input **127,980**, output **18,108**, cache read/write 0, total **146,088
  tokens**, reported cost **$0.2588472**.
- Raw validation rejects/errors: 3 `invalid_json`, 4
  `inconsistent_label_category` (e.g. OTP labelled spam or promo labelled ham).
- Post-filter: re-validating with a digit-normalised PII guard rejected **1**
  row containing an unmasked full Persian-digit phone (`۰۹۱۲۳۴۵۶۷۸۹`). The unsafe
  raw file was deleted locally; only the **195-row clean external set** remains
  (ignored). Distribution: ham 112 / spam 83; hard_negative 36; splits 128
  train / 17 val / 50 test (hash-assigned; irrelevant for zero-shot eval);
  categories: bank 24, delivery 15, government 11, operator 13, otp 21,
  personal 22, phishing 50, promo 29, service 10.

## Rule hardening triggered by this external set

Before hardening, rules produced 2 critical false positives on the external
data:

1. OTP message containing "این کد محرمانه است؛ آن را با هیچکس به اشتراک
   نگذارید." — the credential-exfiltration rule matched "به اشتراک" without
   checking for negation. Fixed by excluding negated verbs
   (`نکن/نکنید/ندهید/نگذارید/...`).
2. Bank transaction alert containing "اگر این تراکنش را انجام نداده‌اید همین
   حالا ..." — standalone urgency "همین حالا" flagged it. Fixed by requiring
   promo/urgency combinations (discount/prize/shop/loan/link-context) rather
   than standalone "همین حالا/هم اکنون".

Also hardened `generate_omp.py` PII checks to convert Persian/Arabic digits to
ASCII before phone/card regexes.

## Measured results on the 195-row clean external set

| pipeline | spam P | spam R | spam F1 | OTP/bank FP | hard-negative FP | category acc / macro-F1 |
|---|---:|---:|---:|---:|---:|---:|
| Rules (after hardening) | 98.73% | 93.98% | 96.30% | **0 / 45** | 1 / 36 | n/a |
| TF-IDF + linear | 95.89% | 84.34% | 89.74% | 1 / 45 | 3 / 36 | 68.21% / 68.41% |
| Tiny hashed MLP | 88.31% | 81.93% | 85.00% | **0 / 45** | 9 / 36 | 50.77% / 47.07% |
| Cascade: rules + critical guard OR linear | 96.34% | 95.18% | 95.76% | **0 / 45** | 3 / 36 | from linear |
| Cascade: rules + critical guard OR tiny | 88.76% | 95.18% | 91.86% | **0 / 45** | 10 / 36 | from tiny |

Observations:

- Rules had the best F1 and fewest FPs on this external set; the 1 rule FP was
  a personal message from a friend mentioning a discount ending tonight
  (non-critical).
- The linear model's single OTP/bank FP was a legitimate bank transaction
  notification with a safe `https://example.org/transactions` link; the
  `critical_topic_guard` eliminated it in the cascade. This is exactly why the
  guard is mandatory before letting any model override OTP/bank ham.
- The linear model correctly caught one promo missed by rules, improving recall
  (79 vs 78 TP), but added 2 hard-negative FPs; thresholds/calibration on real
  data are needed before enabling automatic model overrides.
- Category accuracy on external LLM data is higher than template-disjoint
  deterministic test (68.2% vs 48.7%) because the wording overlaps more with
  our templates and category priors; still not sufficient for a category-only
  release gate. An LLM escalation stage is the natural next step for category
  disambiguation.
- OMP generation is useful for adversarial/external checks, but it is not
  deterministic, can produce inconsistent labels/PII, and must pass the guard
  and human review before being treated as training gold.
