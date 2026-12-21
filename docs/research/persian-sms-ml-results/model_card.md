# Model card — Qwen3.5-0.8B QLoRA for EZcall Persian SMS classification

## Model details
- **Base model:** `Qwen/Qwen3.5-0.8B` (official public instruct/chat checkpoint on Hugging Face; Apache-2.0 license, per model repo card).
- **Architecture:** Qwen3.5 hybrid text model (Gated DeltaNet linear-attention layers interleaved with full-attention layers; 24 decoder layers; hidden size 1024; vocab 248,320) with an unused vision tower in the upstream checkpoint. Nominal size 0.8B parameters (safetensors index total 873.4M including the vision tower; Unsloth reports 874.6M total / 21.6M LoRA-trainable; `torch.parameters()` reports `625,823,808` due to tied/shared wrapper accounting).
- **Fine-tuning method:** QLoRA via Unsloth `FastLanguageModel` (4-bit NF4 base, LoRA rank 32, alpha 64, dropout 0.0, `adamw_8bit`), response-only loss.
- **Target modules:** attention/MLP plus Qwen3.5 linear-attention projections (`in_proj_qkv`, `in_proj_z`, `in_proj_b`, `in_proj_a`, `out_proj`, `q_proj`, `k_proj`, `v_proj`, `o_proj`, `gate_proj`, `up_proj`, `down_proj`). Vision tower weights are not adapted.
- **Local artifacts (not committed):** LoRA adapter `models/qwen35-0.8b-lora`
  (106.6 MB, including tokenizer/README) and saved 16-bit merged model
  `models/qwen35-0.8b-merged`
  (1767.0 MB). These stay in the local work directory.

## Intended use
Optional EZcall SMS classifier/verifier for Persian SMS in a layered cascade (after deterministic normalization, trusted-sender allowlist and deterministic OTP/bank guards). Not intended as the only gate for OTP or bank messages. Returns a structured label, category, canonical bank code and amount for UI/search/quarantine explanations.

## Prompt and output format
System prompt:
```
You are EZcall's Persian SMS classifier. Classify the SMS into ham (legitimate) or spam (unsolicited promo or phishing), and into one category: otp, bank, delivery, service, operator, government, personal, promo, phishing. Return ONLY one valid JSON object with exactly these keys: "label" ("ham" or "spam"), "category" (one of the 9 categories), "bank" (canonical English bank code from the list [melli, mellat, tejarat, saman, refah, maskan, parsian, eghtesad_novin, ayandeh, saderat, sepah, post_bank, resalat, shahr, mehr_iran, iran_zamin, khavar_mianeh, sarmayeh, sina, tosee, karafarin, gardeshgari, hekmat, pasargad] or null), "amount" (positive integer amount if explicitly stated, else null). No markdown, no explanation, no extra keys.
```
User message: `SMS:\n{text}`. The chat template adds the Qwen3.5 empty think block; greedy decoding (`do_sample=False`, `max_new_tokens=64`) is used for evaluation.

Expected assistant output (exactly one JSON object, no markdown):
```json
{"label":"ham|spam","category":"otp|bank|delivery|service|operator|government|personal|promo|phishing","bank":"<bank_code>|null","amount":123456|null}
```

## Training data
- Source: synthetic Persian SMS families generated with OMP (`zai/glm-5.4:high`) for EZcall, validated for schema/PII/URL policy and deduplicated by template/sender family. No real user messages or real PII.
- Counts: train `3245` rows, val `411` rows, test `405` rows, handcrafted adversarial `80` rows. Whole template/sender families stay in one split.
- Training config:
  - epochs: 3.0, learning rate: 0.0002, batch size: 8 × grad accumulation 2 (effective 16), max sequence length: 512, scheduler: cosine, warmup_ratio: 0.05, weight_decay: 0.01, seed: 42.
  - Train time: 547.31 s (609 optimizer steps), final train loss: 0.019274920992834618.
  - Peak GPU memory: 4.395 GB allocated / 4.528 GB reserved on NVIDIA GeForce RTX 3080 Laptop GPU.

## Evaluation
See `results/results_report.md` and `results/metrics.json` for full tables. Main caveats:
- Evaluation data is synthetic and template-family split; handcrafted adversarial set is small (80 rows).
- GPU latency (RTX 3080 Laptop 8GB, 4-bit QLoRA, greedy, batch 1) is not a phone benchmark; the 0.8B LLM is not expected to be suitable for the on-device hot path, only optional server/edge verification or offline analysis.
- Base model zero-shot prompt is intentionally simple; base failures include invalid JSON and category errors. Fine-tuned metrics are reported separately and honestly.
- Class distribution is controlled synthetic (roughly one third spam), not real EZcall traffic; probability calibration is not evaluated.
- Fine-tuned adapter is for research/prototyping; do not deploy without evaluation on real labeled data and additional safety/regression tests.

## License / attribution
Base weights: Qwen3.5-0.8B, Apache-2.0 (see Hugging Face repo `Qwen/Qwen3.5-0.8B`). Fine-tuned adapter inherits the base license terms. Frozen E5-small baseline uses `intfloat/multilingual-e5-small` (MIT license per upstream model card; check upstream before redistribution).
