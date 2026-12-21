#!/usr/bin/env python3
"""Generate synthetic Persian SMS samples via OMP (non-interactive) + GLM 5.4.

Uses ``omp -p --model <name> --mode json`` (OMP/19.4.9 was inspected with
``omp --help`` and ``omp models list``; available GLM 5.4 identifiers include
``zai/glm-5.4``, ``global.zai.glm-5.4`` and ``us.zai.glm-5.4``).  Credentials
are read from OMP's own auth store; this script never prints or stores keys.

Features:
  * concurrent batch requests (ThreadPoolExecutor)
  * per-call hard timeout and OMP --max-time
  * JSON extraction from plain / fenced responses, schema validation
  * retries on malformed output, de-duplication, PII/link guardrails
  * usage/token/cost aggregation when visible in OMP JSON events
  * robust failure when OMP is missing, unauthenticated, or unreachable
  * writes only under the gitignored ml/data/generated/ by default

Usage:
  python3 scripts/generate_omp.py --dry-run
  python3 scripts/generate_omp.py --total 240 --batch-size 20 --concurrency 4 \
      --model zai/glm-5.4 --out data/generated/omp_glm54_sms.jsonl
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import time
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import CATEGORIES, LABELS, digits_to_ascii, validate_record, write_jsonl  # noqa: E402

DEFAULT_OMP = "/home/sixpath/.local/bin/omp"
DEFAULT_MODEL = "zai/glm-5.4"
MAX_TOTAL_CAP = 500

CATALOG_FOCUS = [
    ("bank", "transactions/balance/transfer alerts, with some promo-looking-but-legitimate hard negatives"),
    ("otp", "bank/service OTP and activation codes; never ask to share codes; include warnings not to share"),
    ("promo", "advertising/promotions and discount spam, varied wording and urgency"),
    ("phishing", "smishing/phishing pretending to be bank, government, operator or delivery"),
    ("delivery", "legitimate delivery notices (ham) and a few fake customs/address smishing (spam)"),
    ("service", "utility, insurance, hospital, school, app service notices; include discount-like hard negatives"),
    ("operator", "mobile operator charge/package/outage/usage notices; include promo-looking hard negatives"),
    ("government", "tax, subsidy, civil registry, social security, municipality notices (legitimate)"),
    ("personal", "friendly personal/family/work SMS; include promo-looking but personal ham hard negatives"),
    ("promo", "more varied promotional spam (loans, followers, gambling, courses, real estate)"),
    ("phishing", "more varied phishing/smishing with suspicious links or OTP/card requests"),
    ("bank", "more bank/transaction/balance variants with Persian/Arabic digits and typo variants"),
]


def omp_path() -> str | None:
    return shutil.which("omp") or (DEFAULT_OMP if Path(DEFAULT_OMP).exists() else None)


def slugify_model(model: str) -> str:
    return re.sub(r"[^a-zA-Z0-9]+", "-", model).strip("-").lower()[:40]


def build_prompt(category_focus: str, focus_desc: str, n: int) -> str:
    return (
        "You are generating synthetic Persian (Farsi) SMS training data for a spam/classification "
        "research dataset. All messages must be fictional synthetic examples; do NOT include real "
        "people, real phone numbers, real card numbers or real URLs. Use masked phone placeholders "
        "like 09********* and masked cards like 6037****1234. For suspicious links use only "
        "https://example.invalid/... ; for legitimate links use only https://example.org/... .\n\n"
        f"Generate exactly {n} diverse Persian SMS messages. Focus category: {category_focus} "
        f"({focus_desc}). You may mix categories naturally, but most rows should fit this focus. "
        "Use natural colloquial/formal Persian SMS style, varied length, and vary digits across "
        "Persian (۰۱۲۳), Arabic-Indic (٠١٢٣) and ASCII digits, ZWNJ spelling, Arabic yeh/kaf and "
        "occasional repeated-letter typos for spam only. Bank/OTP messages must never ask the user "
        "to share an OTP; phishing spam may.\n\n"
        "Return ONLY a JSON array with no markdown and no commentary. Each element must be an object:\n"
        '{"text":"...","label":"spam"|"ham","category":"otp"|"bank"|"promo"|"delivery"|"service"|'
        '"operator"|"government"|"personal"|"phishing","hard_negative":true|false,'
        '"bank":"..."|null,"amount":12345|null}\n'
        "Rules: label spam for promo/phishing and fraudulent delivery; ham for legitimate otp, bank, "
        "delivery, service, operator, government, personal. hard_negative=true for legitimate ham "
        "messages that superficially look promotional (discount/prize/credit words) or that include "
        "links/urgency. category promo/phishing/delivery-spam should have label spam. Return exactly "
        f"{n} unique elements."
    )


# ---------------------------------------------------------------------------
# OMP invocation and response parsing
# ---------------------------------------------------------------------------

def call_omp(
    omp_bin: str,
    model: str,
    prompt: str,
    timeout_s: int,
    max_time_s: int,
    thinking: str = "low",
) -> dict:
    cmd = [
        omp_bin,
        "-p",
        "--model", model,
        "--mode", "json",
        "--no-tools",
        "--no-session",
        "--no-context-files",
        "--no-skills",
        "--no-lsp",
        "--thinking", thinking,
        "--max-time", str(max_time_s),
        prompt,
    ]
    started = time.time()
    try:
        proc = subprocess.run(
            cmd,
            cwd=os.path.join(os.path.sep, "tmp"),
            capture_output=True,
            text=True,
            timeout=timeout_s,
            env=os.environ.copy(),
        )
    except FileNotFoundError:
        return {"ok": False, "error": "omp_not_found", "auth_hint": False, "elapsed": time.time() - started}
    except subprocess.TimeoutExpired:
        return {"ok": False, "error": "timeout", "auth_hint": False, "elapsed": time.time() - started}
    except OSError as exc:
        return {"ok": False, "error": f"os_error:{type(exc).__name__}", "auth_hint": False, "elapsed": time.time() - started}

    elapsed = time.time() - started
    if proc.returncode != 0:
        err_l = (proc.stderr or "").lower()
        auth_hint = any(k in err_l for k in ("unauthor", "not logged in", "auth", "401", "403", "api key", "credential"))
        return {
            "ok": False,
            "error": f"exit_{proc.returncode}",
            "auth_hint": auth_hint,
            "elapsed": elapsed,
        }

    final_text = ""
    usage = {"input": 0, "output": 0, "cacheRead": 0, "cacheWrite": 0, "totalTokens": 0, "cost_usd": 0.0}
    usage_seen = False
    events = 0
    for line in (proc.stdout or "").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            ev = json.loads(line)
        except json.JSONDecodeError:
            continue
        events += 1
        if ev.get("type") != "message_end":
            continue
        msg = ev.get("message") or {}
        if msg.get("role") != "assistant":
            continue
        texts = [c.get("text", "") for c in (msg.get("content") or []) if c.get("type") == "text"]
        if texts:
            final_text = "".join(texts)
        u = msg.get("usage") or {}
        if u:
            usage_seen = True
            usage["input"] += int(u.get("input") or 0)
            usage["output"] += int(u.get("output") or 0)
            usage["cacheRead"] += int(u.get("cacheRead") or 0)
            usage["cacheWrite"] += int(u.get("cacheWrite") or 0)
            usage["totalTokens"] += int(u.get("totalTokens") or 0)
            cost = u.get("cost")
            if isinstance(cost, dict):
                usage["cost_usd"] += float(cost.get("total") or 0.0)
            elif isinstance(cost, (int, float)):
                usage["cost_usd"] += float(cost)

    if not final_text:
        return {"ok": False, "error": f"no_assistant_text(events={events})", "auth_hint": False, "elapsed": elapsed}
    if not usage_seen:
        usage = None
    return {"ok": True, "text": final_text, "usage": usage, "elapsed": elapsed}


def extract_json_array(text: str) -> list | None:
    """Extract a JSON array from a plain/fenced LLM response."""
    cleaned = text.strip()
    # Strip markdown code fences if present.
    fence = re.search(r"```(?:json)?\s*(.*?)```", cleaned, re.DOTALL | re.IGNORECASE)
    if fence:
        cleaned = fence.group(1).strip()
    for candidate in (cleaned,):
        try:
            obj = json.loads(candidate)
            if isinstance(obj, list):
                return obj
            if isinstance(obj, dict) and isinstance(obj.get("samples"), list):
                return obj["samples"]
        except json.JSONDecodeError:
            pass
    # Fallback: slice from first '[' to last ']'.
    start = cleaned.find("[")
    end = cleaned.rfind("]")
    if start != -1 and end > start:
        try:
            obj = json.loads(cleaned[start:end + 1])
            if isinstance(obj, list):
                return obj
        except json.JSONDecodeError:
            return None
    return None


_PHONE_FULL_RE = re.compile(r"(?<!\d)09\d{9}(?!\d)|(?<!\d)\+989\d{9}(?!\d)")
_CARD_FULL_RE = re.compile(r"(?<!\d)\d{16}(?!\d)")
_URL_RE = re.compile(r"https?://[^\s،,]+", re.IGNORECASE)


def guard_and_normalize(raw: dict, *, model: str, index: int, seen_texts: set[str]) -> tuple[dict | None, str | None]:
    if not isinstance(raw, dict):
        return None, "not_object"
    text = raw.get("text")
    if not isinstance(text, str):
        return None, "bad_text"
    text = re.sub(r"\s+", " ", text).strip()
    if not (8 <= len(text) <= 600):
        return None, "text_length"
    label = raw.get("label")
    category = raw.get("category")
    if label not in LABELS:
        return None, "bad_label"
    if category not in CATEGORIES:
        return None, "bad_category"
    # Keep safety-critical topics consistent with their labels.
    if category in ("otp", "bank") and label != "ham":
        return None, "inconsistent_label_category"
    if category in ("promo", "phishing") and label != "spam":
        return None, "inconsistent_label_category"
    ascii_text = digits_to_ascii(text)
    if _PHONE_FULL_RE.search(ascii_text):
        return None, "unmasked_phone"
    if _CARD_FULL_RE.search(ascii_text):
        return None, "unmasked_card"
    for url in _URL_RE.findall(text):
        low = url.lower()
        if "example.invalid" not in low and "example.org" not in low:
            return None, "non_example_url"
    if text in seen_texts:
        return None, "duplicate"
    amount = raw.get("amount")
    if amount is not None and not isinstance(amount, (int, float)):
        # Accept numeric strings but strip separators/spaces.
        if isinstance(amount, str) and re.fullmatch(r"[\d,۰-۹٠-٩]+", amount.strip()):
            ascii_num = amount.translate(str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789"))
            try:
                amount = int(ascii_num.replace(",", ""))
            except ValueError:
                return None, "bad_amount"
        else:
            return None, "bad_amount"
    if amount is not None:
        amount = int(amount)
    bank = raw.get("bank")
    if bank is not None and not isinstance(bank, str):
        return None, "bad_bank"
    hard_negative = bool(raw.get("hard_negative", False)) and label == "ham"
    split_bucket = int.from_bytes(hashlib.blake2b(text.encode("utf-8"), digest_size=2).digest(), "big") % 10
    split = "train" if split_bucket < 7 else ("val" if split_bucket < 8 else "test")
    rec = {
        "id": f"omp-{slugify_model(model)}-{index:05d}",
        "text": text,
        "label": label,
        "category": category,
        "bank": bank if bank and bank.strip() else None,
        "amount": amount,
        "template_id": "omp_generated",
        "split": split,
        "hard_negative": hard_negative,
        "source": f"omp:{model}",
    }
    errs = validate_record(rec)
    if errs:
        return None, ";".join(errs)
    seen_texts.add(text)
    return rec, None


def run_job(
    *,
    omp_bin: str,
    model: str,
    job_idx: int,
    category: str,
    focus_desc: str,
    batch_size: int,
    retries: int,
    timeout_s: int,
    max_time_s: int,
    thinking: str,
    model_lock: threading.Lock,
    seen_texts: set[str],
    accepted_counter: list[int],
    total_cap: int,
) -> dict:
    prompt = build_prompt(category, focus_desc, batch_size)
    stats = {
        "job": job_idx,
        "category_focus": category,
        "requested": batch_size,
        "accepted": 0,
        "attempts": 0,
        "errors": [],
        "usage": {"input": 0, "output": 0, "cacheRead": 0, "cacheWrite": 0, "totalTokens": 0, "cost_usd": 0.0},
        "usage_seen": False,
        "elapsed_s": 0.0,
        "records": [],
    }
    t0 = time.time()
    for attempt in range(retries + 1):
        stats["attempts"] += 1
        result = call_omp(omp_bin, model, prompt, timeout_s, max_time_s, thinking)
        stats["elapsed_s"] = round(time.time() - t0, 2)
        if result.get("usage"):
            stats["usage_seen"] = True
            for k in stats["usage"]:
                stats["usage"][k] += result["usage"][k]
        if not result.get("ok"):
            err = result.get("error", "unknown")
            stats["errors"].append(err)
            if result.get("auth_hint"):
                # Do not retry an auth failure; surface a safe, secret-free marker.
                break
            continue
        arr = extract_json_array(result["text"])
        if arr is None:
            stats["errors"].append("invalid_json")
            continue
        local_records: list[dict] = []
        local_rejects: dict[str, int] = {}
        with model_lock:
            if accepted_counter[0] >= total_cap:
                break
            remaining = total_cap - accepted_counter[0]
            for raw in arr[:max(batch_size, remaining)]:
                rec, err = guard_and_normalize(
                    raw,
                    model=model,
                    index=accepted_counter[0] + len(local_records) + 1,
                    seen_texts=seen_texts,
                )
                if rec is None:
                    local_rejects[err or "reject"] = local_rejects.get(err or "reject", 0) + 1
                    continue
                local_records.append(rec)
                if len(local_records) >= remaining:
                    break
            for rec in local_records:
                accepted_counter[0] += 1
                rec["id"] = f"omp-{slugify_model(model)}-{accepted_counter[0]:05d}"
        stats["records"] = local_records
        stats["accepted"] = len(local_records)
        if local_rejects:
            stats["errors"].append(f"rejected:{dict(local_rejects)}")
        if stats["accepted"] >= batch_size:
            break
        # Slightly under-filled batch is still usable if meaningful; retry only if empty.
        if stats["accepted"] > 0:
            break
        # else retry
    return stats


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model", default=DEFAULT_MODEL, help="OMP model id, e.g. zai/glm-5.4")
    parser.add_argument("--total", type=int, default=200, help="Total samples to request (cap 500)")
    parser.add_argument("--batch-size", type=int, default=5,
                        help="Samples per OMP call (keep small; 20-sample batches exceeded LFM/GLM time budget in testing)")
    parser.add_argument("--concurrency", type=int, default=6)
    parser.add_argument("--retries", type=int, default=1)
    parser.add_argument("--timeout", type=int, default=90, help="Hard subprocess timeout seconds")
    parser.add_argument("--max-time", type=int, default=75, help="OMP --max-time seconds")
    parser.add_argument("--thinking", default="low", choices=["off", "minimal", "low", "medium", "high"],
                        help="OMP --thinking level; 'low' was needed for reliable batch latency")
    parser.add_argument("--out", default=str(SCRIPT_DIR.parent / "data" / "generated" / "omp_glm54_sms.jsonl"))
    parser.add_argument("--summary", default=None, help="Run summary JSON (default next to --out)")
    parser.add_argument("--dry-run", action="store_true", help="Print planned jobs and exit without calling OMP")
    args = parser.parse_args(argv)

    if not (1 <= args.total <= MAX_TOTAL_CAP):
        raise SystemExit(f"--total must be between 1 and {MAX_TOTAL_CAP} (capped for this research run)")
    if args.batch_size < 1 or args.concurrency < 1:
        raise SystemExit("--batch-size and --concurrency must be positive")
    if args.retries < 0:
        raise SystemExit("--retries must be >= 0")

    n_jobs = max(1, (args.total + args.batch_size - 1) // args.batch_size)
    jobs = []
    for j in range(n_jobs):
        cat, desc = CATALOG_FOCUS[j % len(CATALOG_FOCUS)]
        jobs.append({"job": j + 1, "category_focus": cat, "focus": desc, "requested": args.batch_size})

    out_path = Path(args.out)
    summary_path = Path(args.summary) if args.summary else out_path.with_name(out_path.stem + "_run_summary.json")

    if args.dry_run:
        info = {
            "dry_run": True,
            "omp": omp_path(),
            "model": args.model,
            "total": args.total,
            "batch_size": args.batch_size,
            "n_jobs": n_jobs,
            "concurrency": args.concurrency,
            "out": str(out_path),
            "summary": str(summary_path),
            "jobs": jobs,
        }
        print(json.dumps(info, ensure_ascii=False, indent=2))
        return 0

    omp_bin = omp_path()
    if not omp_bin:
        print(json.dumps({"ok": False, "error": "omp_not_found"}, ensure_ascii=False))
        return 2

    model_lock = threading.Lock()
    seen_texts: set[str] = set()
    accepted_counter = [0]
    job_stats: list[dict] = []
    started = time.time()

    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        futures = {
            pool.submit(
                run_job,
                omp_bin=omp_bin,
                model=args.model,
                job_idx=job["job"],
                category=job["category_focus"],
                focus_desc=job["focus"],
                batch_size=args.batch_size,
                retries=args.retries,
                timeout_s=args.timeout,
                max_time_s=args.max_time,
                thinking=args.thinking,
                model_lock=model_lock,
                seen_texts=seen_texts,
                accepted_counter=accepted_counter,
                total_cap=args.total,
            ): job
            for job in jobs
        }
        for fut in as_completed(futures):
            try:
                st = fut.result()
            except Exception as exc:  # defensive: worker should not raise
                st = {"job": futures[fut]["job"], "accepted": 0, "errors": [f"worker:{type(exc).__name__}"], "records": []}
            job_stats.append(st)
            # Persist progressively so a timeout/kill does not lose accepted samples.
            records_so_far = []
            for s in sorted(job_stats, key=lambda x: x.get("job", 0)):
                records_so_far.extend(s.get("records") or [])
            write_jsonl(out_path, records_so_far)

    # Final merged records (ordered by accepted id).
    records = []
    for s in sorted(job_stats, key=lambda x: x.get("job", 0)):
        records.extend(s.get("records") or [])
    records.sort(key=lambda r: r["id"])
    written = write_jsonl(out_path, records) if records else 0

    total_usage = {"input": 0, "output": 0, "cacheRead": 0, "cacheWrite": 0, "totalTokens": 0, "cost_usd": 0.0}
    usage_seen = False
    for s in job_stats:
        if s.get("usage_seen"):
            usage_seen = True
            for k in total_usage:
                total_usage[k] += (s.get("usage") or {}).get(k, 0)
    errors = [e for s in job_stats for e in s.get("errors", [])]
    auth_failure = any("auth" in e or "credential" in e for e in errors)
    summary = {
        "ok": written > 0,
        "model": args.model,
        "omp": omp_bin,
        "requested_total": args.total,
        "accepted_total": written,
        "jobs": n_jobs,
        "jobs_with_data": sum(1 for s in job_stats if s.get("accepted", 0) > 0),
        "concurrency": args.concurrency,
        "out": str(out_path),
        "usage_seen": usage_seen,
        "usage_total": total_usage if usage_seen else None,
        "auth_failure_hint": auth_failure,
        "elapsed_s": round(time.time() - started, 2),
        "errors": errors,
        "job_details": [
            {k: v for k, v in s.items() if k != "records"}
            for s in sorted(job_stats, key=lambda x: x.get("job", 0))
        ],
    }
    summary_path.parent.mkdir(parents=True, exist_ok=True)
    summary_path.write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: v for k, v in summary.items() if k != "job_details"}, ensure_ascii=False, indent=2))
    if written == 0:
        print("No samples generated; deterministic synthetic corpus remains the primary dataset.", file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
