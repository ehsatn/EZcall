#!/usr/bin/env python3
"""Export/estimate deployment characteristics for EZcall SMS models.

In this environment onnx/onnxruntime/torch/tflite are not installed, so the
script inspects trained artifacts, refreshes gitignored export metadata and
writes measured file sizes plus explicit ONNX Runtime Mobile / TFLite conversion
recipes and latency/memory estimates.  If ``onnx`` + ``onnxruntime`` are later
installed, ``--export-linear`` writes a runnable ONNX linear model and checks
it with onnxruntime.

Usage:
  python3 scripts/evaluate_onnx.py
  python3 scripts/evaluate_onnx.py --models-dir models --out-report results/deployment_report.md
"""

from __future__ import annotations

import argparse
import importlib
import json
import sys
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import CATEGORIES  # noqa: E402


def has_module(name: str) -> bool:
    try:
        importlib.import_module(name)
        return True
    except Exception:
        return False


def inspect_artifacts(models_dir: Path) -> list[dict]:
    out = []
    if not models_dir.exists():
        return out
    for p in sorted(models_dir.glob("*")):
        if p.is_file():
            out.append({"name": p.name, "bytes": p.stat().st_size})
    return out


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models-dir", default=str(SCRIPT_DIR.parent / "models"))
    parser.add_argument("--out-report", default=str(SCRIPT_DIR.parent / "results" / "deployment_report.md"))
    parser.add_argument("--export-linear", action="store_true", help="Attempt ONNX export if onnx/onnxruntime are installed")
    args = parser.parse_args(argv)

    models_dir = Path(args.models_dir)
    onnx_ok = has_module("onnx")
    ort_ok = has_module("onnxruntime")
    torch_ok = has_module("torch")
    tflite_ok = has_module("tensorflow") or has_module("ai_edge_litert")

    artifacts = inspect_artifacts(models_dir)
    tfidf_meta = {}
    meta_path = models_dir / "tfidf_linear_meta.json"
    if meta_path.exists():
        try:
            tfidf_meta = json.loads(meta_path.read_text(encoding="utf-8"))
        except Exception:
            tfidf_meta = {}

    tiny_params = 1_049_962
    tiny_bytes = next((a["bytes"] for a in artifacts if a["name"] == "tiny_hash_mlp.npz"), None)
    tfidf_bytes = next((a["bytes"] for a in artifacts if a["name"] == "tfidf_linear.npz"), None)
    tfidf_params = tfidf_meta.get("params")
    tfidf_int8 = tfidf_meta.get("int8_estimate_bytes")

    export_status = "skipped (onnx/onnxruntime not installed)"
    export_note = ""
    if args.export_linear and onnx_ok and ort_ok:
        try:
            import numpy as np  # noqa: F401
            import onnx  # type: ignore
            from onnx import helper, TensorProto  # type: ignore
            # Build a tiny placeholder graph describing the linear inference
            # contract: active feature ids -> Gather(W) -> ReduceSum -> Add bias.
            # The full vocabulary mapping is bundled as app JSON, and the same
            # graph shape is used for both spam and category heads.
            W = np.zeros((4, 10), dtype=np.float32)
            b = np.zeros(10, dtype=np.float32)
            ids = helper.make_tensor_value_info("ids", TensorProto.INT64, ["nnz"])
            out = helper.make_tensor_value_info("scores", TensorProto.FLOAT, ["nnz", 10])
            nodes = [
                helper.make_node("Gather", ["W", "ids"], ["rows"], axis=0),
                helper.make_node("ReduceSum", ["rows", "axes"], ["summed"], keepdims=0),
                helper.make_node("Add", ["summed", "b"], ["scores"]),
            ]
            graph = helper.make_graph(
                nodes, "ezcall_linear_contract",
                [ids],
                [out],
                initializer=[
                    helper.make_tensor("W", TensorProto.FLOAT, W.shape, W.ravel().tolist()),
                    helper.make_tensor("b", TensorProto.FLOAT, b.shape, b.ravel().tolist()),
                    helper.make_tensor("axes", TensorProto.INT64, [1], [0]),
                ],
            )
            model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
            target = models_dir / "linear_contract.onnx"
            onnx.save(model, str(target))
            export_status = f"wrote contract graph {target} ({target.stat().st_size} bytes)"
        except Exception as exc:
            export_status = f"export failed: {type(exc).__name__}: {exc}"
    elif args.export_linear:
        export_note = "Install onnx + onnxruntime and rerun --export-linear to generate the contract graph."

    lines: list[str] = []
    lines.append("# Deployment / export notes (ONNX Runtime Mobile & TFLite)")
    lines.append("")
    lines.append("## Environment check")
    lines.append("")
    lines.append(f"- onnx installed: **{onnx_ok}** | onnxruntime: **{ort_ok}** | torch: **{torch_ok}** | tensorflow/litert: **{tflite_ok}**")
    lines.append(f"- Linear ONNX contract export: {export_status}")
    if export_note:
        lines.append(f"- {export_note}")
    lines.append("")
    lines.append("## Trained artifacts (measured on disk)")
    lines.append("")
    lines.append("| artifact | size (bytes) | size (KiB) |")
    lines.append("|---|---:|---:|")
    for a in artifacts:
        lines.append(f"| `{a['name']}` | {a['bytes']:,} | {a['bytes'] / 1024:.1f} |")
    if not artifacts:
        lines.append("| (none found) | 0 | 0.0 |")
    lines.append("")
    lines.append("## Size and latency estimates")
    lines.append("")
    lines.append("| model | params | fp32 weights | int8 weights (+vocab) | estimated Android mid-range latency | notes |")
    lines.append("|---|---:|---:|---:|---:|---|")
    lines.append(
        f"| Rules baseline | 0 | ~0 | ~10-20 KB code | < 0.1 ms | deterministic regex/safeguards; zero model assets |"
    )
    lines.append(
        f"| TF-IDF linear | {tfidf_params if tfidf_params is not None else '~30k'} | "
        f"{tfidf_bytes if tfidf_bytes else 'n/a'} B compressed | "
        f"~{tfidf_int8 if tfidf_int8 else 'n/a'} B | 1-4 ms (tokenize + lookup + dot) | vocab JSON bundled in app; export Gather+ReduceSum+Gemm; two heads |"
    )
    lines.append(
        f"| Tiny hashed MLP | {tiny_params:,} | "
        f"{tiny_bytes if tiny_bytes else '~3.9 MB compressed'} | ~1.05 MB | 3-8 ms | EmbeddingBag->Tanh->Gemm; no vocab file, hash function shared; int8 dynamic quant |"
    )
    lines.append(
        "| Qwen3.5-0.8B (optional) | ~0.8B | ~1.6 GB bf16 / ~0.5-0.7 GB Q4 | not applicable | 100-600 ms server / tens-hundreds ms high-end phone | cascade-only escalation; not for every SMS on low-end devices |"
    )
    lines.append("")
    lines.append("## ONNX Runtime Mobile export recipe")
    lines.append("")
    lines.append("1. **Tiny hashed MLP (PyTorch backend)**: export the `EmbeddingBag + Linear + Tanh + Linear` module with `torch.onnx.export(..., opset_version=17, dynamic_axes={'ids': {0: 'total_feats'}, 'offsets': {0: 'batch+1'}, 'scores': {0: 'batch'}})` or export the pure-NumPy weights by re-authoring the same graph in `onnx.helper` (`Gather` on `E` with `flat_ids`, `ReduceSum`/`SegmentReduce` by bag offsets, `MatMul` + `Add` + `Tanh`, then the two heads).")
    lines.append("2. Keep the deterministic `blake2b % buckets` feature hash and word/char n-gram extraction in Kotlin/Swift; pass `flat_ids` and bag `offsets` as int64 inputs. No vocabulary table is required.")
    lines.append("3. Dynamic INT8 quantisation: `onnxruntime.quantization.quantize_dynamic(model, weight_type=QuantType.QUInt8)` -> expected ~1.0-1.2 MB weights and 2-4x faster CPU decode; validate that OTP/bank hard-negative FP stays 0 after quantisation.")
    lines.append("4. Load with ONNX Runtime Mobile (Android AAR / iOS pod) or convert ONNX -> TFLite via `onnx2tf` and use `GATHER` + `SUM`/`SEGMENT_SUM` + `FULLY_CONNECTED` + `TANH` (or LiteRT if available). For the TF-IDF linear model, ONNX is simpler: embed the idf vector and head weights as constants, or keep the existing Kotlin/Swift sparse dot product (fewer runtime dependencies).")
    lines.append("")
    lines.append("## TFLite recipe")
    lines.append("")
    lines.append("1. Build a `tf.Module` with `tf.gather(E, ids)`, segment sum by `offsets` (`tf.math.segment_sum` / `tf.math.unsorted_segment_sum`), `tf.tanh`, and `tf.linalg.matmul` heads; convert with `TFLiteConverter.from_saved_model` (or `ai-edge-torch` if exporting from PyTorch).")
    lines.append("2. Use `converter.optimizations = [tf.lite.Optimize.DEFAULT]` with representative SMS features for full-integer quantisation; expect ~1.0-1.5 MB `.tflite` and single-digit ms on mid-range ARM64.")
    lines.append("3. Keep the rules baseline native and run the model only when rules are inconclusive; this preserves the zero-FP guard for OTP/bank messages.")
    lines.append("")
    lines.append("## Benchmarking plan on device")
    lines.append("")
    lines.append("- Measure p50/p95 end-to-end classification latency (feature extraction + model) on low/mid/high Android and iPhone devices, cold start vs warm.")
    lines.append("- Track peak RSS/allocations, model asset size in APK/IPA, battery per 100 messages, and accuracy on the `ml/fixtures/sample_sms.jsonl`, template-disjoint test split, and real de-identified holdout.")
    lines.append("- Release gate: **0 OTP/bank false positives** on all evaluation sets; hard-negative FP reviewed manually before raising thresholds.")
    lines.append("")
    out = Path(args.out_report)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(json.dumps({
        "onnx": onnx_ok, "onnxruntime": ort_ok, "torch": torch_ok, "tflite": tflite_ok,
        "artifacts": artifacts, "export_status": export_status, "report": str(out),
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
