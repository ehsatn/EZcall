# Deployment / export notes (ONNX Runtime Mobile & TFLite)

## Environment check

- onnx installed: **False** | onnxruntime: **False** | torch: **False** | tensorflow/litert: **False**
- Linear ONNX contract export: skipped (onnx/onnxruntime not installed)

## Trained artifacts (measured on disk)

| artifact | size (bytes) | size (KiB) |
|---|---:|---:|
| `tfidf_linear.npz` | 73,714 | 72.0 |
| `tfidf_linear_meta.json` | 16,892 | 16.5 |
| `tiny_hash_mlp.npz` | 3,893,799 | 3802.5 |

## Size and latency estimates

| model | params | fp32 weights | int8 weights (+vocab) | estimated Android mid-range latency | notes |
|---|---:|---:|---:|---:|---|
| Rules baseline | 0 | ~0 | ~10-20 KB code | < 0.1 ms | deterministic regex/safeguards; zero model assets |
| TF-IDF linear | 30180 | 73714 B compressed | ~148206 B | 1-4 ms (tokenize + lookup + dot) | vocab JSON bundled in app; export Gather+ReduceSum+Gemm; two heads |
| Tiny hashed MLP | 1,049,962 | 3893799 | ~1.05 MB | 3-8 ms | EmbeddingBag->Tanh->Gemm; no vocab file, hash function shared; int8 dynamic quant |
| Qwen3.5-0.8B (optional) | ~0.8B | ~1.6 GB bf16 / ~0.5-0.7 GB Q4 | not applicable | 100-600 ms server / tens-hundreds ms high-end phone | cascade-only escalation; not for every SMS on low-end devices |

## ONNX Runtime Mobile export recipe

1. **Tiny hashed MLP (PyTorch backend)**: export the `EmbeddingBag + Linear + Tanh + Linear` module with `torch.onnx.export(..., opset_version=17, dynamic_axes={'ids': {0: 'total_feats'}, 'offsets': {0: 'batch+1'}, 'scores': {0: 'batch'}})` or export the pure-NumPy weights by re-authoring the same graph in `onnx.helper` (`Gather` on `E` with `flat_ids`, `ReduceSum`/`SegmentReduce` by bag offsets, `MatMul` + `Add` + `Tanh`, then the two heads).
2. Keep the deterministic `blake2b % buckets` feature hash and word/char n-gram extraction in Kotlin/Swift; pass `flat_ids` and bag `offsets` as int64 inputs. No vocabulary table is required.
3. Dynamic INT8 quantisation: `onnxruntime.quantization.quantize_dynamic(model, weight_type=QuantType.QUInt8)` -> expected ~1.0-1.2 MB weights and 2-4x faster CPU decode; validate that OTP/bank hard-negative FP stays 0 after quantisation.
4. Load with ONNX Runtime Mobile (Android AAR / iOS pod) or convert ONNX -> TFLite via `onnx2tf` and use `GATHER` + `SUM`/`SEGMENT_SUM` + `FULLY_CONNECTED` + `TANH` (or LiteRT if available). For the TF-IDF linear model, ONNX is simpler: embed the idf vector and head weights as constants, or keep the existing Kotlin/Swift sparse dot product (fewer runtime dependencies).

## TFLite recipe

1. Build a `tf.Module` with `tf.gather(E, ids)`, segment sum by `offsets` (`tf.math.segment_sum` / `tf.math.unsorted_segment_sum`), `tf.tanh`, and `tf.linalg.matmul` heads; convert with `TFLiteConverter.from_saved_model` (or `ai-edge-torch` if exporting from PyTorch).
2. Use `converter.optimizations = [tf.lite.Optimize.DEFAULT]` with representative SMS features for full-integer quantisation; expect ~1.0-1.5 MB `.tflite` and single-digit ms on mid-range ARM64.
3. Keep the rules baseline native and run the model only when rules are inconclusive; this preserves the zero-FP guard for OTP/bank messages.

## Benchmarking plan on device

- Measure p50/p95 end-to-end classification latency (feature extraction + model) on low/mid/high Android and iPhone devices, cold start vs warm.
- Track peak RSS/allocations, model asset size in APK/IPA, battery per 100 messages, and accuracy on the `ml/fixtures/sample_sms.jsonl`, template-disjoint test split, and real de-identified holdout.
- Release gate: **0 OTP/bank false positives** on all evaluation sets; hard-negative FP reviewed manually before raising thresholds.

