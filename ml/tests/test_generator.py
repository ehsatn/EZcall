#!/usr/bin/env python3
"""Standard-library unittest checks for the synthetic data + rules baseline."""

from __future__ import annotations

import json
import re
import sys
import unittest
from collections import Counter, defaultdict
from pathlib import Path

ML_DIR = Path(__file__).resolve().parent.parent
SCRIPTS_DIR = ML_DIR / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

from adversarial_probes import PROBES  # noqa: E402
from common import (  # noqa: E402
    CATEGORIES,
    LABELS,
    digits_to_arabic,
    digits_to_ascii,
    digits_to_persian,
    extract_features,
    normalize_text,
    read_jsonl,
    rule_score,
    validate_record,
)
from generate_synthetic import (  # noqa: E402
    TEMPLATES,
    build_corpus,
    corpus_stats,
    template_split,
)

FULL_PHONE_RE = re.compile(r"(?<!\d)09\d{9}(?!\d)|(?<!\d)\+989\d{9}(?!\d)")
FULL_CARD_RE = re.compile(r"(?<!\d)\d{16}(?!\d)")
URL_RE = re.compile(r"https?://[^\s،,]+", re.IGNORECASE)


class GeneratorTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.corpus = build_corpus(600, seed=123, profile="full")

    def test_deterministic(self) -> None:
        a = build_corpus(120, seed=7, profile="full")
        b = build_corpus(120, seed=7, profile="full")
        c = build_corpus(120, seed=8, profile="full")
        self.assertEqual(a, b)
        self.assertNotEqual([r["text"] for r in a], [r["text"] for r in c])

    def test_schema_and_unique_ids(self) -> None:
        ids = [r["id"] for r in self.corpus]
        self.assertEqual(len(ids), len(set(ids)))
        for r in self.corpus:
            self.assertEqual(validate_record(r), [], r)
            self.assertIn(r["label"], LABELS)
            self.assertIn(r["category"], CATEGORIES)
            self.assertIsInstance(r["hard_negative"], bool)
            self.assertIsInstance(r["meta"], dict)

    def test_category_and_label_coverage(self) -> None:
        stats = corpus_stats(self.corpus)
        self.assertEqual(stats["rows"], 600)
        self.assertGreater(stats["labels"].get("ham", 0), 0)
        self.assertGreater(stats["labels"].get("spam", 0), 0)
        for cat in CATEGORIES:
            self.assertGreater(stats["categories"].get(cat, 0), 0, f"missing category {cat}")

    def test_surface_variants_present(self) -> None:
        stats = corpus_stats(self.corpus)
        for style in ("persian", "arabic", "ascii"):
            self.assertGreater(stats["digit_styles"].get(style, 0), 0, f"missing digit style {style}")
        self.assertGreater(stats["with_zwnj_removed"], 0)
        self.assertGreater(stats["with_typo"], 0)
        self.assertGreater(stats["with_arabic_chars"], 0)
        self.assertGreater(stats["hard_negatives"], 0)

    def test_bank_amount_fields_where_applicable(self) -> None:
        bank_rows = [r for r in self.corpus if r["category"] == "bank"]
        self.assertTrue(bank_rows)
        self.assertTrue(any(r["bank"] for r in bank_rows))
        self.assertTrue(any(r["amount"] is not None for r in bank_rows))
        for r in bank_rows:
            self.assertTrue(r["bank"], r)
            if r["amount"] is not None:
                self.assertIsInstance(r["amount"], int, r)
        # Transaction templates that contain an amount placeholder must fill it.
        for r in bank_rows:
            if "{" + "amount" in next(t["text"] for t in TEMPLATES if t["id"] == r["template_id"]):
                self.assertIsInstance(r["amount"], int, r)

    def test_template_disjoint_split(self) -> None:
        split_by_template = defaultdict(set)
        for r in self.corpus:
            split_by_template[r["template_id"]].add(r["split"])
        for tid, splits in split_by_template.items():
            self.assertEqual(len(splits), 1, f"{tid} leaked across splits: {splits}")
            self.assertEqual(next(iter(splits)), template_split(tid))
        groups = defaultdict(set)
        for t in TEMPLATES:
            groups[(t["category"], t["label"])].add(template_split(t["id"]))
        for key, splits in groups.items():
            self.assertIn("test", splits, f"{key} has no test template")
            self.assertIn("train", splits, f"{key} has no train template")
        hard_test = [t["id"] for t in TEMPLATES if t.get("hard_negative") and template_split(t["id"]) == "test"]
        self.assertGreaterEqual(len(hard_test), 1)

    def test_no_unmasked_pii_or_non_example_urls(self) -> None:
        for r in self.corpus:
            text = digits_to_ascii(r["text"])
            self.assertIsNone(FULL_PHONE_RE.search(text), f"full phone in {r['id']}")
            self.assertIsNone(FULL_CARD_RE.search(text), f"full card in {r['id']}")
            for url in URL_RE.findall(text):
                self.assertTrue(
                    url.split("://", 1)[1].startswith(("example.invalid", "example.org"))
                    or ".invalid" in url or "example.org" in url,
                    f"unexpected URL {url} in {r['id']}",
                )

    def test_rules_zero_critical_fp_and_high_recall(self) -> None:
        for r in self.corpus:
            pred, why = rule_score(r["text"])
            if r["label"] == "ham" and r["category"] in ("otp", "bank"):
                self.assertFalse(pred, f"critical FP {r['id']} {why}: {r['text']}")
            if r["label"] == "ham" and r["hard_negative"]:
                self.assertFalse(pred, f"hard-negative FP {r['id']} {why}: {r['text']}")
        spam = [r for r in self.corpus if r["label"] == "spam"]
        caught = sum(1 for r in spam if rule_score(r["text"])[0])
        self.assertGreaterEqual(caught / len(spam), 0.9)

    def test_rules_on_adversarial_probes(self) -> None:
        for p in PROBES:
            self.assertEqual(validate_record(p), [], p)
            pred, why = rule_score(p["text"])
            if p["label"] == "ham":
                self.assertFalse(pred, f"probe FP {p['id']} {why}")
            else:
                self.assertTrue(pred, f"probe miss {p['id']} {why}")

    def test_normalisation_invariance(self) -> None:
        self.assertEqual(digits_to_ascii("۱۲۳ ٤٥٦"), "123 456")
        self.assertEqual(digits_to_persian("123"), "۱۲۳")
        self.assertEqual(digits_to_arabic("123"), "١٢٣")
        # ZWNJ / Arabic yeh-kaf / digits should not change model features.
        f1 = extract_features("می‌شود ۱۲۳,۴۵۶ ریال")
        f2 = extract_features("ميشود 123,456 ريال")
        self.assertEqual(sorted(f1), sorted(f2))
        feats = extract_features("کد ۴۸۲۹۱۳ است")
        self.assertIn("w:<num>", feats)
        self.assertNotIn("482913", " ".join(feats))

    def test_fixture_file(self) -> None:
        fixture = ML_DIR / "fixtures" / "sample_sms.jsonl"
        self.assertTrue(fixture.exists(), "fixture missing")
        rows = list(read_jsonl(fixture))
        self.assertGreaterEqual(len(rows), 100)
        self.assertLessEqual(len(rows), 200)
        for r in rows:
            self.assertEqual(validate_record(r), [], r)
            ascii_text = digits_to_ascii(r["text"])
            self.assertIsNone(FULL_PHONE_RE.search(ascii_text))
            self.assertIsNone(FULL_CARD_RE.search(ascii_text))
        cats = {r["category"] for r in rows}
        self.assertEqual(cats, set(CATEGORIES))
        self.assertIn("spam", {r["label"] for r in rows})
        self.assertIn("ham", {r["label"] for r in rows})
        self.assertTrue(any(r["hard_negative"] for r in rows))
        # Fixture is reproducible from the generator with the documented seed.
        regen = build_corpus(140, seed=20261221, profile="fixture")
        self.assertEqual(
            [(r["id"], r["text"], r["label"], r["category"]) for r in rows],
            [(r["id"], r["text"], r["label"], r["category"]) for r in regen],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)
