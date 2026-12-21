# EZcall Persian SMS classifier — local training & evaluation report

Generated: 2026-12-21T16:28:28.830360+00:00  
Hardware: NVIDIA GeForce RTX 3080 Laptop GPU (12.8 CUDA runtime/Torch 2.11.0+cu128), 8 GB VRAM laptop GPU.  
Environment: Python 3.12.3, transformers 5.18.0, unsloth 2026.12.14, peft 0.22.0, trl 1.20.0, bitsandbytes 0.51.0, scikit-learn 1.10.0, onnxruntime 1.32.0, sentence-transformers 6.3.0.

## 1. Dataset

Synthetic Persian SMS corpus (OMP/GLM-5.4-generated template families, deduplicated/validated; whole template & sender families held out) plus a handcrafted adversarial split (never in train/val/test). Labels: `spam` = `promo` + `phishing`; all other 7 categories are `ham`. Hard negatives are tricky legitimate messages (official promos/alerts/OTPs).

| Split | Rows | Ham | Spam | Spam % | Hard negatives | Template families |
|---|---:|---:|---:|---:|---:|---:|
| train | 3245 | 2242 | 1003 | 30.9% | 1108 | 560 |
| val | 411 | 272 | 139 | 33.8% | 112 | 70 |
| test | 405 | 263 | 142 | 35.1% | 105 | 70 |
| adversarial | 80 | 48 | 32 | 40.0% | 48 | 80 |

Category counts (train / val / test / adversarial):

| Category | train | val | test | adversarial |
|---|---:|---:|---:|---:|
| otp | 348 | 42 | 41 | 10 |
| bank | 454 | 60 | 58 | 14 |
| delivery | 291 | 34 | 35 | 6 |
| service | 347 | 42 | 42 | 4 |
| operator | 295 | 36 | 32 | 4 |
| government | 253 | 28 | 28 | 5 |
| personal | 254 | 30 | 27 | 5 |
| promo | 516 | 69 | 69 | 8 |
| phishing | 487 | 70 | 73 | 24 |

Dataset SHA-256: `train` 866b96ef6fffba0d…, `val` bf33a40f669fc85f…, `test` 8b900a40f6f6b645…, `adversarial` ab5a5baaf303366c…

Dataset QA: 4,200 rows were generated across 700 template/sender families, then reviewed in a second OMP-pass (`zai/glm-5.4:high`): 3,285 accepted, 218 relabeled, 569 repaired and kept, 128 dropped (4,072 kept); 56 reviewer relabels were reverted under the OTP/bank/service safety policy, and 11 fuzzy near-duplicates were removed during curation, yielding 4,061 curated rows + 80 adversarial rows. OMP usage across generation, QA and adversarial second opinion: 1,367 calls, 2,160,620 input tokens, 802,506 output tokens (OMP-reported cost $6.5936).

## 2. Main results (spam P/R/F1, critical OTP/bank false positives, category, latency)

Critical FP = true `ham` predicted `spam` on `otp` or `bank` rows (zero tolerance target). HardNeg FP = false positives among hard-negative ham rows. Latency is single-message wall time on this machine (GPU for neural models; CPU for rules/TF-IDF; mean ms; see latency table for p50/p95).

| Model | Split | Spam P | Spam R | Spam F1 | Acc | OTP FP | Bank FP | Crit FP | HardNeg FP/N | Cat Acc | Macro-F1 | Strict JSON | Lat mean ms |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Rules baseline (deterministic) | val | 0.907 | 0.770 | 0.833 | 0.895 | 0 | 0 | 0 | 11/112 | 0.803 | 0.804 | — | 3.20 |
| Rules baseline (deterministic) | test | 0.971 | 0.704 | 0.816 | 0.889 | 0 | 0 | 0 | 2/105 | 0.805 | 0.818 | — | 3.08 |
| Rules baseline (deterministic) | adversarial | 0.968 | 0.938 | 0.952 | 0.963 | 0 | 0 | 0 | 1/48 | 0.925 | 0.915 | — | 2.43 |
| TF-IDF word+char + LinearSVC | val | 0.992 | 0.856 | 0.919 | 0.949 | 0 | 0 | 0 | 1/112 | 0.966 | 0.968 | — | — |
| TF-IDF word+char + LinearSVC | test | 1.000 | 0.817 | 0.899 | 0.936 | 0 | 0 | 0 | 0/105 | 0.953 | 0.956 | — | 1.07 |
| TF-IDF word+char + LinearSVC | adversarial | 1.000 | 0.875 | 0.933 | 0.950 | 0 | 0 | 0 | 0/48 | 0.975 | 0.970 | — | 1.08 |
| Tiny hashed n-gram MLP (2.62M params) | val | 0.984 | 0.863 | 0.919 | 0.949 | 0 | 0 | 0 | 2/112 | 0.959 | 0.964 | — | — |
| Tiny hashed n-gram MLP (2.62M params) | test | 1.000 | 0.831 | 0.908 | 0.941 | 0 | 0 | 0 | 0/105 | 0.951 | 0.952 | — | 0.93 |
| Tiny hashed n-gram MLP (2.62M params) | adversarial | 1.000 | 0.906 | 0.951 | 0.963 | 0 | 0 | 0 | 0/48 | 1.000 | 1.000 | — | 0.84 |
| E5-small frozen + LogReg (F1-tuned threshold) | val | 0.856 | 0.942 | 0.897 | 0.927 | 5 | 10 | 15 | 20/112 | 0.929 | 0.930 | — | — |
| E5-small frozen + LogReg (F1-tuned threshold) | test | 0.949 | 0.915 | 0.932 | 0.953 | 0 | 3 | 3 | 6/105 | 0.931 | 0.934 | — | 6.05 |
| E5-small frozen + LogReg (F1-tuned threshold) | adversarial | 0.906 | 0.906 | 0.906 | 0.925 | 0 | 2 | 2 | 3/48 | 0.912 | 0.905 | — | 5.91 |
| E5-small frozen + LogReg (zero-critical-FP threshold) | test | 1.000 | 0.225 | 0.368 | 0.728 | 0 | 0 | 0 | 0/105 | 0.931 | 0.934 | — | — |
| E5-small frozen + LogReg (zero-critical-FP threshold) | adversarial | 1.000 | 0.188 | 0.316 | 0.675 | 0 | 0 | 0 | 0/48 | 0.912 | 0.905 | — | — |
| Qwen3.5-0.8B base zero-shot | test | 0.392 | 0.993 | 0.562 | 0.457 | 41 | 39 | 80 | 90/105 | 0.277 | 0.163 | 74.8% | 294.84 |
| Qwen3.5-0.8B base zero-shot | adversarial | 0.438 | 1.000 | 0.610 | 0.487 | 9 | 10 | 19 | 41/48 | 0.237 | 0.125 | 70.0% | 295.62 |
| Qwen3.5-0.8B QLoRA fine-tuned (Unsloth) | test | 0.986 | 0.958 | 0.971 | 0.980 | 0 | 0 | 0 | 2/105 | 0.965 | 0.967 | 100.0% | 340.85 |
| Qwen3.5-0.8B QLoRA fine-tuned (Unsloth) | adversarial | 1.000 | 0.969 | 0.984 | 0.988 | 0 | 0 | 0 | 0/48 | 0.988 | 0.980 | 100.0% | 442.69 |

Confusion matrices (binary and 9×9 category) are in `confusion_matrices.md`. Representative errors are in `sample_errors.md`.

### Validation-selected hyperparameters

- Rules: deterministic token/phrase cascade; 0 trainable parameters; selected/tuned only against validation false positives; critical guards for OTP/bank run before spam cues.
- TF-IDF + linear: word(1,2)+char_wb(2,5) TF-IDF, label `svc` C=1.0, threshold=0.522, category multinomial LogisticRegression C=5.0; selected on val (critical-FP-first, then F1).
- Tiny hashed MLP: 40,960-dim hashed char(2-5)+word(1-2) features, hidden 64, ReLU, 2,622,219 parameters, 25 epochs AdamW, val-tuned spam threshold=0.969; exported to ONNX fp32/int8.
- E5-small frozen embeddings (384-d, `query: ` prefix) + logistic regression: C=10.0; primary threshold=0.527 (val F1-optimal); conservative zero-critical-FP threshold=0.969 reported separately because frozen E5 alone confuses some official hard negatives.

### Latency, throughput and model size

| Model | Params / features | Artifact size | Latency | Notes |
|---|---|---|---|---|
| Rules baseline | 0 (handwritten) | script only (~44.8 KB) | mean 3.08 ms, p50 3.22, p95 4.47 | pure Python; CPU single-thread |
| TF-IDF + LinearSVC | 13346 word + 37895 char features | 3.65 MB joblib | mean 1.07 ms, p50 1.06, p95 1.22 | CPU single-thread, includes featurization |
| Tiny hashed MLP | 2,622,219 params; 40960 input dims | torch 10.49 MB; ONNX fp32 10.49 MB; ONNX int8 2.63 MB | PyTorch GPU mean 0.93 ms, p50 0.80, p95 1.46; ONNX CPU onnx_fp32: mean 0.65 ms, p50 0.63, p95 0.79; onnx_int8: mean 0.60 ms, p50 0.59, p95 0.72 | includes Python hashing feature extraction for ONNX timing |
| E5-small + LogReg | 117.65M encoder params (384-d) + linear heads | classifier 15,464 bytes (0.015 MB); encoder ~0.47 GB fp32 in HF cache | GPU mean 6.05 ms, p50 5.86, p95 8.11 (measured on 200/405 test rows); CPU mean 13.46 ms (20-row sample) | full-pipeline single-message; ONNX export not attempted for the E5 encoder |
| Qwen3.5-0.8B base zero-shot | 0.87B total (4-bit NF4 loaded) | base weights 1.75 GB bf16 (HF cache) | mean 294.84 ms, p50 279.95, p95 338.47; 117.95 output tok/s | GPU batch 1 greedy; peak alloc 1.064 GB |
| Qwen3.5-0.8B QLoRA fine-tuned | 21.6M trainable LoRA params (4-bit base) | adapter 106.6 MB; merged 1767.0 MB | mean 340.85 ms, p50 310.47, p95 545.38; 60.77 output tok/s | GPU batch 1 greedy; peak alloc 1.145 GB |

CPU/phone estimate: rules or the int8 ONNX tiny MLP are the only candidates suitable for an on-device hot path (single-digit ms on this laptop CPU; expect roughly 5–20 ms on a mid-range phone, needs device measurement). The 0.8B 4-bit LLM at ~0.3–0.4 s/message on a laptop RTX 3080 is not feasible as a per-SMS on-device gate; it is only viable as an optional server/offloaded verifier on ambiguous cases or offline tooling. No phone benchmark was run in this environment.

## 3. Critical-topic (OTP/bank) false-positive counts

| Model | Split | OTP FP | Bank FP | Total critical FP | FP by true category |
|---|---|---:|---:|---:|---|
| Rules baseline (deterministic) | val | 0 | 0 | 0 | {"personal": 3, "service": 8} |
| Rules baseline (deterministic) | test | 0 | 0 | 0 | {"delivery": 1, "government": 1, "service": 1} |
| Rules baseline (deterministic) | adversarial | 0 | 0 | 0 | {"personal": 1} |
| TF-IDF word+char + LinearSVC | val | 0 | 0 | 0 | {"service": 1} |
| TF-IDF word+char + LinearSVC | test | 0 | 0 | 0 | {} |
| TF-IDF word+char + LinearSVC | adversarial | 0 | 0 | 0 | {} |
| Tiny hashed n-gram MLP (2.62M params) | val | 0 | 0 | 0 | {"service": 2} |
| Tiny hashed n-gram MLP (2.62M params) | test | 0 | 0 | 0 | {} |
| Tiny hashed n-gram MLP (2.62M params) | adversarial | 0 | 0 | 0 | {} |
| E5-small frozen + LogReg (F1-tuned threshold) | val | 5 | 10 | 15 | {"bank": 10, "delivery": 1, "operator": 1, "otp": 5, "service": 5} |
| E5-small frozen + LogReg (F1-tuned threshold) | test | 0 | 3 | 3 | {"bank": 3, "delivery": 1, "operator": 1, "service": 2} |
| E5-small frozen + LogReg (F1-tuned threshold) | adversarial | 0 | 2 | 2 | {"bank": 2, "government": 1} |
| E5-small frozen + LogReg (zero-critical-FP threshold) | test | 0 | 0 | 0 | {} |
| E5-small frozen + LogReg (zero-critical-FP threshold) | adversarial | 0 | 0 | 0 | {} |
| Qwen3.5-0.8B base zero-shot | test | 41 | 39 | 80 | {"bank": 39, "delivery": 35, "government": 20, "operator": 31, "otp": 41, "personal": 27, "service": 26} |
| Qwen3.5-0.8B base zero-shot | adversarial | 9 | 10 | 19 | {"bank": 10, "delivery": 6, "government": 4, "operator": 3, "otp": 9, "personal": 5, "service": 4} |
| Qwen3.5-0.8B QLoRA fine-tuned (Unsloth) | test | 0 | 0 | 0 | {"government": 1, "service": 1} |
| Qwen3.5-0.8B QLoRA fine-tuned (Unsloth) | adversarial | 0 | 0 | 0 | {} |

## 4. Qwen3.5-0.8B zero-shot vs QLoRA fine-tuned

- Base: `Qwen/Qwen3.5-0.8B`; local HF cache (`hf_cache`), public download, Apache-2.0. Loaded with Unsloth 2026.12.14 + transformers 5.18.0 in 4-bit.
- Prompt: fixed system instruction (schema + 24 canonical bank codes) + `SMS:\n<text>` user turn; identical prompt for base and fine-tuned evaluation; greedy decoding, max_new_tokens=64.
- Training: 3245 train rows, 3.0 epochs, lr 0.0002, bs 8 × accum 2, LoRA r=32, alpha=64, target modules include linear-attention projections, response-only loss=True.
- Train time: 547.31 s; steps: 609; final train loss: 0.0193; peak GPU allocated/reserved: 4.395 / 4.528 GB.
- Training loss logged at steps: 10:0.2840, 20:0.0930, 30:0.0678, 40:0.0543, 50:0.0673, 60:0.0514 … 580:0.0012, 590:0.0016, 600:0.0015
- Adapter saved at `models/qwen35-0.8b-lora` (106.6 MB); merged 16-bit model saved: True (1767.0 MB). Not committed.

| Split | Model | Spam F1 | Spam P | Spam R | Crit FP | Cat Acc | Macro-F1 | Strict JSON valid | Mean output tokens |
|---|---|---:|---:|---:|---:|---:|---:|---:|---:|
| test | base zero-shot | 0.562 | 0.392 | 0.993 | 80 | 0.277 | 0.163 | 74.8% | 35.0 |
| adversarial | base zero-shot | 0.610 | 0.438 | 1.000 | 19 | 0.237 | 0.125 | 70.0% | 35.4 |
| test | QLoRA fine-tuned | 0.971 | 0.986 | 0.958 | 0 | 0.965 | 0.967 | 100.0% | 20.8 |
| adversarial | QLoRA fine-tuned | 0.984 | 1.000 | 0.969 | 0 | 0.988 | 0.980 | 100.0% | 22.0 |
- Informal exploratory prompt-sensitivity probe (36 stratified validation rows, not test; raw predictions are not part of the saved result artifacts, so treat as unreproduced directional evidence): same long system prompt F1=0.40 / critical FP 7; concise zero-shot F1=0.60 / critical FP 2 / strict JSON 53%; concise few-shot F1=0.43 / critical FP 6 / JSON 94%; long+few-shot F1=0.45 / critical FP 6 / JSON 100%. All variants in this probe were weak and over-flagged legitimate messages, consistent with the saved base-model test results.

- Base test: strict JSON valid 303/405 (74.8%), schema valid 74.8%, truncated 0, bank accuracy on known 48.6%, amount exact on known 47.8%.

- Base adversarial: strict JSON valid 56/80 (70.0%), schema valid 70.0%, truncated 0, bank accuracy on known 53.8%, amount exact on known 37.8%.

- Fine-tuned test: strict JSON valid 405/405 (100.0%), schema valid 100.0%, truncated 0, bank accuracy on known 96.0%, amount exact on known 97.8%.

- Fine-tuned adversarial: strict JSON valid 80/80 (100.0%), schema valid 100.0%, truncated 0, bank accuracy on known 100.0%, amount exact on known 100.0%.

## 5. Failures, anomalies and limitations

- **Synthetic data only**: all rows are generated Persian SMS; real EZcall traffic will differ in dialect, typos, transliteration, spam evasion and class balance. Numbers here are not production estimates.
- **Hard-negative ambiguity**: official bank/operator/service promotions and legitimate alerts overlap with spam promo/phishing lexically. Even strong linear/MLP models have small residual category errors; category macro-F1 is lower than binary F1.
- **OTP/bank zero-tolerance**: rules, tuned TF-IDF/LinearSVC, tiny hashed MLP and the fine-tuned Qwen3.5-0.8B QLoRA reach 0 OTP/bank false positives on test and adversarial in these runs. Base Qwen3.5-0.8B zero-shot emits many critical false positives (80 test / 19 adversarial), and frozen E5-small + linear head incurs 3 bank FP on test / 2 bank FP on adversarial at its F1-tuned threshold (0 critical FP only after a threshold that collapses recall). Those configurations must not be used standalone without the deterministic guard.
- **Adversarial split is tiny (80 rows)**: 24 phishing + 8 promo + 48 hard-negative ham; one or two errors swing metrics by several points. It is handcrafted and not drawn from the generation distribution.
- **Template leakage avoided by family-level split**, but generated variants within a family are still correlated; held-out templates reduce but do not eliminate style correlation.
- **LLM inference**: zero-shot base prompt is simple; base model can ramble and emit invalid/extra text (truncated at 64 tokens), which is reported transparently via strict JSON validity. Fine-tuning mostly fixes JSON format. 4-bit NF4 quantization introduces small numerical variation vs bf16; merged model was saved but primary fine-tuned metrics are for base 4-bit + LoRA adapter.
- **No phone benchmark / no ONNX export for E5 or Qwen**: CPU/phone latency estimates are extrapolations; on-device Android/iOS latency and memory must be measured separately in the app.
- **Bank/amount extraction** is evaluated only on rows with known gold bank/amount; category and label metrics are primary. Amount currency (IRT/IRR) is intentionally omitted from the 4-key LLM schema to keep outputs short.

## 6. Recommendation for EZcall cascade

1. **Layer 0 (hot path, <1 ms):** Unicode normalization (Persian/Arabic digits, ZWNJ, Arabic kaf/yeh, hamza variants), trusted-sender allowlist, and deterministic OTP/bank critical guards. Keep OTP/bank messages out of the spam decision unless strong explicit credential-harvesting evidence is present.
2. **Layer 1 (hot path, ~1 ms):** TF-IDF word+char + linear model (small ~3–4 MB artifact if vectorizer + coefficients serialized; our joblib includes sklearn overhead) or the tiny hashed MLP (2.62M params; 2.6 MB int8 ONNX) selected by critical-FP-first validation. The small ONNX int8 model is the best on-device footprint candidate; the TF-IDF linear artifact is an easy server/sidecar baseline.
3. **Layer 2 (ambiguity only, optional):** For borderline scores/rare categories, use a compact embedding model or the fine-tuned Qwen3.5-0.8B QLoRA verifier on server/offloaded GPU. Never route every SMS through the 0.8B LLM on a phone.
4. **Zero-tolerance policy:** Use deterministic critical-topic guard overrides and quarantine (never delete); log every OTP/bank false positive in evaluation and require zero on held-out/adversarial sets before release. Prefer precision-first threshold for the on-device classifier with the rules guard.

## 7. Reproducibility

- Scripts (local, not committed to EZcall repo): `scripts/ml_eval_utils.py`, `scripts/ml_rules_baseline.py`, `scripts/ml_train_tfidf.py`, `scripts/ml_train_tiny_embed.py`, `scripts/ml_qwen_common.py`, `scripts/ml_train_qwen.py`, `scripts/ml_eval_qwen.py`, `scripts/ml_build_results.py`.
- Re-run sequence in `/home/sixpath/Codes/ezcall-ml-work` with `./venv/bin/python`: rules -> tfidf -> tiny/e5 -> train Qwen -> eval Qwen base/adapter -> build results.
- Local venv packages: torch 2.11.0+cu128, transformers 5.18.0, unsloth 2026.12.14, peft 0.22.0, trl 1.20.0, bitsandbytes 0.51.0, datasets 4.8.5, sentence-transformers 6.3.0, onnxruntime 1.32.0, scikit-learn 1.10.0.
- Models and artifacts live under `/home/sixpath/Codes/ezcall-ml-work/models/` and Hugging Face cache under `/home/sixpath/Codes/ezcall-ml-work/hf_cache/`; not committed. Only `results/` is intended for the results-only PR.