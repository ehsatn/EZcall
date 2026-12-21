"""Evaluation helpers shared by rules, TF-IDF linear and tiny-classifier scripts."""

from __future__ import annotations

from collections import Counter


def binary_metrics(y_true: list[str], y_pred: list[str]) -> dict:
    assert len(y_true) == len(y_pred)
    tp = sum(1 for t, p in zip(y_true, y_pred) if t == "spam" and p == "spam")
    fp = sum(1 for t, p in zip(y_true, y_pred) if t == "ham" and p == "spam")
    fn = sum(1 for t, p in zip(y_true, y_pred) if t == "spam" and p == "ham")
    tn = sum(1 for t, p in zip(y_true, y_pred) if t == "ham" and p == "ham")
    precision = tp / (tp + fp) if (tp + fp) else 0.0
    recall = tp / (tp + fn) if (tp + fn) else 0.0
    f1 = 2 * precision * recall / (precision + recall) if (precision + recall) else 0.0
    total = tp + fp + fn + tn
    return {
        "precision": precision,
        "recall": recall,
        "f1": f1,
        "accuracy": (tp + tn) / total if total else 0.0,
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "tn": tn,
    }


def category_metrics(y_true: list[str], y_pred: list[str], categories: tuple[str, ...]) -> dict:
    per_cat = {}
    for cat in categories:
        tp = sum(1 for t, p in zip(y_true, y_pred) if t == cat and p == cat)
        fp = sum(1 for t, p in zip(y_true, y_pred) if t != cat and p == cat)
        fn = sum(1 for t, p in zip(y_true, y_pred) if t == cat and p != cat)
        support = sum(1 for t in y_true if t == cat)
        precision = tp / (tp + fp) if (tp + fp) else 0.0
        recall = tp / (tp + fn) if (tp + fn) else 0.0
        f1 = 2 * precision * recall / (precision + recall) if (precision + recall) else 0.0
        per_cat[cat] = {
            "precision": precision,
            "recall": recall,
            "f1": f1,
            "support": support,
        }
    macro_f1 = sum(v["f1"] for v in per_cat.values()) / len(categories)
    correct = sum(1 for t, p in zip(y_true, y_pred) if t == p)
    return {
        "per_category": per_cat,
        "macro_f1": macro_f1,
        "accuracy": correct / len(y_true) if y_true else 0.0,
    }


def evaluate_predictions(
    rows: list[dict],
    spam_pred: list[str],
    cat_pred: list[str] | None = None,
    categories: tuple[str, ...] = (),
) -> dict:
    """Compute spam + category metrics plus safety-critical FP counters."""
    assert len(rows) == len(spam_pred)
    y_true = [r["label"] for r in rows]
    result: dict = {"n": len(rows)}
    result["spam"] = binary_metrics(y_true, spam_pred)

    ham_rows = [
        (r, p) for r, p in zip(rows, spam_pred)
        if r["label"] == "ham"
    ]
    result["otp_bank_fp"] = sum(
        1 for r, p in ham_rows if p == "spam" and r["category"] in ("otp", "bank")
    )
    result["otp_bank_ham_total"] = sum(
        1 for r, _ in ham_rows if r["category"] in ("otp", "bank")
    )
    hn = [(r, p) for r, p in ham_rows if r.get("hard_negative")]
    result["hard_negative_fp"] = sum(1 for _, p in hn if p == "spam")
    result["hard_negative_total"] = len(hn)
    # Per-category spam false-positive counts for all ham categories.
    result["ham_fp_by_category"] = dict(sorted(Counter(
        r["category"] for r, p in ham_rows if p == "spam"
    ).items()))

    if cat_pred is not None:
        y_cat = [r["category"] for r in rows]
        result["category"] = category_metrics(y_cat, cat_pred, categories)
        result["category_confusion"] = build_confusion(y_cat, cat_pred, categories)
        # Spam recall breakdown by spam category.
        result["spam_recall_by_category"] = {}
        for cat in categories:
            idxs = [i for i, r in enumerate(rows) if r["label"] == "spam" and r["category"] == cat]
            if idxs:
                caught = sum(1 for i in idxs if spam_pred[i] == "spam")
                result["spam_recall_by_category"][cat] = f"{caught}/{len(idxs)}"
    return result


def build_confusion(y_true: list[str], y_pred: list[str], labels: tuple[str, ...] | list[str]) -> dict:
    labels = list(labels)
    matrix = {t: {p: 0 for p in labels} for t in labels}
    for t, p in zip(y_true, y_pred):
        if t in matrix and p in matrix[t]:
            matrix[t][p] += 1
    return matrix


def fmt_pct(x: float) -> str:
    return f"{100.0 * x:.2f}%"


def rules_probe_summary(probes: list[dict], spam_pred: list[str]) -> dict:
    return evaluate_predictions(probes, spam_pred)
