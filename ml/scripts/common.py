"""Shared, dependency-free helpers for EZcall Persian SMS research.

Everything here uses only the Python standard library (and optionally NumPy
in the training scripts).  The module centralises:

* Persian text normalisation (Arabic yeh/kaf, digits, ZWNJ, diacritics)
* safe feature extraction (word + character n-grams, digit masking)
* the high-precision rules baseline used by all evaluations
* small JSONL helpers

No real phone numbers, card numbers or personal data are used anywhere in the
synthetic pipeline; examples use masked placeholders (09*********) and the
reserved ``.invalid`` / ``example.org`` domains.
"""

from __future__ import annotations

import json
import re
import unicodedata
from pathlib import Path
from typing import Any, Iterable, Iterator

# Canonical label / category vocabulary.
LABELS = ("ham", "spam")
CATEGORIES = (
    "otp",
    "bank",
    "promo",
    "delivery",
    "service",
    "operator",
    "government",
    "personal",
    "phishing",
)
# Categories where a false positive is considered critical (OTP / bank).
CRITICAL_HAM_CATEGORIES = ("otp", "bank")

PERSIAN_DIGITS = "۰۱۲۳۴۵۶۷۸۹"
ARABIC_DIGITS = "٠١٢٣٤٥٦٧٨٩"
ASCII_DIGITS = "0123456789"

_DIGIT_TO_ASCII = str.maketrans(
    {**{c: str(i) for i, c in enumerate(PERSIAN_DIGITS)},
     **{c: str(i) for i, c in enumerate(ARABIC_DIGITS)}}
)
_ASCII_TO_PERSIAN = str.maketrans({c: p for c, p in zip(ASCII_DIGITS, PERSIAN_DIGITS)})
_ASCII_TO_ARABIC = str.maketrans({c: a for c, a in zip(ASCII_DIGITS, ARABIC_DIGITS)})
_ARABIC_TO_PERSIAN_CHARS = str.maketrans({"ي": "ی", "ك": "ک", "ة": "ه", "ؤ": "و", "أ": "ا", "إ": "ا", "ٱ": "ا"})
_DIACRITICS_RE = re.compile(r"[\u064B-\u065F\u0670\u0640]")
_ZWNJ_RE = re.compile(r"[\u200c\u200d\u200e\u200f\ufeff]")
_SPACE_RE = re.compile(r"\s+")
_NUMBER_RE = re.compile(r"\d+(?:[.,/]\d+)*")


# ---------------------------------------------------------------------------
# Normalisation
# ---------------------------------------------------------------------------

def digits_to_ascii(text: str) -> str:
    """Convert Persian and Arabic-Indic digits to ASCII digits."""
    return text.translate(_DIGIT_TO_ASCII)


def digits_to_persian(text: str) -> str:
    return digits_to_ascii(text).translate(_ASCII_TO_PERSIAN)


def digits_to_arabic(text: str) -> str:
    return digits_to_ascii(text).translate(_ASCII_TO_ARABIC)


def normalize_digits(text: str, style: str = "ascii") -> str:
    if style == "persian":
        return digits_to_persian(text)
    if style == "arabic":
        return digits_to_arabic(text)
    return digits_to_ascii(text)


def normalize_text(text: str, keep_zwnj: bool = True) -> str:
    """Model-facing normalisation.

    Arabic yeh/kaf -> Persian, diacritics/tatweel removed, digits -> ASCII,
    optional ZWNJ removal, whitespace collapsed.  Does not lower-case Arabic
    script (no case), but Latin text is lower-cased.
    """
    text = unicodedata.normalize("NFKC", text)
    text = digits_to_ascii(text)
    text = text.translate(_ARABIC_TO_PERSIAN_CHARS)
    text = _DIACRITICS_RE.sub("", text)
    if keep_zwnj:
        # Treat ZWNJ as a word-internal separator marker, normalised to a space
        # only at the boundary of feature extraction; here keep a single space
        # so "می‌شود" and "میشود" converge while preserving readable tokens.
        text = _ZWNJ_RE.sub("", text)
    else:
        text = _ZWNJ_RE.sub(" ", text)
    text = text.lower()
    text = _SPACE_RE.sub(" ", text).strip()
    return text


def mask_numbers(text: str) -> str:
    """Replace digit runs with a single token so models do not memorise amounts."""
    return _NUMBER_RE.sub(" <num> ", text)


# ---------------------------------------------------------------------------
# Feature extraction
# ---------------------------------------------------------------------------

_WORD_RE = re.compile(r"[0-9a-z\u0600-\u06FF_]+|<num>|<url>|<masked>")
_PUNCT_SPLIT_RE = re.compile(r"[^\w\u0600-\u06FF<>]+")
_URL_RE = re.compile(r"https?://\S+")
_MASKED_RE = re.compile(r"\S*\*{3,}\S*")
_PLACEHOLDERS = {"<num>", "<url>", "<masked>"}


def feature_text(text: str, mask_entities: bool = False) -> str:
    norm = normalize_text(text)
    if mask_entities:
        norm = _URL_RE.sub(" <url> ", norm)
        norm = _MASKED_RE.sub(" <masked> ", norm)
    return mask_numbers(norm)


def tokenize_words(text: str, mask_entities: bool = False) -> list[str]:
    return _WORD_RE.findall(feature_text(text, mask_entities=mask_entities))


def extract_features(
    text: str,
    char_ngrams: tuple[int, ...] = (3, 4, 5),
    mask_entities: bool = False,
) -> list[str]:
    """Return sparse feature names: word unigrams/bigrams + char n-grams.

    Digits are masked to ``<num>`` so models cannot memorise amounts/OTPs.
    With ``mask_entities=True``, URLs and masked phone/card tokens collapse to
    ``<url>`` / ``<masked>``; this helps topic/category classification avoid
    memorising a boilerplate domain, while spam detection can keep raw link
    tokens (rules separately enforce the domain allowlist).
    """
    words = tokenize_words(text, mask_entities=mask_entities)
    feats: list[str] = []
    feats.extend(f"w:{w}" for w in words)
    for a, b in zip(words, words[1:]):
        feats.append(f"b:{a}_{b}")
    norm = feature_text(text, mask_entities=mask_entities)
    norm = norm.replace("<num>", " num ").replace("<url>", " url ").replace("<masked>", " masked ")
    for chunk in _PUNCT_SPLIT_RE.split(norm):
        if not chunk or chunk in {"num", "url", "masked"}:
            continue
        for n in char_ngrams:
            if len(chunk) >= n:
                for i in range(len(chunk) - n + 1):
                    feats.append(f"c{n}:{chunk[i:i + n]}")
    return feats


# ---------------------------------------------------------------------------
# High-precision rules baseline
# ---------------------------------------------------------------------------

_SUSPICIOUS_LINK_RE = re.compile(
    r"(?:https?://)?(?:[\w-]+\.)*(?:example\.invalid|promo\.invalid|bad-link\.invalid|"
    r"bit\.ly|tinyurl\.com|t\.me|wa\.me|t\.co)(?:/\S*)?",
    re.IGNORECASE,
)
_SAFE_LINK_RE = re.compile(r"https?://[\w.-]*example\.org(?:/\S*)?", re.IGNORECASE)

# Strong promo / urgency patterns.  Deliberately written to avoid bank/operator
# hard negatives that merely contain "تخفیف" or "جایزه" without urgency.
_URGENCY_TERMS = (
    "فقط امروز",
    "فرصت محدود",
    "لغو 11",
    "لغو تبلیغات",
    "تا پایان امروز",
    "ظرفیت محدود",
    "آخرین فرصت",
    "فقط امشب",
    "فقط تا امشب",
)
_PROMO_STRONG_PATTERNS = (
    re.compile(r"(تخفیف|حراج|فروش\s*ویژه|جایزه).{0,60}فقط\s*تا\s*پایان\s*(هفته|امروز|امشب)"),
    re.compile(r"(تخفیف|حراج|فروش\s*ویژه|جایزه|وام|سفارش|خرید|ثبت\s*نام|هدیه|بسته).{0,60}(همین\s*حالا|هم\s*اکنون)"),
    re.compile(r"(همین\s*حالا|هم\s*اکنون).{0,40}(تخفیف|حراج|فروش\s*ویژه|جایزه|سفارش|خرید\s*کن|ثبت\s*نام|هدیه)"),
    re.compile(r"(برنده|جایزه|قرعه(?:\s*کشی)?).{0,40}(شدید|شدن|بگیرید|ببرید|دریافت|ثبت\s*نام)"),
    re.compile(r"(وام|تسهیلات)\s*(فوری|بدون\s*ضامن|فوری\s*و\s*بدون\s*ضامن)"),
    re.compile(r"(فالوور|لایک|فالوئر)\s*(ارزان|رایگان|فوری)"),
    re.compile(r"(شرط\s*بندی|بازی\s*انفجار|پیش\s*بینی\s*فوتبال|سیگنال\s*ارز)"),
    re.compile(r"(کد\s*تخفیف|تخفیف)\s*(ویژه|ویژ‌ه|شگفت\s*انگیز).*(همین\s*حالا|فقط\s*امروز|سفارش|خرید|ثبت\s*نام)"),
    re.compile(r"(فروش\s*ویژه|حراج)\s*(امروز|فقط|بزرگ|پایان\s*فصل)"),
    re.compile(r"(درآمد|سود)\s*(روزانه|میلیونی|بسیار\s*بالا)"),
    re.compile(r"(مشاوره|ثبت\s*نام)\s*(رایگان)?.*(واتساپ|تلگرام|تماس\s*بگیرید)"),
)
_CREDENTIAL_REQUEST_RE = re.compile(
    r"(رمز(?:\s*پویا|\s*یکبار\s*مصرف|\s*تایید|\s*ورود|\s*دوم)?|کد(?:\s*تایید|\s*فعال\s*سازی)?)"
    r".{0,60}(ارسال|بفرست|بفرستید|بفرستین|به\s*اشتراک)"
)
_CREDENTIAL_TARGET_RE = re.compile(
    r"(https?://|\.invalid|09|\*{4,}|شماره|لینک|واتساپ|تلگرام)"
)
_FAKE_BANK_BLOCK_RE = re.compile(
    r"(حساب|کارت)\s*(شما)?\s*(مسدود|غیرفعال|معلق)\s*شد"
    r".{0,80}(رفع\s*مسدودیت|فعال\s*سازی|این\s*لینک|مراجعه\s*کنید|https?://)",
)
_FAKE_SUPPORT_CALL_RE = re.compile(
    r"(کارمند\s*پشتیبانی|پشتیبانی\s*بانک|پلیس\s*فتا|پلیس\s*سایبری)"
    r".{0,40}(با\s*شماره|به\s*شماره|09|\*{4,})"
)
_PAYMENT_TO_CARD_RE = re.compile(
    r"(گمرک|بسته|مرسوله|یارانه|جایزه|مالیات).{0,80}"
    r"(کارت\s*به\s*کارت|به\s*(?:این\s*)?کارت|شماره\s*کارت|کارت\s*\S{0,12})\s*"
    r".{0,40}(واریز|پرداخت|بفرست|ارسال\s*کن)"
)


_OTP_SAFE_RE = re.compile(
    r"(رمز\s*(?:پویا|یک\s*بار\s*مصرف|تایید|تأیید|ورود|دوم|موقت)"
    r"|کد\s*(?:تایید|تأیید|فعال\s*سازی|ورود|بازیابی|یک\s*بار\s*مصرف|امنیتی)"
    r"|رمز\s*عبور)"
)
_TRANSACTION_NOTIFY_RE = re.compile(
    r"(تراکنش|خرید|واریز|برداشت|انتقال|پرداخت|کارت\s*به\s*کارت).{0,100}"
    r"(کارت|حساب|ریال|تومان).{0,100}"
    r"(انجام\s*شد|تایید\s*شد|تأیید\s*شد|موفق|مانده|موجودی|واریز\s*شد|برداشت\s*شد|خرید)",
)


def critical_topic_guard(text: str) -> bool:
    """Conservative OTP/bank ham safeguard for model escalation.

    Returns True when the message has the structure of a legitimate OTP/code
    notification or a bank transaction/balance alert.  Callers should apply this
    only AFTER the high-precision spam rules returned ham: in that situation a
    model must not be allowed to override an OTP/bank alert into spam without
    rule confirmation or LLM/human escalation.
    """
    norm = normalize_text(text)
    if _SUSPICIOUS_LINK_RE.search(norm) or _CREDENTIAL_REQUEST_RE.search(norm):
        return False
    if _OTP_SAFE_RE.search(norm):
        return True
    if _TRANSACTION_NOTIFY_RE.search(norm):
        return True
    return False


def rule_score(text: str) -> tuple[bool, list[str]]:
    """High-precision spam rules.  Returns (is_spam, matched_rule_names).

    Designed for zero false positives on legitimate OTP and bank transaction
    messages.  Every rule requires a strong spam/credential-theft cue.
    """
    norm = normalize_text(text)
    norm = mask_numbers(norm)
    reasons: list[str] = []

    # 1. Suspicious (non-allowlisted) link, unless it is the safe example.org.
    if _SUSPICIOUS_LINK_RE.search(norm):
        reasons.append("suspicious_link")

    # 2. Explicit credential exfiltration request: asks to send/forward a
    #    code AND provides a link / phone / channel to send it to.  Legitimate
    #    OTP messages warn *not* to share ("به اشتراک نگذارید", "ارسال نکنید"),
    #    so negated requests are excluded.
    cred_match = _CREDENTIAL_REQUEST_RE.search(norm)
    if cred_match and _CREDENTIAL_TARGET_RE.search(norm):
        tail = norm[cred_match.end():cred_match.end() + 18]
        negated = re.match(
            r"\s*(?:نکن|نکنید|نده|ندهید|ندار|ندارد|نگذار|نگذارید|نفرست|نفرستید|نکنین)\b",
            tail,
        )
        if not negated:
            reasons.append("credential_exfiltration")

    # 3. Strong promo / urgency phrases.
    if any(term in norm for term in _URGENCY_TERMS):
        reasons.append("urgency_promo")
    for idx, pat in enumerate(_PROMO_STRONG_PATTERNS):
        if pat.search(norm):
            reasons.append(f"promo_pattern_{idx}")
            break

    # 4. Fake bank-block / fake support call patterns.
    if _FAKE_BANK_BLOCK_RE.search(norm):
        reasons.append("fake_bank_block")
    if _FAKE_SUPPORT_CALL_RE.search(norm):
        reasons.append("fake_support_call")
    if _PAYMENT_TO_CARD_RE.search(norm):
        reasons.append("pay_to_card_smishing")

    return (len(reasons) > 0), reasons


def predict_rules(text: str) -> str:
    return "spam" if rule_score(text)[0] else "ham"


# ---------------------------------------------------------------------------
# JSONL helpers
# ---------------------------------------------------------------------------

def read_jsonl(path: str | Path) -> Iterator[dict[str, Any]]:
    with Path(path).open("r", encoding="utf-8") as fh:
        for lineno, line in enumerate(fh, 1):
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"{path}:{lineno}: invalid JSON: {exc}") from exc
            if not isinstance(obj, dict):
                raise ValueError(f"{path}:{lineno}: expected JSON object")
            yield obj


def write_jsonl(path: str | Path, rows: Iterable[dict[str, Any]]) -> int:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    count = 0
    with path.open("w", encoding="utf-8") as fh:
        for row in rows:
            fh.write(json.dumps(row, ensure_ascii=False, sort_keys=True) + "\n")
            count += 1
    return count


def validate_record(rec: dict[str, Any]) -> list[str]:
    """Validate the minimal SMS record schema; returns a list of errors."""
    errors: list[str] = []
    required = ("text", "label", "category")
    for key in required:
        if key not in rec or not isinstance(rec[key], str) or not rec[key].strip():
            errors.append(f"missing_or_empty:{key}")
    if rec.get("label") not in LABELS:
        errors.append("invalid_label")
    if rec.get("category") not in CATEGORIES:
        errors.append("invalid_category")
    # Bank/amount fields are optional but must be null/str/number if present.
    for key in ("bank", "amount", "hard_negative", "split", "template_id"):
        if key in rec and rec[key] is not None and not isinstance(rec[key], (str, int, float, bool)):
            errors.append(f"bad_field_type:{key}")
    return errors
