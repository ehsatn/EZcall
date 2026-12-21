#!/usr/bin/env python3
"""Train a compact hashed-embedding neural SMS classifier.

Backend selection:
  * ``torch`` if PyTorch is installed and ``--backend`` is ``auto``/``torch``
    (compact EmbeddingBag + MLP, optional CUDA, ~1-10M params via --buckets/--dim)
  * ``numpy`` pure-NumPy fallback with the same architecture (sparse embedding
    bag + tanh hidden layer + spam & category heads).  This is what runs in the
    bare repository environment (no torch/sklearn installed) and verifies the
    complete train/eval/export pipeline.

Evaluates on the template-disjoint held-out test split and on the handcrafted
adversarial probes (OTP/bank hard negatives).  Writes
``results/tiny_classifier_report.md`` and a gitignored ``models/tiny_hash_mlp.npz``.

Usage:
  python3 scripts/train_tiny_classifier.py --n 1000 --buckets 16384 --dim 24 --epochs 15
  python3 scripts/train_tiny_classifier.py --n 3000 --buckets 32768 --dim 32 --epochs 25
  python3 scripts/train_tiny_classifier.py --backend torch --buckets 131072 --dim 32
"""

from __future__ import annotations

import argparse
import hashlib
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
from common import CATEGORIES, extract_features, read_jsonl, rule_score  # noqa: E402
from generate_synthetic import build_corpus, corpus_stats  # noqa: E402
from metrics import evaluate_predictions, fmt_pct  # noqa: E402


# ---------------------------------------------------------------------------
# Feature hashing (deterministic across processes, unlike Python hash())
# ---------------------------------------------------------------------------

_HASH_CACHE: dict[str, int] = {}


def hash_bucket(feature: str, buckets: int) -> int:
    key = f"{buckets}:{feature}"
    val = _HASH_CACHE.get(key)
    if val is None:
        digest = hashlib.blake2b(feature.encode("utf-8"), digest_size=8).digest()
        val = int.from_bytes(digest, "big") % buckets
        if len(_HASH_CACHE) < 200_000:
            _HASH_CACHE[key] = val
    return val


def featurize(
    text: str, buckets: int, max_feats: int, mask_entities: bool = False
) -> tuple[np.ndarray, np.ndarray]:
    counts = Counter(extract_features(text, mask_entities=mask_entities))
    items = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))[:max_feats]
    if not items:
        return np.zeros(1, dtype=np.int64), np.zeros(1, dtype=np.float32)
    ids = np.fromiter((hash_bucket(f, buckets) for f, _ in items), dtype=np.int64, count=len(items))
    raw = np.fromiter((1.0 + math.log(c) for _, c in items), dtype=np.float32, count=len(items))
    vals = raw / max(float(raw.sum()), 1e-6)
    return ids, vals


def build_bags(
    texts: list[str],
    buckets: int,
    max_feats: int,
    mask_entities: bool = False,
) -> list[tuple[np.ndarray, np.ndarray]]:
    return [featurize(t, buckets, max_feats, mask_entities=mask_entities) for t in texts]


# ---------------------------------------------------------------------------
# NumPy sparse hashed-embedding classifier
# ---------------------------------------------------------------------------

def sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(z, -30.0, 30.0)))


def softmax(logits: np.ndarray) -> np.ndarray:
    z = logits - logits.max(axis=1, keepdims=True)
    e = np.exp(z)
    return e / e.sum(axis=1, keepdims=True)


class NumpyTinyModel:
    def __init__(
        self,
        buckets: int,
        dim: int,
        hidden: int,
        n_classes: int,
        seed: int = 0,
    ):
        rng = np.random.default_rng(seed)
        self.buckets = buckets
        self.dim = dim
        self.hidden = hidden
        self.n_classes = n_classes
        self.E = (rng.standard_normal((buckets, dim)) * 0.05).astype(np.float32)
        self.W_h = (rng.standard_normal((dim, hidden)) * math.sqrt(2.0 / (dim + hidden))).astype(np.float32)
        self.b_h = np.zeros(hidden, dtype=np.float32)
        self.w_s = (rng.standard_normal(hidden) * 0.05).astype(np.float32)
        self.b_s = np.float32(0.0)
        self.W_c = (rng.standard_normal((hidden, n_classes)) * 0.05).astype(np.float32)
        self.b_c = np.zeros(n_classes, dtype=np.float32)

    def param_count(self) -> int:
        return int(
            self.buckets * self.dim
            + self.dim * self.hidden + self.hidden
            + self.hidden + 1
            + self.hidden * self.n_classes + self.n_classes
        )

    def state_dict(self) -> dict[str, np.ndarray]:
        return {
            "E": self.E, "W_h": self.W_h, "b_h": self.b_h,
            "w_s": self.w_s, "b_s": np.array([self.b_s], dtype=np.float32),
            "W_c": self.W_c, "b_c": self.b_c,
        }

    def load_state(self, state: dict[str, np.ndarray]) -> None:
        self.E = state["E"].copy()
        self.W_h = state["W_h"].copy()
        self.b_h = state["b_h"].copy()
        self.w_s = state["w_s"].copy()
        self.b_s = np.float32(state["b_s"][0]) if np.ndim(state["b_s"]) else np.float32(state["b_s"])
        self.W_c = state["W_c"].copy()
        self.b_c = state["b_c"].copy()

    @staticmethod
    def collate(bags: list[tuple[np.ndarray, np.ndarray]], idxs: np.ndarray):
        ids = [bags[i][0] for i in idxs]
        vals = [bags[i][1] for i in idxs]
        lengths = np.array([len(x) for x in ids], dtype=np.int64)
        flat_ids = np.concatenate(ids)
        flat_vals = np.concatenate(vals)
        row_idx = np.repeat(np.arange(len(idxs), dtype=np.int64), lengths)
        offsets = np.concatenate(([0], np.cumsum(lengths)[:-1])).astype(np.int64)
        weights = np.add.reduceat(flat_vals, offsets)
        return flat_ids, flat_vals, row_idx, offsets, weights.astype(np.float32)

    def forward_batch(self, collated):
        flat_ids, flat_vals, row_idx, offsets, weights = collated
        contrib = self.E[flat_ids] * flat_vals[:, None]
        sums = np.add.reduceat(contrib, offsets, axis=0)
        h = sums / weights[:, None]
        pre = h @ self.W_h + self.b_h
        hid = np.tanh(pre)
        spam_logits = hid @ self.w_s + self.b_s
        cat_logits = hid @ self.W_c + self.b_c
        cache = (flat_ids, flat_vals, row_idx, offsets, weights, h, hid)
        return spam_logits, cat_logits, cache

    def predict_bags(self, bags: list[tuple[np.ndarray, np.ndarray]], batch_size: int = 256):
        spam_scores: list[float] = []
        cat_preds: list[int] = []
        for start in range(0, len(bags), batch_size):
            idxs = np.arange(start, min(start + batch_size, len(bags)))
            collated = self.collate(bags, idxs)
            sl, cl, _ = self.forward_batch(collated)
            spam_scores.extend(sl.tolist())
            cat_preds.extend(np.argmax(cl, axis=1).tolist())
        return np.array(spam_scores, dtype=np.float32), np.array(cat_preds, dtype=np.int64)

    def predict_one(self, ids: np.ndarray, vals: np.ndarray) -> tuple[str, str, float]:
        weights = np.array([max(float(vals.sum()), 1e-6)], dtype=np.float32)
        collated = (
            ids,
            vals,
            np.zeros(len(ids), dtype=np.int64),
            np.zeros(1, dtype=np.int64),
            weights,
        )
        sl, cl, _ = self.forward_batch(collated)
        score = float(sl[0])
        return ("spam" if score >= 0.0 else "ham"), int(np.argmax(cl[0])), score


def train_numpy(
    model: NumpyTinyModel,
    train_bags,
    y_spam,
    y_cat,
    sw_spam,
    sw_cat,
    val_bags,
    y_val_spam,
    y_val_cat,
    *,
    epochs: int = 25,
    batch_size: int = 64,
    lr: float = 0.005,
    l2: float = 1e-4,
    cat_lambda: float = 0.7,
    seed: int = 0,
    verbose: bool = True,
) -> dict:
    rng = np.random.default_rng(seed)
    n = len(train_bags)
    n_classes = model.n_classes

    params = [model.W_h, model.b_h, model.w_s, model.W_c, model.b_c]
    ms = [np.zeros_like(p) for p in params]
    vs = [np.zeros_like(p) for p in params]
    b_s_scalar = float(model.b_s)
    m_bs = v_bs = 0.0
    mE = np.zeros_like(model.E)
    vE = np.zeros_like(model.E)
    beta1, beta2, eps = 0.9, 0.999, 1e-8
    step = 0
    best_state = model.state_dict()
    best_score = -1.0
    history = []

    for epoch in range(epochs):
        perm = rng.permutation(n)
        epoch_loss = 0.0
        for start in range(0, n, batch_size):
            idx = perm[start:start + batch_size]
            b = len(idx)
            collated = model.collate(train_bags, idx)
            spam_logits, cat_logits, cache = model.forward_batch(collated)
            flat_ids, flat_vals, row_idx, offsets, weights, h, hid = cache
            p = sigmoid(spam_logits)
            yb = y_spam[idx]
            wb = sw_spam[idx]
            loss_spam = float(np.mean(
                -(yb * np.log(p + 1e-7) + (1 - yb) * np.log(1 - p + 1e-7)) * wb
            ))
            probs = softmax(cat_logits)
            target = np.zeros_like(probs)
            target[np.arange(b), y_cat[idx]] = 1.0
            wc = sw_cat[idx][:, None]
            loss_cat = float(np.mean(-np.sum(target * np.log(probs + 1e-7), axis=1) * wc[:, 0]))
            epoch_loss += loss_spam + cat_lambda * loss_cat

            err_s = ((p - yb) * wb / b).astype(np.float32)
            err_c = ((probs - target) * wc * (cat_lambda / b)).astype(np.float32)

            grad_ws = hid.T @ err_s + l2 * model.w_s
            grad_bs = float(err_s.sum())
            grad_Wc = hid.T @ err_c + l2 * model.W_c
            grad_bc = err_c.sum(axis=0)
            d_hid = err_s[:, None] * model.w_s[None, :] + err_c @ model.W_c.T
            d_pre = (d_hid * (1.0 - hid * hid)).astype(np.float32)
            grad_Wh = h.T @ d_pre + l2 * model.W_h
            grad_bh = d_pre.sum(axis=0)
            d_h = d_pre @ model.W_h.T
            d_sums = d_h / weights[:, None]
            contrib = (d_sums[row_idx] * flat_vals[:, None]).astype(np.float32)

            step += 1
            # Sparse Adam update for embedding table (only touched buckets).
            uniq, inv = np.unique(flat_ids, return_inverse=True)
            gE = np.zeros((len(uniq), model.dim), dtype=np.float32)
            np.add.at(gE, inv, contrib)
            gE += l2 * model.E[uniq]
            mE[uniq] = beta1 * mE[uniq] + (1 - beta1) * gE
            vE[uniq] = beta2 * vE[uniq] + (1 - beta2) * (gE * gE)
            mhat_E = mE[uniq] / (1 - beta1 ** step)
            vhat_E = vE[uniq] / (1 - beta2 ** step)
            model.E[uniq] -= lr * mhat_E / (np.sqrt(vhat_E) + eps)

            # Dense head updates.
            grads = [grad_Wh, grad_bh, grad_ws, grad_Wc, grad_bc]
            for i, (param, grad) in enumerate(zip(params, grads)):
                ms[i] = beta1 * ms[i] + (1 - beta1) * grad
                vs[i] = beta2 * vs[i] + (1 - beta2) * (grad * grad)
                mhat = ms[i] / (1 - beta1 ** step)
                vhat = vs[i] / (1 - beta2 ** step)
                param -= lr * mhat / (np.sqrt(vhat) + eps)
            m_bs = beta1 * m_bs + (1 - beta1) * grad_bs
            v_bs = beta2 * v_bs + (1 - beta2) * grad_bs * grad_bs
            b_s_scalar -= lr * (m_bs / (1 - beta1 ** step)) / (math.sqrt(v_bs / (1 - beta2 ** step)) + eps)
            model.b_s = np.float32(b_s_scalar)

        if (epoch + 1) % 3 == 0 or epoch == epochs - 1:
            val_scores, val_cat = model.predict_bags(val_bags)
            val_spam = (val_scores >= 0.0).astype(np.float32)
            tp = float(np.sum((val_spam == 1) & (y_val_spam == 1)))
            fp = float(np.sum((val_spam == 1) & (y_val_spam == 0)))
            fn = float(np.sum((val_spam == 0) & (y_val_spam == 1)))
            f1 = 2 * tp / (2 * tp + fp + fn) if (2 * tp + fp + fn) else 0.0
            cat_acc = float(np.mean(val_cat == y_val_cat))
            score = f1 + 0.25 * cat_acc - 0.002 * fp
            history.append({
                "epoch": epoch + 1,
                "train_loss": round(epoch_loss / max(1, math.ceil(n / batch_size)), 4),
                "val_spam_f1": round(f1, 4),
                "val_cat_acc": round(cat_acc, 4),
                "val_fp": int(fp),
            })
            if verbose:
                print(
                    f"  epoch {epoch+1:2d} loss={history[-1]['train_loss']:.4f} "
                    f"val_spam_f1={f1:.3f} val_cat_acc={cat_acc:.3f} val_fp={int(fp)}"
                )
            if score > best_score:
                best_score = score
                best_state = {k: v.copy() for k, v in model.state_dict().items()}
    if best_score >= 0:
        model.load_state(best_state)
    return {"history": history, "best_val_score": best_score}


# ---------------------------------------------------------------------------
# Optional PyTorch backend (compact EmbeddingBag + MLP)
# ---------------------------------------------------------------------------

def torch_available() -> tuple[bool, str]:
    try:
        import torch  # type: ignore
        cuda = bool(torch.cuda.is_available())
        info = f"torch {torch.__version__} (cuda={cuda}"
        if cuda:
            info += f", device={torch.cuda.get_device_name(0)}"
        info += ")"
        return True, info
    except Exception as exc:
        return False, f"torch unavailable ({type(exc).__name__}: {exc})"


def train_torch(
    *,
    train_bags,
    y_spam,
    y_cat,
    sw_spam,
    sw_cat,
    val_bags,
    y_val_spam,
    y_val_cat,
    test_bags,
    probe_bags,
    buckets: int,
    dim: int,
    hidden: int,
    epochs: int,
    batch_size: int,
    lr: float,
    seed: int,
    classes: list[str],
    out_model_dir: Path,
):
    import torch  # type: ignore
    import torch.nn as nn  # type: ignore

    torch.manual_seed(seed)
    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    print(f"Torch backend: device={device}")

    class TorchTiny(nn.Module):
        def __init__(self):
            super().__init__()
            self.emb = nn.EmbeddingBag(buckets, dim, mode="sum", include_last_offset=True)
            nn.init.normal_(self.emb.weight, std=0.05)
            self.fc = nn.Sequential(nn.Linear(dim, hidden), nn.Tanh())
            self.spam_head = nn.Linear(hidden, 1)
            self.cat_head = nn.Linear(hidden, len(classes))

        def forward(self, flat_ids, flat_vals, offsets):
            # EmbeddingBag sum weighted by feature values via per-sample scaling is
            # approximated by scaling embeddings in a small loop-free trick:
            # EmbeddingBag doesn't accept per-index weights, so we multiply
            # afterwards using a custom sum over the bag.  For clarity/simplicity
            # we use fixed unit weights here and normalise by bag length.
            padded = self.emb(flat_ids, offsets)
            norms = torch.clamp(offsets[1:] - offsets[:-1], min=1).float().unsqueeze(1)
            h = padded / norms
            hid = self.fc(h)
            return self.spam_head(hid).squeeze(-1), self.cat_head(hid)

    def collate_torch(bags, idxs):
        ids = np.concatenate([bags[i][0] for i in idxs]).astype(np.int64)
        vals = np.concatenate([bags[i][1] for i in idxs]).astype(np.float32)
        counts = np.array([len(bags[i][0]) for i in idxs], dtype=np.int64)
        offsets = np.concatenate(([0], np.cumsum(counts))).astype(np.int64)
        # Weighted embedding bag: replicate the weights in a tiny average by
        # scaling the embedding rows is not supported by EmbeddingBag, so use
        # unit weights (values discarded) for this optional backend.
        return (
            torch.as_tensor(ids, device=device),
            torch.as_tensor(vals, device=device),
            torch.as_tensor(offsets, device=device),
        )

    model = TorchTiny().to(device)
    opt = torch.optim.Adam(model.parameters(), lr=lr)
    bce = nn.BCEWithLogitsLoss(reduction="none")
    ce = nn.CrossEntropyLoss(reduction="none")
    rng = np.random.default_rng(seed)
    n = len(train_bags)
    best_state = None
    best_score = -1.0

    def predict(bags):
        model.eval()
        scores = []
        cats = []
        with torch.no_grad():
            for start in range(0, len(bags), 256):
                idxs = np.arange(start, min(start + 256, len(bags)))
                ids, vals, offsets = collate_torch(bags, idxs)
                sl, cl = model(ids, vals, offsets)
                scores.extend(sl.cpu().numpy().tolist())
                cats.extend(cl.argmax(dim=1).cpu().numpy().tolist())
        model.train()
        return np.array(scores, dtype=np.float32), np.array(cats, dtype=np.int64)

    for epoch in range(epochs):
        perm = rng.permutation(n)
        for start in range(0, n, batch_size):
            idx = perm[start:start + batch_size]
            ids, vals, offsets = collate_torch(train_bags, idx)
            sl, cl = model(ids, vals, offsets)
            ys = torch.as_tensor(y_spam[idx], device=device)
            ws = torch.as_tensor(sw_spam[idx], device=device)
            yc = torch.as_tensor(y_cat[idx], device=device)
            wc = torch.as_tensor(sw_cat[idx], device=device)
            loss = (bce(sl, ys) * ws).mean() + 0.7 * (ce(cl, yc) * wc).mean()
            opt.zero_grad()
            loss.backward()
            opt.step()
        if (epoch + 1) % 3 == 0 or epoch == epochs - 1:
            vs_, vc_ = predict(val_bags)
            vspam = (vs_ >= 0.0).astype(np.float32)
            tp = float(np.sum((vspam == 1) & (y_val_spam == 1)))
            fp = float(np.sum((vspam == 1) & (y_val_spam == 0)))
            fn = float(np.sum((vspam == 0) & (y_val_spam == 1)))
            f1 = 2 * tp / (2 * tp + fp + fn) if (2 * tp + fp + fn) else 0.0
            acc = float(np.mean(vc_ == y_val_cat))
            score = f1 + 0.25 * acc - 0.002 * fp
            print(f"  torch epoch {epoch+1:2d} val_spam_f1={f1:.3f} val_cat_acc={acc:.3f} val_fp={int(fp)}")
            if score > best_score:
                best_score = score
                best_state = {k: v.detach().cpu().clone() for k, v in model.state_dict().items()}
    if best_state is not None:
        model.load_state_dict(best_state)
    test_scores, test_cat_idx = predict(test_bags)
    probe_scores, probe_cat_idx = predict(probe_bags)
    out_model_dir.mkdir(parents=True, exist_ok=True)
    torch_path = out_model_dir / "tiny_torch_embag_mlp.pt"
    torch.save(model.state_dict(), torch_path)
    params = sum(p.numel() for p in model.parameters())
    return {
        "test_scores": test_scores,
        "test_cat_idx": test_cat_idx,
        "probe_scores": probe_scores,
        "probe_cat_idx": probe_cat_idx,
        "model_path": torch_path,
        "params": params,
        "artifact_bytes": torch_path.stat().st_size,
        "history": [],
        "device": str(device),
    }


# ---------------------------------------------------------------------------
# Reporting
# ---------------------------------------------------------------------------

def build_report(
    *,
    backend_desc: str,
    rows: list[dict],
    train_rows: list[dict],
    test_rows: list[dict],
    model: dict,
    test_ev: dict,
    probe_ev: dict,
    test_pred: list[str],
    test_cat: list[str],
    probe_pred: list[str],
    probe_cat: list[str],
    history: list[dict],
    latency_ms: dict,
    elapsed_train: float,
) -> str:
    lines: list[str] = []
    lines.append("# EZcall tiny hashed-embedding classifier report")
    lines.append("")
    lines.append(
        "Compact on-device candidate: hashed word/char n-gram bag -> embedding bag "
        "(weighted mean) -> tanh hidden layer -> shared spam head + 9-way category head. "
        "Trained on the template-disjoint train split; evaluated on held-out test + "
        "handcrafted adversarial probes (never trained on)."
    )
    lines.append("")
    lines.append("## Environment and model")
    lines.append("")
    lines.append(f"- Backend: {backend_desc}")
    lines.append(f"- Parameters: **{model['params']:,}** | artifact: **{model['artifact_bytes']:,} bytes** "
                 f"({model['artifact_bytes'] / 1024:.1f} KiB) | int8 weight estimate: **~{model['int8_bytes']:,} bytes**")
    lines.append(f"- Architecture config: buckets={model['buckets']}, dim={model['dim']}, hidden={model['hidden']}, "
                 f"max_features_per_doc={model['max_feats']}, mask_entities={model.get('mask_entities', False)}, classes={len(CATEGORIES)}")
    lines.append(f"- Dataset: {len(rows)} rows, train={len(train_rows)}, test={len(test_rows)}; "
                 f"categories={corpus_stats(rows)['categories']}")
    lines.append(f"- Training time: {elapsed_train:.2f} s; history (val checkpoints): {history}")
    lines.append(f"- Python single-message latency: mean {latency_ms['mean']:.4f} ms, "
                 f"p50 {latency_ms['p50']:.4f} ms, p95 {latency_ms['p95']:.4f} ms")
    lines.append("")
    lines.append("## Held-out test results")
    lines.append("")
    sm = test_ev["spam"]
    lines.append(
        f"- Spam: Precision {fmt_pct(sm['precision'])} | Recall {fmt_pct(sm['recall'])} | "
        f"F1 {fmt_pct(sm['f1'])} | Accuracy {fmt_pct(sm['accuracy'])} | "
        f"TP={sm['tp']} FP={sm['fp']} FN={sm['fn']} TN={sm['tn']}"
    )
    lines.append(
        f"- Safety: OTP/bank ham false positives **{test_ev['otp_bank_fp']} / {test_ev['otp_bank_ham_total']}** | "
        f"hard-negative FP **{test_ev['hard_negative_fp']} / {test_ev['hard_negative_total']}** | "
        f"ham FP by category: {test_ev.get('ham_fp_by_category') or '{}'}"
    )
    cat = test_ev["category"]
    lines.append(f"- Category: accuracy {fmt_pct(cat['accuracy'])}, macro-F1 {fmt_pct(cat['macro_f1'])}")
    lines.append("")
    lines.append("### Test spam confusion matrix")
    lines.append("")
    lines.append("| gold \\ pred | ham | spam |")
    lines.append("|---|---:|---:|")
    lines.append(f"| ham | {sm['tn']} | {sm['fp']} |")
    lines.append(f"| spam | {sm['fn']} | {sm['tp']} |")
    lines.append("")
    lines.append("### Per-category metrics (held-out test)")
    lines.append("")
    lines.append("| category | precision | recall | F1 | support |")
    lines.append("|---|---:|---:|---:|---:|")
    for cat_name in CATEGORIES:
        c = cat["per_category"][cat_name]
        lines.append(
            f"| {cat_name} | {fmt_pct(c['precision'])} | {fmt_pct(c['recall'])} | "
            f"{fmt_pct(c['f1'])} | {c['support']} |"
        )
    lines.append("")
    lines.append("### Category confusion matrix (rows=gold, cols=pred)")
    lines.append("")
    conf = test_ev["category_confusion"]
    lines.append("| gold \\ pred | " + " | ".join(CATEGORIES) + " |")
    lines.append("|---|" + "---:|" * len(CATEGORIES))
    for gold in CATEGORIES:
        lines.append(f"| {gold} | " + " | ".join(str(conf[gold][p]) for p in CATEGORIES) + " |")
    lines.append("")
    lines.append("## Adversarial probes (OTP/bank hard negatives + smishing)")
    lines.append("")
    pm = probe_ev["spam"]
    lines.append(
        f"- Spam: Precision {fmt_pct(pm['precision'])} | Recall {fmt_pct(pm['recall'])} | "
        f"F1 {fmt_pct(pm['f1'])} | Accuracy {fmt_pct(pm['accuracy'])} | "
        f"TP={pm['tp']} FP={pm['fp']} FN={pm['fn']} TN={pm['tn']}"
    )
    lines.append(
        f"- Safety: OTP/bank ham false positives **{probe_ev['otp_bank_fp']} / {probe_ev['otp_bank_ham_total']}** | "
        f"hard-negative FP **{probe_ev['hard_negative_fp']} / {probe_ev['hard_negative_total']}**"
    )
    lines.append(f"- Probe category accuracy: {fmt_pct(probe_ev['category']['accuracy'])}")
    misses = [
        f"{p['id']} true={p['label']} pred={pred} cat={catp}"
        for p, pred, catp in zip(PROBES, probe_pred, probe_cat)
        if pred != p["label"]
    ]
    lines.append("- Probe misses: " + ("; ".join(misses) if misses else "none"))
    lines.append("")
    lines.append("## Deployment notes")
    lines.append("")
    lines.append("- Export path: fold the hashed feature lookup + embedding bag + MLP into ONNX (Gather + ReduceMean/Add + Gemm) or TFLite; see `scripts/evaluate_onnx.py` and `README.md`.")
    lines.append("- The hash vocabulary is implicit, so no large vocabulary file is needed on-device; only vocabulary constants/hash function and weights.")
    lines.append("- Template-disjoint category accuracy is intentionally hard (unseen phrasings); deploy with rules/cascade and gate category changes behind confidence or an optional LLM escalation.")
    lines.append("")
    return "\n".join(lines)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", action="append", help="Input JSONL (repeatable). Default: deterministic in-memory corpus.")
    parser.add_argument("--n", type=int, default=3000)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--buckets", type=int, default=32768)
    parser.add_argument("--dim", type=int, default=32)
    parser.add_argument("--hidden", type=int, default=32)
    parser.add_argument("--max-feats", type=int, default=160)
    parser.add_argument("--epochs", type=int, default=25)
    parser.add_argument("--batch-size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=0.005)
    parser.add_argument("--l2", type=float, default=0.001)
    parser.add_argument("--cat-lambda", type=float, default=0.7)
    parser.add_argument("--mask-entities", action="store_true",
                        help="Mask URLs and phone/card tokens in features (helps topic generalisation)")
    parser.add_argument("--backend", choices=["auto", "numpy", "torch"], default="auto")
    parser.add_argument("--out-report", default=str(SCRIPT_DIR.parent / "results" / "tiny_classifier_report.md"))
    parser.add_argument("--out-model-dir", default=str(SCRIPT_DIR.parent / "models"))
    args = parser.parse_args(argv)

    np.random.seed(0)
    if args.data:
        rows: list[dict] = []
        for p in args.data:
            rows.extend(read_jsonl(p))
    else:
        rows = build_corpus(args.n, seed=args.seed, profile="full")
    train_rows = [r for r in rows if r["split"] == "train"]
    val_rows = [r for r in rows if r["split"] == "val"]
    test_rows = [r for r in rows if r["split"] == "test"]
    if not train_rows or not test_rows:
        raise SystemExit("Need non-empty template-disjoint train and test splits")

    torch_ok, torch_info = torch_available()
    print(f"PyTorch availability: {torch_info}")
    backend = args.backend
    if backend == "auto":
        backend = "torch" if torch_ok else "numpy"
    if backend == "torch" and not torch_ok:
        print("Requested torch backend unavailable; falling back to pure-NumPy backend.")
        backend = "numpy"

    classes = list(CATEGORIES)
    cat_to_idx = {c: i for i, c in enumerate(classes)}

    train_bags = build_bags([r["text"] for r in train_rows], args.buckets, args.max_feats, args.mask_entities)
    val_bags = build_bags([r["text"] for r in val_rows], args.buckets, args.max_feats, args.mask_entities)
    test_bags = build_bags([r["text"] for r in test_rows], args.buckets, args.max_feats, args.mask_entities)
    probe_bags = build_bags([p["text"] for p in PROBES], args.buckets, args.max_feats, args.mask_entities)

    y_spam = np.array([1.0 if r["label"] == "spam" else 0.0 for r in train_rows], dtype=np.float32)
    y_cat = np.array([cat_to_idx[r["category"]] for r in train_rows], dtype=np.int64)
    y_val_spam = np.array([1.0 if r["label"] == "spam" else 0.0 for r in val_rows], dtype=np.float32)
    y_val_cat = np.array([cat_to_idx[r["category"]] for r in val_rows], dtype=np.int64)
    n_spam = float(y_spam.sum())
    n_ham = float(len(y_spam) - n_spam)
    sw_spam = np.where(
        y_spam == 1.0,
        len(y_spam) / (2.0 * max(n_spam, 1.0)),
        len(y_spam) / (2.0 * max(n_ham, 1.0)),
    ).astype(np.float32)
    cat_counts = Counter(y_cat.tolist())
    class_sw = np.array(
        [len(train_rows) / (len(classes) * max(cat_counts.get(i, 0), 1)) for i in range(len(classes))],
        dtype=np.float32,
    )
    sw_cat = class_sw[y_cat]

    t0 = time.perf_counter()
    if backend == "torch":
        res = train_torch(
            train_bags=train_bags, y_spam=y_spam, y_cat=y_cat, sw_spam=sw_spam, sw_cat=sw_cat,
            val_bags=val_bags, y_val_spam=y_val_spam, y_val_cat=y_val_cat,
            test_bags=test_bags, probe_bags=probe_bags,
            buckets=args.buckets, dim=args.dim, hidden=args.hidden, epochs=args.epochs,
            batch_size=args.batch_size, lr=args.lr, seed=args.seed, classes=classes,
            out_model_dir=Path(args.out_model_dir),
        )
        elapsed_train = time.perf_counter() - t0
        test_scores = res["test_scores"]
        test_cat_idx = res["test_cat_idx"]
        probe_scores = res["probe_scores"]
        probe_cat_idx = res["probe_cat_idx"]
        test_pred = ["spam" if s >= 0.0 else "ham" for s in test_scores]
        test_cat = [classes[int(i)] for i in test_cat_idx]
        probe_pred = ["spam" if s >= 0.0 else "ham" for s in probe_scores]
        probe_cat = [classes[int(i)] for i in probe_cat_idx]
        params = int(res["params"])
        artifact_bytes = int(res["artifact_bytes"])
        int8_bytes = params + 0  # weights only; hash function implicit
        history = res["history"]
        backend_desc = f"PyTorch {torch_info}, device={res['device']}"
        latency_ms = {"mean": 0.0, "p50": 0.0, "p95": 0.0}
    else:
        model = NumpyTinyModel(args.buckets, args.dim, args.hidden, len(classes), seed=0)
        print(
            f"Training pure-NumPy hashed-embedding model: params={model.param_count():,} "
            f"buckets={args.buckets} dim={args.dim} hidden={args.hidden}"
        )
        info = train_numpy(
            model, train_bags, y_spam, y_cat, sw_spam, sw_cat,
            val_bags, y_val_spam, y_val_cat,
            epochs=args.epochs, batch_size=args.batch_size, lr=args.lr,
            l2=args.l2, cat_lambda=args.cat_lambda,
            seed=0, verbose=True,
        )
        elapsed_train = time.perf_counter() - t0
        test_scores, test_cat_idx = model.predict_bags(test_bags)
        probe_scores, probe_cat_idx = model.predict_bags(probe_bags)
        test_pred = ["spam" if s >= 0.0 else "ham" for s in test_scores]
        test_cat = [classes[int(i)] for i in test_cat_idx]
        probe_pred = ["spam" if s >= 0.0 else "ham" for s in probe_scores]
        probe_cat = [classes[int(i)] for i in probe_cat_idx]
        params = model.param_count()
        # Save artifact (gitignored models/).
        model_dir = Path(args.out_model_dir)
        model_dir.mkdir(parents=True, exist_ok=True)
        model_path = model_dir / "tiny_hash_mlp.npz"
        np.savez_compressed(
            model_path,
            E=model.E.astype(np.float32),
            W_h=model.W_h.astype(np.float32),
            b_h=model.b_h.astype(np.float32),
            w_s=model.w_s.astype(np.float32),
            b_s=np.array([model.b_s], dtype=np.float32),
            W_c=model.W_c.astype(np.float32),
            b_c=model.b_c.astype(np.float32),
            meta_json=np.array(json.dumps({
                "buckets": args.buckets, "dim": args.dim, "hidden": args.hidden,
                "classes": classes, "max_feats": args.max_feats,
            })),
        )
        artifact_bytes = model_path.stat().st_size
        int8_bytes = params + len(json.dumps({"buckets": args.buckets, "classes": classes}))
        history = info["history"]
        backend_desc = f"pure NumPy fallback ({torch_info})"

        # Single-message latency measurement.
        lat_samples: list[float] = []
        test_bag_text = [(r, b) for r, b in zip(test_rows[:200], test_bags[:200])]
        for _ in range(3):
            for r, bag in test_bag_text:
                s = time.perf_counter()
                ids, vals = featurize(r["text"], args.buckets, args.max_feats, args.mask_entities)
                model.predict_one(ids, vals)
                lat_samples.append((time.perf_counter() - s) * 1000.0)
        lat_samples.sort()
        latency_ms = {
            "mean": float(np.mean(lat_samples)),
            "p50": float(np.percentile(lat_samples, 50)),
            "p95": float(np.percentile(lat_samples, 95)),
        }

    test_ev = evaluate_predictions(test_rows, test_pred, test_cat, CATEGORIES)
    probe_ev = evaluate_predictions(PROBES, probe_pred, probe_cat, CATEGORIES)

    model_meta = {
        "params": params,
        "artifact_bytes": artifact_bytes,
        "int8_bytes": int8_bytes,
        "buckets": args.buckets,
        "dim": args.dim,
        "hidden": args.hidden,
        "max_feats": args.max_feats,
        "mask_entities": args.mask_entities,
    }
    report = build_report(
        backend_desc=backend_desc,
        rows=rows,
        train_rows=train_rows,
        test_rows=test_rows,
        model=model_meta,
        test_ev=test_ev,
        probe_ev=probe_ev,
        test_pred=test_pred,
        test_cat=test_cat,
        probe_pred=probe_pred,
        probe_cat=probe_cat,
        history=history,
        latency_ms=latency_ms,
        elapsed_train=elapsed_train,
    )
    out_report = Path(args.out_report)
    out_report.parent.mkdir(parents=True, exist_ok=True)
    out_report.write_text(report + "\n", encoding="utf-8")

    sm = test_ev["spam"]
    pm = probe_ev["spam"]
    print(
        f"TINY test: P={fmt_pct(sm['precision'])} R={fmt_pct(sm['recall'])} F1={fmt_pct(sm['f1'])} "
        f"FP={sm['fp']} FN={sm['fn']}; OTP/bank FP={test_ev['otp_bank_fp']}/{test_ev['otp_bank_ham_total']} "
        f"hardneg FP={test_ev['hard_negative_fp']}/{test_ev['hard_negative_total']}"
    )
    print(
        f"TINY probes: P={fmt_pct(pm['precision'])} R={fmt_pct(pm['recall'])} F1={fmt_pct(pm['f1'])} "
        f"FP={pm['fp']} FN={pm['fn']}; OTP/bank FP={probe_ev['otp_bank_fp']}/{probe_ev['otp_bank_ham_total']}"
    )
    print(
        f"TINY category: acc={fmt_pct(test_ev['category']['accuracy'])} "
        f"macroF1={fmt_pct(test_ev['category']['macro_f1'])}; params={params:,} bytes={artifact_bytes:,} "
        f"train_s={elapsed_train:.2f}"
    )
    print("Saved report:", out_report)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
