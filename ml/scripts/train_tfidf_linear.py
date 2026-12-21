#!/usr/bin/env python3
"""Train and evaluate the rules baseline and a pure-NumPy TF-IDF linear model.

No scikit-learn dependency: word/char TF-IDF vectorisation and L2-regularised
logistic regression (binary spam + multi-class category) are implemented with
NumPy.  If scikit-learn is installed, one could swap the trainer, but this
keeps the pipeline reproducible in the bare repo environment.

Outputs:
  * results/baseline_report.md   (tracked markdown report with measured metrics)
  * models/tfidf_linear.npz      (gitignored model artifact)
  * models/tfidf_linear_meta.json

Usage:
  python3 scripts/train_tfidf_linear.py
  python3 scripts/train_tfidf_linear.py --data data/generated/synthetic_corpus.jsonl
  python3 scripts/train_tfidf_linear.py --n 1500 --seed 42
"""

from __future__ import annotations

import argparse
import json
import math
import sys
import time
from collections import Counter
from pathlib import Path

import numpy as np

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from adversarial_probes import PROBES  # noqa: E402
from common import (  # noqa: E402
    CATEGORIES,
    critical_topic_guard,
    extract_features,
    read_jsonl,
    rule_score,
)
from generate_synthetic import build_corpus, corpus_stats  # noqa: E402
from metrics import (  # noqa: E402
    evaluate_predictions,
    fmt_pct,
)


def load_rows(args) -> tuple[list[dict], str]:
    if args.data:
        rows: list[dict] = []
        for p in args.data:
            rows.extend(read_jsonl(p))
        return rows, ",".join(args.data)
    rows = build_corpus(args.n, seed=args.seed, profile="full")
    return rows, f"deterministic generator (n={args.n}, seed={args.seed})"


# ---------------------------------------------------------------------------
# TF-IDF features (pure NumPy)
# ---------------------------------------------------------------------------

def fit_tfidf(
    texts: list[str],
    min_df: int = 2,
    max_features: int = 20000,
    mask_entities: bool = False,
) -> tuple[dict[str, int], np.ndarray]:
    df: Counter[str] = Counter()
    for text in texts:
        df.update(set(extract_features(text, mask_entities=mask_entities)))
    candidates = [(f, c) for f, c in df.items() if c >= min_df]
    # Deterministic: most frequent first, then lexicographic.
    candidates.sort(key=lambda kv: (-kv[1], kv[0]))
    candidates = candidates[:max_features]
    vocab = {f: i for i, (f, _) in enumerate(candidates)}
    n = len(texts)
    idf = np.zeros(len(vocab), dtype=np.float32)
    for f, i in vocab.items():
        idf[i] = math.log((1.0 + n) / (1.0 + df[f])) + 1.0
    return vocab, idf


def make_dense_matrix(
    texts: list[str],
    vocab: dict[str, int],
    idf: np.ndarray,
    mask_entities: bool = False,
) -> np.ndarray:
    n = len(texts)
    dim = len(vocab)
    X = np.zeros((n, dim), dtype=np.float32)
    for row, text in enumerate(texts):
        counts = Counter(
            f for f in extract_features(text, mask_entities=mask_entities) if f in vocab
        )
        if not counts:
            continue
        idxs = np.fromiter((vocab[f] for f in counts), dtype=np.int64, count=len(counts))
        tf = np.fromiter((1.0 + math.log(c) for c in counts.values()), dtype=np.float32, count=len(counts))
        vals = tf * idf[idxs]
        norm = float(np.sqrt(np.dot(vals, vals)))
        if norm > 0:
            X[row, idxs] = vals / norm
    return X


def vectorize_one(
    text: str,
    vocab: dict[str, int],
    idf: np.ndarray,
    mask_entities: bool = False,
) -> tuple[np.ndarray, np.ndarray]:
    counts = Counter(
        f for f in extract_features(text, mask_entities=mask_entities) if f in vocab
    )
    if not counts:
        return np.empty(0, dtype=np.int64), np.empty(0, dtype=np.float32)
    idxs = np.fromiter((vocab[f] for f in counts), dtype=np.int64, count=len(counts))
    tf = np.fromiter((1.0 + math.log(c) for c in counts.values()), dtype=np.float32, count=len(counts))
    vals = tf * idf[idxs]
    norm = float(np.sqrt(np.dot(vals, vals)))
    if norm > 0:
        vals = vals / norm
    return idxs, vals


# ---------------------------------------------------------------------------
# Logistic regression (binary + softmax) with Adam
# ---------------------------------------------------------------------------

def _sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(z, -30, 30)))


def train_binary_logistic(
    X: np.ndarray,
    y: np.ndarray,
    sample_weight: np.ndarray,
    *,
    epochs: int = 35,
    batch_size: int = 64,
    lr: float = 0.03,
    l2: float = 1e-4,
    seed: int = 0,
    X_val: np.ndarray | None = None,
    y_val: np.ndarray | None = None,
) -> tuple[np.ndarray, float]:
    rng = np.random.default_rng(seed)
    n, dim = X.shape
    w = np.zeros(dim, dtype=np.float32)
    b = float(0.0)
    m_w = np.zeros_like(w); v_w = np.zeros_like(w)
    m_b = 0.0; v_b = 0.0
    beta1, beta2, eps = 0.9, 0.999, 1e-8
    step = 0
    best_w, best_b = w.copy(), b
    best_score = -1.0

    for epoch in range(epochs):
        perm = rng.permutation(n)
        for start in range(0, n, batch_size):
            idx = perm[start:start + batch_size]
            Xb = X[idx]
            yb = y[idx]
            wb = sample_weight[idx]
            logits = Xb @ w + b
            p = _sigmoid(logits)
            err = (p - yb) * wb / len(idx)
            grad_w = Xb.T @ err + l2 * w
            grad_b = float(err.sum())
            step += 1
            m_w = beta1 * m_w + (1 - beta1) * grad_w
            v_w = beta2 * v_w + (1 - beta2) * (grad_w * grad_w)
            m_b = beta1 * m_b + (1 - beta1) * grad_b
            v_b = beta2 * v_b + (1 - beta2) * (grad_b * grad_b)
            mhat_w = m_w / (1 - beta1 ** step)
            vhat_w = v_w / (1 - beta2 ** step)
            w -= lr * mhat_w / (np.sqrt(vhat_w) + eps)
            mhat_b = m_b / (1 - beta1 ** step)
            vhat_b = v_b / (1 - beta2 ** step)
            b -= lr * mhat_b / (math.sqrt(vhat_b) + eps)
        if X_val is not None and y_val is not None and (epoch + 1) % 2 == 0:
            pred = (X_val @ w + b) >= 0.0
            tp = int(np.sum(pred & (y_val == 1)))
            fp = int(np.sum(pred & (y_val == 0)))
            fn = int(np.sum((~pred) & (y_val == 1)))
            f1 = 2 * tp / (2 * tp + fp + fn) if (2 * tp + fp + fn) else 0.0
            # Tie-break toward lower FP (critical for OTP/bank safety).
            score = f1 - 0.001 * fp
            if score > best_score:
                best_score = score
                best_w, best_b = w.copy(), b
    if X_val is not None and best_score >= 0:
        return best_w, float(best_b)
    return w, b


def train_softmax_logistic(
    X: np.ndarray,
    y_idx: np.ndarray,
    sample_weight: np.ndarray,
    n_classes: int,
    *,
    epochs: int = 35,
    batch_size: int = 64,
    lr: float = 0.03,
    l2: float = 1e-4,
    seed: int = 0,
    X_val: np.ndarray | None = None,
    y_val: np.ndarray | None = None,
) -> tuple[np.ndarray, np.ndarray]:
    rng = np.random.default_rng(seed)
    n, dim = X.shape
    W = np.zeros((dim, n_classes), dtype=np.float32)
    b = np.zeros(n_classes, dtype=np.float32)
    mW = np.zeros_like(W); vW = np.zeros_like(W)
    mb = np.zeros_like(b); vb = np.zeros_like(b)
    beta1, beta2, eps = 0.9, 0.999, 1e-8
    step = 0
    best_W, best_b = W.copy(), b.copy()
    best_acc = -1.0

    for epoch in range(epochs):
        perm = rng.permutation(n)
        for start in range(0, n, batch_size):
            idx = perm[start:start + batch_size]
            Xb = X[idx]
            yb = y_idx[idx]
            wb = sample_weight[idx][:, None]
            logits = Xb @ W + b
            logits -= logits.max(axis=1, keepdims=True)
            exp = np.exp(logits)
            probs = exp / exp.sum(axis=1, keepdims=True)
            target = np.zeros_like(probs)
            target[np.arange(len(idx)), yb] = 1.0
            err = (probs - target) * wb / len(idx)
            grad_W = Xb.T @ err + l2 * W
            grad_b = err.sum(axis=0)
            step += 1
            mW = beta1 * mW + (1 - beta1) * grad_W
            vW = beta2 * vW + (1 - beta2) * (grad_W * grad_W)
            mb = beta1 * mb + (1 - beta1) * grad_b
            vb = beta2 * vb + (1 - beta2) * (grad_b * grad_b)
            W -= lr * (mW / (1 - beta1 ** step)) / (np.sqrt(vW / (1 - beta2 ** step)) + eps)
            b -= lr * (mb / (1 - beta1 ** step)) / (np.sqrt(vb / (1 - beta2 ** step)) + eps)
        if X_val is not None and y_val is not None and (epoch + 1) % 2 == 0:
            pred = np.argmax(X_val @ W + b, axis=1)
            acc = float(np.mean(pred == y_val))
            if acc > best_acc:
                best_acc = acc
                best_W, best_b = W.copy(), b.copy()
    if X_val is not None and best_acc >= 0:
        return best_W, best_b
    return W, b


def predict_dense(X: np.ndarray, w: np.ndarray, b, W_cat: np.ndarray, b_cat: np.ndarray, classes: list[str]):
    spam_scores = X @ w + b
    spam_pred = ["spam" if s >= 0.0 else "ham" for s in spam_scores]
    cat_idx = np.argmax(X @ W_cat + b_cat, axis=1)
    cat_pred = [classes[int(i)] for i in cat_idx]
    return spam_pred, cat_pred


def predict_one(
    text: str,
    vocab: dict[str, int],
    idf: np.ndarray,
    w: np.ndarray,
    b: float,
    vocab_cat: dict[str, int],
    idf_cat: np.ndarray,
    W_cat: np.ndarray,
    b_cat: np.ndarray,
    classes: list[str],
) -> tuple[str, str, float]:
    idxs, vals = vectorize_one(text, vocab, idf, mask_entities=False)
    if len(idxs) == 0:
        spam_score = float(b)
    else:
        spam_score = float(np.dot(vals, w[idxs]) + b)
    c_idxs, c_vals = vectorize_one(text, vocab_cat, idf_cat, mask_entities=True)
    if len(c_idxs) == 0:
        cat_scores = b_cat
    else:
        cat_scores = c_vals @ W_cat[c_idxs] + b_cat
    spam = "spam" if spam_score >= 0.0 else "ham"
    cat = classes[int(np.argmax(cat_scores))]
    return spam, cat, spam_score


def format_spam_metrics_line(m: dict) -> str:
    return (
        f"Precision {fmt_pct(m['precision'])} | Recall {fmt_pct(m['recall'])} | "
        f"F1 {fmt_pct(m['f1'])} | Accuracy {fmt_pct(m['accuracy'])} | "
        f"TP={m['tp']} FP={m['fp']} FN={m['fn']} TN={m['tn']}"
    )


def format_critical_line(ev: dict) -> str:
    return (
        f"OTP/bank ham false positives: **{ev['otp_bank_fp']} / {ev['otp_bank_ham_total']}** | "
        f"hard-negative FP: **{ev['hard_negative_fp']} / {ev['hard_negative_total']}** | "
        f"ham FP by category: {ev.get('ham_fp_by_category') or '{}'}"
    )


def build_report(
    *,
    rows: list[dict],
    source_desc: str,
    train_rows: list[dict],
    val_rows: list[dict],
    test_rows: list[dict],
    rules_test: dict,
    rules_probes: dict,
    rules_pred_test: list[str],
    rules_pred_probes: list[str],
    linear_test: dict,
    linear_probes: dict,
    linear_pred_test: list[str],
    linear_cat_test: list[str],
    linear_pred_probes: list[str],
    linear_cat_probes: list[str],
    cascade_test: dict,
    cascade_probes: dict,
    spam_l2: float,
    category_l2: float,
    vocab_spam_size: int,
    vocab_cat_size: int,
    artifact_bytes: int,
    int8_bytes: int,
    params: int,
    train_seconds: float,
    rules_latency_ms: dict,
    linear_latency_ms: dict,
    min_df: int,
    max_features: int,
) -> str:
    cat_stats = linear_test["category"]
    cat_conf = linear_test["category_confusion"]
    cat_probe_stats = linear_probes["category"]
    lines: list[str] = []
    lines.append("# EZcall Persian SMS baseline report")
    lines.append("")
    lines.append(
        "Generated by `scripts/train_tfidf_linear.py` (pure NumPy; no scikit-learn). "
        "All metrics are measured on the deterministic synthetic corpus with a "
        "**template-disjoint** split: no `template_id` appears in more than one of "
        "train/val/test."
    )
    lines.append("")
    lines.append("## Dataset")
    lines.append("")
    stats = corpus_stats(rows)
    lines.append(f"- Source: `{source_desc}`")
    lines.append(f"- Total rows: {stats['rows']} | templates: {stats['templates']} | labels: {stats['labels']}")
    lines.append(f"- Splits: {stats['splits']} (train={len(train_rows)}, val={len(val_rows)}, test={len(test_rows)})")
    lines.append(f"- Categories: {stats['categories']}")
    lines.append(
        f"- Surface variants: digits={stats['digit_styles']}, zwnj_removed={stats['with_zwnj_removed']}, "
        f"typo={stats['with_typo']}, arabic_chars={stats['with_arabic_chars']}"
    )
    lines.append(
        f"- Hard negatives (promo-looking legitimate bank/operator/service/personal): "
        f"{stats['hard_negatives']} overall; test hard negatives: "
        f"{sum(1 for r in test_rows if r.get('hard_negative'))}"
    )
    probe_ham = sum(1 for p in PROBES if p["label"] == "ham")
    lines.append(
        f"- Adversarial probe set (`scripts/adversarial_probes.py`, never trained on): "
        f"{len(PROBES)} rows ({probe_ham} ham hard negatives, {len(PROBES) - probe_ham} spam)."
    )
    lines.append("")
    lines.append("## Rules baseline")
    lines.append("")
    lines.append("High-precision cues: non-allowlisted/suspicious links (`.invalid`, shorteners), "
                 "explicit code-forwarding requests, strong promo/urgency phrases, fake bank-block/support calls. "
                 "Affirmative OTP warnings and bank transaction alerts are deliberately not matched.")
    lines.append("")
    lines.append(f"- **Held-out test** ({len(test_rows)} rows): {format_spam_metrics_line(rules_test['spam'])}")
    lines.append(f"- Safety: {format_critical_line(rules_test)}")
    lines.append(f"- **Adversarial probes** ({len(PROBES)} rows): {format_spam_metrics_line(rules_probes['spam'])}")
    lines.append(f"- Adversarial safety: {format_critical_line(rules_probes)}")
    miss = [
        f"{p['id']} ({p['category']}): {p['text'][:70]}…"
        for p, pred in zip(PROBES, rules_pred_probes)
        if pred != p["label"]
    ]
    lines.append(f"- Probe misses: {('; '.join(miss)) if miss else 'none'}")
    lines.append(
        f"- Python latency per message: mean {rules_latency_ms['mean']:.4f} ms, "
        f"p50 {rules_latency_ms['p50']:.4f} ms, p95 {rules_latency_ms['p95']:.4f} ms"
    )
    lines.append("")
    lines.append("### Rules test spam confusion matrix")
    lines.append("")
    lines.append("| gold \\ pred | ham | spam |")
    lines.append("|---|---:|---:|")
    m = rules_test["spam"]
    lines.append(f"| ham | {m['tn']} | {m['fp']} |")
    lines.append(f"| spam | {m['fn']} | {m['tp']} |")
    lines.append("")
    lines.append("## TF-IDF + linear classifier (NumPy)")
    lines.append("")
    lines.append(
        f"- Features: word unigrams + bigrams + char 3/4/5-grams (digits masked to `<num>`), "
        f"`min_df={min_df}`, `max_features={max_features}`; separate vectorisers: "
        f"spam vocabulary = **{vocab_spam_size}** (keeps link tokens), "
        f"category vocabulary = **{vocab_cat_size}** (URLs/phone masks -> `<url>`/`<masked>`)"
    )
    lines.append(
        f"- Models: binary logistic regression for spam + 9-way softmax for category "
        f"(total dense parameters: {params:,}; L2 spam={spam_l2}, category={category_l2})"
    )
    lines.append(
        f"- Artifact: `models/tfidf_linear.npz` compressed = **{artifact_bytes:,} bytes** "
        f"({artifact_bytes / 1024:.1f} KiB); naive int8 weight estimate + vocab = "
        f"**~{int8_bytes:,} bytes** ({int8_bytes / 1024:.1f} KiB)"
    )
    lines.append(f"- Training time: {train_seconds:.2f} s (CPU/NumPy)")
    lines.append(f"- **Held-out test** ({len(test_rows)} rows): {format_spam_metrics_line(linear_test['spam'])}")
    lines.append(f"- Safety: {format_critical_line(linear_test)}")
    lines.append(f"- **Adversarial probes** ({len(PROBES)} rows): {format_spam_metrics_line(linear_probes['spam'])}")
    lines.append(f"- Adversarial safety: {format_critical_line(linear_probes)}")
    lines.append(
        f"- Category (test): accuracy {fmt_pct(cat_stats['accuracy'])}, macro-F1 {fmt_pct(cat_stats['macro_f1'])}; "
        f"probes accuracy {fmt_pct(cat_probe_stats['accuracy'])}, macro-F1 {fmt_pct(cat_probe_stats['macro_f1'])}"
    )
    lines.append(
        f"- Python latency per message (features + scoring): mean {linear_latency_ms['mean']:.4f} ms, "
        f"p50 {linear_latency_ms['p50']:.4f} ms, p95 {linear_latency_ms['p95']:.4f} ms"
    )
    lines.append("")
    lines.append("### Linear test spam confusion matrix")
    lines.append("")
    lines.append("| gold \\ pred | ham | spam |")
    lines.append("|---|---:|---:|")
    lm = linear_test["spam"]
    lines.append(f"| ham | {lm['tn']} | {lm['fp']} |")
    lines.append(f"| spam | {lm['fn']} | {lm['tp']} |")
    lines.append("")
    lines.append("### Per-category metrics (held-out test)")
    lines.append("")
    lines.append("| category | precision | recall | F1 | support |")
    lines.append("|---|---:|---:|---:|---:|")
    for cat in CATEGORIES:
        c = cat_stats["per_category"][cat]
        lines.append(
            f"| {cat} | {fmt_pct(c['precision'])} | {fmt_pct(c['recall'])} | "
            f"{fmt_pct(c['f1'])} | {c['support']} |"
        )
    lines.append("")
    lines.append("### Category confusion matrix (held-out test, rows=gold, cols=pred)")
    lines.append("")
    header = "| gold \\ pred | " + " | ".join(CATEGORIES) + " |"
    lines.append(header)
    lines.append("|---|" + "---:|" * len(CATEGORIES))
    for gold in CATEGORIES:
        lines.append(f"| {gold} | " + " | ".join(str(cat_conf[gold][p]) for p in CATEGORIES) + " |")
    lines.append("")
    lines.append("### Linear probe misses")
    lines.append("")
    miss = [
        f"{p['id']} ({p['category']}): true={p['label']} pred={pred} text={p['text'][:80]}…"
        for p, pred in zip(PROBES, linear_pred_probes)
        if pred != p["label"]
    ]
    lines.append("\n".join(f"- {x}" for x in miss) if miss else "None.")
    lines.append("")
    lines.append("## Comparison summary")
    lines.append("")
    lines.append(
        "Cascade policy: if rules flag spam -> spam; else if `critical_topic_guard(text)` "
        "(legitimate OTP/code notification or bank transaction alert structure without suspicious "
        "link/credential exfiltration) -> ham (model may only escalate to LLM/human, never override "
        "to spam); otherwise -> spam if linear classifier says spam."
    )
    lines.append("")
    lines.append("| pipeline | test spam F1 | test P/R | test OTP/bank FP | probe spam F1 | probe OTP/bank FP |")
    lines.append("|---|---:|---|---:|---:|---:|")
    for name, ev, pev in (
        ("Rules baseline", rules_test, rules_probes),
        ("TF-IDF + logistic", linear_test, linear_probes),
        ("Cascade (rules + critical OTP/bank guard OR linear)", cascade_test, cascade_probes),
    ):
        lines.append(
            f"| {name} | {fmt_pct(ev['spam']['f1'])} | "
            f"{fmt_pct(ev['spam']['precision'])} / {fmt_pct(ev['spam']['recall'])} | "
            f"{ev['otp_bank_fp']} | {fmt_pct(pev['spam']['f1'])} | {pev['otp_bank_fp']} |"
        )
    lines.append("")
    lines.append("## Limitations and next steps")
    lines.append("")
    lines.append("- Synthetic templates are cleaner than real Persian SMS; inspect per-category/probe misses and add real, consented, de-identified data only under the governance rules in `README.md`.")
    lines.append("- The rules and linear model share feature assumptions; measure on a real held-out labeled set before shipping.")
    lines.append("- Python latency is CPU/NumPy and is not an on-device benchmark. See `README.md` and `scripts/evaluate_onnx.py` for ONNX Runtime Mobile / TFLite export notes and estimates.")
    lines.append("- No OTP/bank false positives are tolerated in release gating; the cascade must first run the conservative rules/OTP-bank safeguards and only escalate to a model when confident.")
    lines.append("")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", action="append", help="Input JSONL (repeatable). Default: in-memory deterministic corpus.")
    parser.add_argument("--n", type=int, default=3000)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--min-df", type=int, default=2)
    parser.add_argument("--max-features", type=int, default=20000)
    parser.add_argument("--epochs", type=int, default=35)
    parser.add_argument("--spam-l2", type=float, default=0.01)
    parser.add_argument("--category-l2", type=float, default=0.01)
    parser.add_argument("--lr", type=float, default=0.02)
    parser.add_argument("--out-report", default=str(SCRIPT_DIR.parent / "results" / "baseline_report.md"))
    parser.add_argument("--out-model-dir", default=str(SCRIPT_DIR.parent / "models"))
    args = parser.parse_args(argv)

    np.random.seed(0)
    rows, source_desc = load_rows(args)
    train_rows = [r for r in rows if r["split"] == "train"]
    val_rows = [r for r in rows if r["split"] == "val"]
    test_rows = [r for r in rows if r["split"] == "test"]
    if not train_rows or not test_rows:
        raise SystemExit("Dataset needs non-empty template-disjoint train and test splits")
    print(f"Loaded {len(rows)} rows: train={len(train_rows)} val={len(val_rows)} test={len(test_rows)}")

    # ---------------- Rules baseline ----------------
    t0 = time.perf_counter()
    rules_pred_test = ["spam" if rule_score(r["text"])[0] else "ham" for r in test_rows]
    rules_test = evaluate_predictions(test_rows, rules_pred_test)
    rules_pred_probes = ["spam" if rule_score(p["text"])[0] else "ham" for p in PROBES]
    rules_probes = evaluate_predictions(PROBES, rules_pred_probes)
    # Latency measurement (single message loop).
    lat_samples: list[float] = []
    for _ in range(3):
        for r in test_rows[:200]:
            s = time.perf_counter()
            rule_score(r["text"])
            lat_samples.append((time.perf_counter() - s) * 1000.0)
    lat_samples.sort()
    rules_latency = {
        "mean": float(np.mean(lat_samples)),
        "p50": float(np.percentile(lat_samples, 50)),
        "p95": float(np.percentile(lat_samples, 95)),
    }

    # ---------------- TF-IDF + linear ----------------
    t0 = time.perf_counter()
    train_texts = [r["text"] for r in train_rows]
    val_texts = [r["text"] for r in val_rows]
    test_texts = [r["text"] for r in test_rows]
    probe_texts = [p["text"] for p in PROBES]
    # Spam vectoriser: raw link tokens + masked digits.
    vocab, idf = fit_tfidf(train_texts, min_df=args.min_df, max_features=args.max_features)
    X_train = make_dense_matrix(train_texts, vocab, idf)
    X_val = make_dense_matrix(val_texts, vocab, idf) if val_rows else None
    X_test = make_dense_matrix(test_texts, vocab, idf)
    X_probe = make_dense_matrix(probe_texts, vocab, idf)
    # Category vectoriser: URL/phone entities masked to reduce boilerplate leakage.
    vocab_cat, idf_cat = fit_tfidf(
        train_texts, min_df=args.min_df, max_features=args.max_features, mask_entities=True
    )
    Xc_train = make_dense_matrix(train_texts, vocab_cat, idf_cat, mask_entities=True)
    Xc_val = make_dense_matrix(val_texts, vocab_cat, idf_cat, mask_entities=True) if val_rows else None
    Xc_test = make_dense_matrix(test_texts, vocab_cat, idf_cat, mask_entities=True)
    Xc_probe = make_dense_matrix(probe_texts, vocab_cat, idf_cat, mask_entities=True)

    y_train_spam = np.array([1.0 if r["label"] == "spam" else 0.0 for r in train_rows], dtype=np.float32)
    y_val_spam = (
        np.array([1.0 if r["label"] == "spam" else 0.0 for r in val_rows], dtype=np.float32)
        if val_rows else None
    )
    n_spam = float(y_train_spam.sum())
    n_ham = float(len(y_train_spam) - n_spam)
    sw = np.where(
        y_train_spam == 1.0,
        len(train_rows) / (2.0 * max(n_spam, 1.0)),
        len(train_rows) / (2.0 * max(n_ham, 1.0)),
    ).astype(np.float32)

    classes = list(CATEGORIES)
    cat_to_idx = {c: i for i, c in enumerate(classes)}
    y_train_cat = np.array([cat_to_idx[r["category"]] for r in train_rows], dtype=np.int64)
    y_val_cat = np.array([cat_to_idx[r["category"]] for r in val_rows], dtype=np.int64) if val_rows else None
    counts = Counter(y_train_cat)
    class_sw = np.array(
        [len(train_rows) / (len(classes) * max(counts[i], 1)) for i in range(len(classes))],
        dtype=np.float32,
    )
    sw_cat = class_sw[y_train_cat]

    w, b = train_binary_logistic(
        X_train, y_train_spam, sw,
        epochs=args.epochs, lr=args.lr, l2=args.spam_l2, seed=0,
        X_val=X_val, y_val=y_val_spam,
    )
    W_cat, b_cat = train_softmax_logistic(
        Xc_train, y_train_cat, sw_cat, len(classes),
        epochs=args.epochs, lr=args.lr, l2=args.category_l2, seed=1,
        X_val=Xc_val, y_val=y_val_cat,
    )
    train_seconds = time.perf_counter() - t0

    spam_scores_test = X_test @ w + b
    linear_pred_test = ["spam" if s >= 0.0 else "ham" for s in spam_scores_test]
    linear_cat_test = [classes[int(i)] for i in np.argmax(Xc_test @ W_cat + b_cat, axis=1)]
    linear_test = evaluate_predictions(test_rows, linear_pred_test, linear_cat_test, CATEGORIES)
    spam_scores_probes = X_probe @ w + b
    linear_pred_probes = ["spam" if s >= 0.0 else "ham" for s in spam_scores_probes]
    linear_cat_probes = [classes[int(i)] for i in np.argmax(Xc_probe @ W_cat + b_cat, axis=1)]
    linear_probes = evaluate_predictions(PROBES, linear_pred_probes, linear_cat_probes, CATEGORIES)

    # Conservative cascade: rules first; for critical OTP/bank-looking ham
    # messages a model may not flip the verdict to spam (safeguard/escalation
    # only); otherwise flag spam if either rules OR linear say spam.
    def cascade_pred(rows, rpred, lpred):
        out = []
        for row, r, l in zip(rows, rpred, lpred):
            if r == "spam":
                out.append("spam")
            elif critical_topic_guard(row["text"]):
                out.append("ham")
            else:
                out.append("spam" if l == "spam" else "ham")
        return out

    cascade_pred_test = cascade_pred(test_rows, rules_pred_test, linear_pred_test)
    cascade_test = evaluate_predictions(test_rows, cascade_pred_test, linear_cat_test, CATEGORIES)
    cascade_pred_probes = cascade_pred(PROBES, rules_pred_probes, linear_pred_probes)
    cascade_probes = evaluate_predictions(PROBES, cascade_pred_probes, linear_cat_probes, CATEGORIES)

    # Latency measurement for single-message TF-IDF + scoring.
    lat_samples = []
    for _ in range(3):
        for r in test_rows[:200]:
            s = time.perf_counter()
            predict_one(r["text"], vocab, idf, w, b, vocab_cat, idf_cat, W_cat, b_cat, classes)
            lat_samples.append((time.perf_counter() - s) * 1000.0)
    lat_samples.sort()
    linear_latency = {
        "mean": float(np.mean(lat_samples)),
        "p50": float(np.percentile(lat_samples, 50)),
        "p95": float(np.percentile(lat_samples, 95)),
    }

    # Save model artifact under gitignored models/.
    model_dir = Path(args.out_model_dir)
    model_dir.mkdir(parents=True, exist_ok=True)
    model_path = model_dir / "tfidf_linear.npz"
    vocab_json = json.dumps(vocab, ensure_ascii=False, separators=(",", ":"))
    vocab_cat_json = json.dumps(vocab_cat, ensure_ascii=False, separators=(",", ":"))
    np.savez_compressed(
        model_path,
        vocab_json=np.array(vocab_json),
        idf=idf.astype(np.float32),
        w_spam=w.astype(np.float32),
        b_spam=np.array([b], dtype=np.float32),
        vocab_cat_json=np.array(vocab_cat_json),
        idf_cat=idf_cat.astype(np.float32),
        W_cat=W_cat.astype(np.float32),
        b_cat=b_cat.astype(np.float32),
        classes_json=np.array(json.dumps(classes)),
    )
    artifact_bytes = model_path.stat().st_size
    params = int(
        len(vocab) * 2 + 1
        + len(vocab_cat) * len(classes) + len(classes)
    )
    vocab_bytes = len(vocab_json.encode("utf-8")) + len(vocab_cat_json.encode("utf-8"))
    int8_bytes = params * 1 + vocab_bytes
    meta = {
        "vocab_spam_size": len(vocab),
        "vocab_cat_size": len(vocab_cat),
        "min_df": args.min_df,
        "max_features": args.max_features,
        "params": params,
        "artifact_bytes": artifact_bytes,
        "int8_estimate_bytes": int8_bytes,
        "train_seconds": train_seconds,
        "linear_test": linear_test,
        "linear_probes": linear_probes,
        "rules_test": rules_test,
        "rules_probes": rules_probes,
        "cascade_test": cascade_test,
        "cascade_probes": cascade_probes,
        "spam_l2": args.spam_l2,
        "category_l2": args.category_l2,
        "linear_latency_ms": linear_latency,
        "rules_latency_ms": rules_latency,
        "data_source": source_desc,
        "rows": len(rows),
    }
    (model_dir / "tfidf_linear_meta.json").write_text(
        json.dumps(meta, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    report = build_report(
        rows=rows,
        source_desc=source_desc,
        train_rows=train_rows,
        val_rows=val_rows,
        test_rows=test_rows,
        rules_test=rules_test,
        rules_probes=rules_probes,
        rules_pred_test=rules_pred_test,
        rules_pred_probes=rules_pred_probes,
        linear_test=linear_test,
        linear_probes=linear_probes,
        linear_pred_test=linear_pred_test,
        linear_cat_test=linear_cat_test,
        linear_pred_probes=linear_pred_probes,
        linear_cat_probes=linear_cat_probes,
        cascade_test=cascade_test,
        cascade_probes=cascade_probes,
        spam_l2=args.spam_l2,
        category_l2=args.category_l2,
        vocab_spam_size=len(vocab),
        vocab_cat_size=len(vocab_cat),
        artifact_bytes=artifact_bytes,
        int8_bytes=int8_bytes,
        params=params,
        train_seconds=train_seconds,
        rules_latency_ms=rules_latency,
        linear_latency_ms=linear_latency,
        min_df=args.min_df,
        max_features=args.max_features,
    )
    out_report = Path(args.out_report)
    out_report.parent.mkdir(parents=True, exist_ok=True)
    out_report.write_text(report + "\n", encoding="utf-8")

    print("RULES test:", format_spam_metrics_line(rules_test["spam"]))
    print("RULES safety:", format_critical_line(rules_test))
    print("RULES probes:", format_spam_metrics_line(rules_probes["spam"]))
    print("LINEAR test:", format_spam_metrics_line(linear_test["spam"]))
    print("LINEAR safety:", format_critical_line(linear_test))
    print("LINEAR probes:", format_spam_metrics_line(linear_probes["spam"]))
    print("CASCADE test:", format_spam_metrics_line(cascade_test["spam"]))
    print("CASCADE probes:", format_spam_metrics_line(cascade_probes["spam"]))
    print("LINEAR category:", fmt_pct(linear_test["category"]["accuracy"]), "macroF1", fmt_pct(linear_test["category"]["macro_f1"]))
    print("VOCAB_SPAM", len(vocab), "VOCAB_CAT", len(vocab_cat), "PARAMS", params, "ARTIFACT_BYTES", artifact_bytes, "INT8_EST", int8_bytes, "TRAIN_S", round(train_seconds, 2))
    print("Saved report:", out_report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
