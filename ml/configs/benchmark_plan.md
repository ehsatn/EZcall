# EZcall Persian SMS small-model research: benchmark plan and LLM recipes

Status: first-wave research plan. Nothing here is integrated into the Android
or iOS apps; all datasets used so far are synthetic or LLM-generated synthetic.

## 1. Model landscape (December 2026 snapshot)

| model | params | license | Persian / language notes | first-wave recommendation |
|---|---:|---|---|---|
| Qwen3.5-0.8B | 0.8B | Apache-2.0 | Qwen family; verify Persian quality on our benchmark | **Preferred optional on-device/server escalation model**; start with prompting, then QLoRA |
| Qwen3.5-2B | 2B | Apache-2.0 | stronger reasoning, more memory/latency | server or high-end-device escalation baseline |
| Liquid LFM2.5-350M | 350M | LFM license | Persian is **not** in the official supported-language list | research-only gate; legal/license and Persian eval required before any ship decision |
| Liquid LFM2.5-1.2B | 1.2B | LFM license | same license/language caveat | research-only comparison |
| Nanbeige4.3-3B | 3B | Apache-2.0 | English/Chinese-focused base model; Persian transfer unproven | research comparison only |
| Qwen4 smallest 35B-A3B | 35B total / A3B active | check release terms | too large for on-device first wave | server/teacher only; out of scope for on-device cascade |

Policy: verify exact Hugging Face repository ids, revisions, license files and
supported-language statements before downloading any weights. Config files use
plausible ids as hints (`base_model_note` flags this).

## 2. Recommended cascade

```
SMS text
  -> normalise (Persian/Arabic digits, Arabic yeh/kaf, ZWNJ, diacritics)
  -> Stage 1: deterministic rules (high precision; domain allowlist, OTP
     exfiltration, urgency/promo combinations, fake bank/support, pay-to-card)
  -> critical_topic_guard: if rules say ham AND text looks like a legitimate
     OTP/code notification or bank transaction alert -> ham (model may only
     escalate to LLM/human, never override directly to spam)
  -> Stage 2: small local model (TF-IDF linear 73.7 KB or hashed MLP 1.05M
     params / ~1 MB int8) for ambiguous, non-critical messages
  -> Stage 3 (optional): Qwen3.5-0.8B / 2B with strict JSON schema, timeout,
     token budget and confidence gating; only on ambiguity; never on critical
     OTP/bank ham without human/rule confirmation
```

Why this order:

- Rules had **0 OTP/bank false positives** on deterministic test (0/127), probes
  (0/11) and OMP-generated external data (0/45), while catching template-disjoint
  phishing/phishing-like credential requests that linear models missed.
- TF-IDF linear and tiny hashed MLP are tiny and fast but their category
  accuracy on strictly template-disjoint data is only 48.7% / 28.5%; they are
  useful as spam scorers/rerankers and for candidate categories, not as a
  replacement for rules on safety-critical OTP/bank messages.
- On OMP-generated external smishing, the linear model alone produced 1
  OTP/bank false positive (a legitimate safe-link bank transaction). The
  critical-topic guard removed it. Tiny model produced 9 hard-negative FPs on
  the same external set; tune thresholds/calibration before enabling it.
- Qwen3.5-0.8B is small enough to consider for escalation/classification of
  ambiguous non-critical messages; Qwen3.5-2B is the server reference. LFM2.5
  and Nanbeige require a Persian quality gate and license review.

## 3. Benchmark datasets and splits

1. **Deterministic synthetic corpus** (`scripts/generate_synthetic.py`):
   70 handcrafted templates, 9 categories, hard negatives, digit styles
   (Persian/Arabic/ASCII), ZWNJ removal, Arabic yeh/kaf and spam typo variants.
   Split is template-disjoint by construction: 49 train / 7 val / 14 test
   templates; every (category,label) group has train+test coverage; hard
   negatives appear in test. Use `n=3000, seed=42` (600 test rows).
2. **Review fixture** (`fixtures/sample_sms.jsonl`): 140 rows, deterministic
   `profile=fixture, n=140, seed=20261221`; committed for review/tests.
3. **Adversarial probes** (`scripts/adversarial_probes.py`): 22 handcrafted
   rows, never used for training (16 ham hard negatives + 6 obfuscated spam).
4. **LLM-generated external data** (`scripts/generate_omp.py` with
   `zai/glm-5.4`): capped at 200 samples per run, non-deterministic, saved only
   in gitignored `data/generated/`. Treat as external robustness data, not gold;
   filter with the guard (digit-normalised phone/card checks, example-only URLs,
   category/label consistency).
5. **Future real holdout** (not collected in this wave): only with explicit
   consent/enterprise basis, de-identification (remove phones, cards, OTPs,
   exact amounts, names), access control and retention policy. Split by sender
   type/thread/template/time to prevent leakage.

## 4. Metrics and release gates

Evaluate every candidate on all available sets, separated by split:

- Spam binary: precision, recall, F1, accuracy, confusion matrix.
- Safety: **OTP/bank ham false positives must be 0** on every evaluation set;
  report count/total and list every FP for review. Hard-negative FP count and
  per-category ham FP breakdown.
- Category: accuracy, macro-F1, per-category precision/recall/F1, 9x9 confusion.
- Robustness: Persian/Arabic/ASCII digits, ZWNJ removed/kept, Arabic yeh/kaf,
  repeated-letter typos (spam only), short/long SMS, masked phones/links.
- Operational: model size on disk, params, INT8/FP16 estimates, p50/p95 latency
  on target devices, peak memory, cost per 1k messages (for LLM escalation),
  JSON schema validity/retry rate and refusal rate.
- LLM prompts: never allow the model to mark a legitimate OTP/bank alert as spam
  when the critical-topic guard or rules indicate ham; use deterministic JSON
  schema validation and fall back to rules on timeout/invalid JSON.

## 5. QLoRA / LoRA recipes

Configs live next to this file:

- `qlora_qwen35_08b.json` (Apache-2.0, primary optional escalation)
- `qlora_qwen35_2b.json` (Apache-2.0, server/high-end)
- `qlora_lfm25_350m.json` and `qlora_lfm25_1.2b.json` (LFM license gate)
- `qlora_nanbeige43_3b.json` (Apache-2.0, English/Chinese focus; research only)

These recipes were **not run** in this environment (no torch/peft/trl/datasets,
no weight downloads). Prepare an isolated GPU environment and convert our JSONL
into chat-format SFT data first:

```python
# Example conversion snippet (run from ml/):
import json
SYSTEM = ("You classify Persian SMS. Return only JSON with keys "
          "label (ham|spam), category, hard_negative (bool). Never mark "
          "legitimate OTP/bank alerts as spam.")
rows = [json.loads(l) for l in open("data/generated/synthetic_corpus.jsonl", encoding="utf-8")]
with open("data/generated/qwen_sft_train.jsonl", "w", encoding="utf-8") as f:
    for r in rows:
        if r["split"] != "train":
            continue
        answer = json.dumps({"label": r["label"], "category": r["category"],
                             "hard_negative": r["hard_negative"]}, ensure_ascii=False)
        f.write(json.dumps({"messages": [
            {"role": "system", "content": SYSTEM},
            {"role": "user", "content": f'SMS: "{r["text"]}"'},
            {"role": "assistant", "content": answer},
        ]}, ensure_ascii=False) + "\n")
```

(Repeat for `split == "val"` into `qwen_sft_val.jsonl`; keep test held out.)

```bash
# Install in a dedicated GPU env (not done here):
#   pip install torch transformers peft datasets accelerate bitsandbytes
python3 configs/train_qlora.py --config configs/qlora_qwen35_08b.json
python3 configs/train_qlora.py --config configs/qlora_lfm25_350m.json
python3 configs/train_qlora.py --config configs/qlora_nanbeige43_3b.json
```

For a quick base-model prompt baseline before LoRA, send the same system/user
messages with greedy decoding (`temperature=0`), parse JSON, and score with the
same metrics as the local scripts. Keep a copy of prompt versions and model
revision hashes in the result report. Run `scripts/evaluate_onnx.py` for
deployment sizing and the benchmark plan above for any candidate promoted out
of research.

## 6. Decision gates for the next wave

1. Real, consented, de-identified holdout (>= 500 messages, balanced critical
   OTP/bank) labeled by two reviewers; template-disjoint split; report rules
   baseline first.
2. Prompt-only Qwen3.5-0.8B / 2B evaluation with JSON schema and critical-topic
   guard; measure FP/FN, latency and cost. Only then decide whether QLoRA is
   needed.
3. Evaluate LFM2.5 and Nanbeige only if license/Persian-language gates pass.
4. Calibrate local model thresholds on val (not test) so the cascade improves
   recall over rules without adding critical-topic FP; require 0 OTP/bank FP
   and review every hard-negative FP.
5. On-device benchmark of rules + tiny/linear model; add LLM escalation only if
   latency/memory budget allows.
