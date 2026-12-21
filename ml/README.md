# EZcall Persian SMS classification / small-model research pipeline

First-wave reproducible research under `ml/` for Persian SMS spam detection and
category classification (OTP, bank/transaction, promo/ad, delivery, service,
operator, government, personal, phishing), with explicit **zero-tolerance
safety care for OTP and bank false positives**. Everything is synthetic or
LLM-generated synthetic; nothing here is wired into the Android/iOS apps or
call services.

## Current model landscape (December 2026 snapshot)

Verify exact Hugging Face repository ids/revisions and license files before
downloading any weights.

| model | params | license | Persian / language notes | first-wave role |
|---|---:|---|---|---|
| **Qwen3.5-0.8B** | 0.8B | Apache-2.0 | smallest Qwen3.5 candidate; verify Persian benchmark | **recommended optional cascade escalation** (on-device/server), prompt first then QLoRA |
| Qwen3.5-2B | 2B | Apache-2.0 | stronger reasoning, higher memory/latency | server / high-end-device escalation reference |
| Liquid LFM2.5-350M | 350M | **LFM license** | **Persian is not in the official supported-language list** | research-only; legal/license + Persian quality gate before considering |
| Liquid LFM2.5-1.2B | 1.2B | **LFM license** | same license/language caveat | research-only comparison |
| Nanbeige4.3-3B | 3B | Apache-2.0 | English/Chinese-focused base model; Persian transfer unproven | research comparison only |
| Qwen4 smallest 35B-A3B | 35B total / A3B active | check terms | far too large for on-device first wave | server/teacher only; out of scope for on-device first wave |

**Recommendation: cascade, not a single model.**

1. **Normalise + deterministic rules first** (digits, Arabic yeh/kaf, ZWNJ,
   allowlisted vs suspicious links, credential exfiltration, strong
   promo/urgency combinations, fake bank/support, pay-to-card smishing).
2. **Critical OTP/bank safeguard**: when rules return ham and the text matches
   `critical_topic_guard` (legitimate OTP/code notification or bank
   transaction/balance alert structure without suspicious link or credential
   request), a model is **not allowed to flip the verdict to spam** without
   rule confirmation or LLM/human escalation.
3. **Tiny local classifier/embedding** for fast, cheap scoring on ambiguous
   non-critical messages: TF-IDF linear (~74 KB, 30k params) or hashed-MLP
   embedding (~1.05M params, ~3.9 MB fp32 compressed / ~1.05 MB int8), exported
   via ONNX Runtime Mobile/TFLite.
4. **Optional Qwen3.5-0.8B escalation** (JSON-schema constrained, timeout and
   token budget) for genuinely ambiguous messages/category disambiguation;
   Qwen3.5-2B on server. LFM2.5/Nanbeige only after license + Persian eval;
   Qwen4 35B-A3B is server-only/too big on-device.

Why rules stay first: on deterministic held-out test and adversarial probes
rules had 0 OTP/bank FPs and 100% spam F1, while the small models alone were
much weaker on strictly template-disjoint category data (48.7% / 28.5%) and
needed the critical-topic safeguard on external LLM-generated data. Details in
`results/baseline_report.md`, `results/tiny_classifier_report.md`,
`results/omp_external_report.md`, and `results/deployment_report.md`.

## Layout

```text
ml/
├── .gitignore                     # ignores data/generated/, models/, venvs, exports
├── README.md
├── fixtures/
│   └── sample_sms.jsonl           # 140-row committed review fixture (deterministic)
├── scripts/
│   ├── common.py                  # normalisation, feature extraction, rules, critical guard, JSONL/schema
│   ├── adversarial_probes.py      # 22 handcrafted probes (never trained on)
│   ├── generate_synthetic.py      # deterministic Persian SMS corpus generator (stdlib only)
│   ├── generate_omp.py            # OMP CLI (GLM 5.4) batch generator + validation/retries/concurrency
│   ├── metrics.py                 # spam/category metrics + safety counters
│   ├── train_tfidf_linear.py      # rules baseline + NumPy TF-IDF logistic/softmax
│   ├── train_tiny_classifier.py   # hashed embedding bag MLP (NumPy fallback; optional PyTorch path)
│   └── evaluate_onnx.py           # deployment size/latency estimates + ONNX/TFLite notes
├── configs/
│   ├── benchmark_plan.md          # cascade, benchmark protocol, gates, recipes
│   ├── qlora_qwen35_08b.json / qlora_qwen35_2b.json
│   ├── qlora_lfm25_350m.json / qlora_lfm25_1.2b.json
│   ├── qlora_nanbeige43_3b.json
│   └── train_qlora.py             # optional QLoRA/LoRA trainer (deps not installed here; not run)
├── results/
│   ├── baseline_report.md         # rules + TF-IDF linear metrics (actual run)
│   ├── tiny_classifier_report.md  # tiny hashed MLP metrics (actual run)
│   ├── omp_external_report.md     # capped GLM 5.4 generation stats + external eval
│   └── deployment_report.md       # artifact sizes + ONNX/TFLite export notes/estimates
└── tests/
    └── test_generator.py          # stdlib unittest suite
```

Generated corpora (`ml/data/generated/`) and model artifacts (`ml/models/`) are
gitignored; do not commit large datasets, weights, or venvs.

## Dataset schema, generator and fixture

Each JSONL row:

```json
{"id":"syn-fixture-000021","text":"بانک پارسیان: موجودی حساب 9012 برابر 3,100,000 ریال است. ...",
 "label":"ham","category":"bank","bank":"بانک پارسیان","amount":3500000,
 "template_id":"bank_balance","split":"train","hard_negative":false,
 "source":"synthetic","meta":{"digits":"ascii","zwnj_removed":false,"typo":false,"arabic_chars":false}}
```

- `label`: `ham` | `spam`; `category`: `otp`, `bank`, `promo`, `delivery`,
  `service`, `operator`, `government`, `personal`, `phishing`.
- `bank` / `amount`: filled where applicable (`null` otherwise); phone/card
  placeholders are masked not real; links use reserved `.invalid` (suspicious)
  or `example.org` (benign); no real people or numbers.
- 70 handcrafted templates covering bank transactions/balances/transfers/card
  purchases/fee/credit/points hard negatives, bank/service OTP + activation,
  promo spam (discounts, prizes, loans, followers, gambling, courses, real
  estate), phishing/smishing (fake bank block, OTP forwarding, customs,
  subsidy, court, tax refund, fake operator package), delivery ham+spam,
  operator/service/government/personal ham with promo-looking hard negatives.
- Surface variants: Persian (`۰۱۲۳`), Arabic-Indic (`٠١٢٣`) and ASCII digits
  (exactly 1/3 each in the 3000 corpus), ZWNJ removal (~30%), Arabic yeh/kaf
  (~12%), repeated-letter spam typos (~25% of spam). Normalisation maps
  ZWNJ/Arabic chars/digits consistently.
- **Template-disjoint split**: deterministic assignment guarantees 49 train /
  7 val / 14 test templates; every `(category,label)` group has train+test
  coverage; hard negatives appear in test; no template id leaks across splits.
- `fixtures/sample_sms.jsonl`: 140 reviewable rows generated with
  `--profile fixture --n 140 --seed 20261221` (tests regenerate and compare
  exactly).

## Dataset governance and licensing

- **No real PII in this repo.** Synthetic and OMP-generated rows are fictional;
  phone/card placeholders masked; links reserved examples. `generate_omp.py`
  rejects full 09xxxxxxxxx phones / 16-digit cards after digit normalisation
  (Persian/Arabic digits included), non-example URLs, duplicate texts and
  inconsistent label/category pairs.
- **Generated LLM data is not gold.** OMP/GLM 5.4 output is non-deterministic,
  can contain inconsistent labels or unmasked PII (one row in our run had a
  full Persian-digit phone and was dropped post-filter). Keep it gitignored,
  review/guard before any training use, and record the model/provider/terms.
- **Real SMS later**: collect only with explicit user/enterprise consent or
  legal basis; de-identify phones/cards/OTPs/amounts/names; store locally with
  access control and retention limits; never commit raw SMS; split by
  template/sender/thread/time to avoid leakage; keep provenance/license logs
  and a dataset card. Do not train on private data without review.
- **Model licenses**: Qwen3.5-0.8B/2B and Nanbeige4.3-3B Apache-2.0; Liquid
  LFM2.5 uses the LFM license (review terms; Persian not in official supported
  list) — do not ship without legal + Persian benchmark; Qwen4 35B-A3B server
  only for this wave; verify all repo ids/revisions before download.
- **Secrets**: OMP auth is read from OMP's own store; scripts never print keys
  or tokens. Inspect `omp` config/help/models only; do not commit credentials.
- `.gitignore` excludes `data/generated/`, `models/`, `artifacts/`, venvs,
  `__pycache__`, and model exports (`.onnx`, `.tflite`, `.pt`, `.npz`, ...).
  Tracked `results/*.md` contain only aggregate metrics.

## Commands

Environment: Python 3.12.3 + NumPy 2.5.4 only (no scikit-learn, torch, onnx,
transformers, datasets, pandas). No network installs were needed/used.

```bash
cd ml

# Regenerate committed fixture (already tracked) - deterministic
python3 scripts/generate_synthetic.py \
  --out fixtures/sample_sms.jsonl --profile fixture --n 140 --seed 20261221

# Generate full deterministic corpus (ignored)
python3 scripts/generate_synthetic.py \
  --out data/generated/synthetic_corpus.jsonl --profile full --n 3000 --seed 42

# Unit tests (stdlib unittest)
python3 -m unittest tests/test_generator.py -v

# Rules + TF-IDF linear baseline; writes results/baseline_report.md + models/
python3 scripts/train_tfidf_linear.py --n 3000 --seed 42
# or from a generated file:
python3 scripts/train_tfidf_linear.py --data data/generated/synthetic_corpus.jsonl

# Tiny hashed-embedding classifier; auto-selects torch if installed, else NumPy fallback
python3 scripts/train_tiny_classifier.py --n 3000 --buckets 32768 --dim 32 --hidden 32 --epochs 25 --max-feats 160
# optional torch path when torch exists: --backend torch --buckets 131072 --dim 32

# Deployment size/latency estimates + ONNX/TFLite recipes (export if onnx installed)
python3 scripts/evaluate_onnx.py

# OMP CLI generation (non-interactive) - dry run then capped run
python3 scripts/generate_omp.py --dry-run
python3 scripts/generate_omp.py --total 200 --batch-size 5 --concurrency 6 \
  --model zai/glm-5.4 --thinking low --timeout 90 --max-time 75 --retries 1 \
  --out data/generated/omp_glm54_sms.jsonl
```

`generate_omp.py` details: inspected OMP v19.4.9 help/models (without printing
secrets); available GLM 5.4 ids include `zai/glm-5.4`, `global.zai.glm-5.4`,
`us.zai.glm-5.4`; default config is `zai/glm-5.4:high`. The wrapper calls
`omp -p --model <name> --mode json --no-tools --no-session --no-context-files
--no-skills --no-lsp --thinking low --max-time N`, parses JSON events for the
final assistant text + usage, validates/retries/de-duplicates concurrently,
caps at 500 samples, and fails gracefully with a safe summary if OMP/auth is
unavailable. `--dry-run` shows planned jobs. Large 20-sample batches timed out
in our run; 5-sample batches with `--thinking low` were reliable (see
`results/omp_external_report.md`).

LLM/QLoRA recipes: see `configs/benchmark_plan.md` and `configs/*.json`;
`configs/train_qlora.py --config configs/qlora_qwen35_08b.json` is ready for a
GPU environment with `torch/transformers/peft/datasets/bitsandbytes` (not run
here).

## Measured results (actual runs in this environment)

Environment: Linux, 16 CPU, 31 GiB RAM, RTX 3080 Laptop 8 GiB (driver
595.104.02) present, **but** no CUDA PyTorch/torch, scikit-learn, ONNX,
transformers, or datasets installed; only NumPy 2.5.4. GPU was not usable;
no model weights downloaded. Python 3.12.3.

### A. Deterministic synthetic, template-disjoint held-out test (600 rows) + adversarial probes (22 rows)

| pipeline | test spam P / R / F1 | test OTP/bank FP | test hard-neg FP | probe spam F1 | probe OTP/bank FP | category acc / macro-F1 |
|---|---|---:|---:|---:|---:|---:|
| Rules baseline | 100.00% / 100.00% / 100.00% | **0 / 127** | 0 / 85 | 100.00% | **0 / 11** | n/a |
| TF-IDF + logistic | 100.00% / 75.00% / 85.71% | **0 / 127** | 0 / 85 | 66.67% | **0 / 11** | 48.67% / 42.51% |
| Tiny hashed MLP | 100.00% / 75.00% / 85.71% | **0 / 127** | 0 / 85 | 66.67% | **0 / 11** | 28.50% / 24.07% |
| Cascade (rules + guard OR linear) | 100.00% / 100.00% / 100.00% | **0 / 127** | 0 / 85 | 100.00% | **0 / 11** | from linear |

- Rules confusion matrix (test): TP=172, FN=0, FP=0, TN=428. Linear: TP=129,
  FN=43, FP=0, TN=428 (missed one unseen promo template; rules caught it).
- Rules latency ~0.045 ms/msg; TF-IDF linear compact artifact **73,714 bytes**
  (30,180 params; naive int8 estimate ~148,206 bytes incl. vocab), ~0.34 ms
  Python mean (p95 ~0.51 ms); tiny model **1,049,962 params**, artifact
  **3,893,799 bytes** (compressed fp32; int8 ~1.05 MB), ~0.15 ms Python mean
  (3,000-row run took 2.9 s on CPU). Single-message Python latency is not an
  on-device benchmark; see `results/deployment_report.md`.
- Category accuracy is low because splits are strictly template-disjoint (test
  templates unseen); rules + linear/tiny are not sufficient for category-only
  release. Real data + LLM escalation is the planned next step.

### B. OMP / GLM 5.4 external generated set (non-deterministic, 195 clean rows)

First attempt (12x20 batches, default thinking, max-time 80) failed with
`exit_1` on all calls and zero samples; fixed by batch 5 + `--thinking low`.
Successful run: requested 200, 196 accepted in 77.8 s, 40/40 jobs returned
data; usage reported: **127,980 input + 18,108 output = 146,088 tokens,
$0.2588472**. Rejected 3 invalid JSON, 4 inconsistent label/category; PII
post-filter dropped 1 unmasked Persian-digit phone → **195 clean** (ham 112 /
spam 83; hard_negative 36; 9 categories). The first OMP check also exposed 2
rule FPs (negated "به اشتراک نگذارید" and bank alert standalone "همین حالا")
which were fixed before the final external score below.

| pipeline (external clean 195) | spam P / R / F1 | OTP/bank FP | hard-neg FP | category acc / macro-F1 |
|---|---|---:|---:|---:|
| Rules (after hardening) | 98.73% / 93.98% / 96.30% | **0 / 45** | 1 / 36 | n/a |
| TF-IDF + linear | 95.89% / 84.34% / 89.74% | 1 / 45 | 3 / 36 | 68.21% / 68.41% |
| Tiny hashed MLP | 88.31% / 81.93% / 85.00% | **0 / 45** | 9 / 36 | 50.77% / 47.07% |
| Cascade rules + guard OR linear | 96.34% / 95.18% / 95.76% | **0 / 45** | 3 / 36 | from linear |
| Cascade rules + guard OR tiny | 88.76% / 95.18% / 91.86% | **0 / 45** | 10 / 36 | from tiny |

The linear model's single OTP/bank FP was a legitimate safe-link bank
transaction alert; `critical_topic_guard` removes it. The linear model caught 1
promo missed by rules but added hard-negative FPs; rules remained the best F1
on external data. Full details: `results/omp_external_report.md`.

## Environment limitations / not run

- PyTorch absent → `train_tiny_classifier.py` ran the pure-NumPy hashed
  embedding fallback; the optional PyTorch `EmbeddingBag` path in the script is
  present but **unverified**. CUDA/RTX 3080 was not usable without torch.
- scikit-learn absent → TF-IDF + logistic/softmax implemented in NumPy.
- ONNX/onnxruntime/TensorFlow/TFLite absent → `evaluate_onnx.py` wrote measured
  artifact sizes and conversion recipes/estimates; no ONNX/TFLite file was
  exported and no on-device latency was measured.
- No Qwen3.5 / LFM2.5 / Nanbeige/Qwen4 weights downloaded or fine-tuned; QLoRA
  configs/script are provided but not executed. No multi-GB downloads or full
  QLoRA training attempted.
- OMP GLM 5.4 generation worked non-interactively with stored auth and usage
  visible; generated data is non-deterministic and ignored; deterministic
  synthetic corpus remains the primary reproducible dataset.
- Real Persian SMS data was not collected; all safety claims are on synthetic +
  adversarial probes + one OMP-generated set. Treat category scores and model
  thresholds as preliminary.
- The model landscape table follows the provider brief; validate exact model
  ids/licenses and Persian quality before adoption.

## Suggested next steps

1. Add a consented, de-identified real holdout and rerun rules/baselines.
2. Prompt-only Qwen3.5-0.8B/2B JSON evaluation on ambiguous non-critical
   messages; only then consider QLoRA (configs ready).
3. Calibrate tiny/linear thresholds on validation and review every hard-negative
   FP; keep the OTP/bank critical guard and 0-FP release gate.
4. Measure ONNX Runtime Mobile/TFLite size/latency on low/mid/high devices.
