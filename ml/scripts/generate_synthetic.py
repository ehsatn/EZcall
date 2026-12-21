#!/usr/bin/env python3
"""Deterministic, dependency-free Persian SMS corpus generator.

Produces reviewable synthetic SMS records with labels (spam/ham), topic
categories, bank/amount fields where applicable, hard-negative flags and
template-disjoint train/val/test splits.

No real people, phone numbers or card numbers are used.  Phone numbers are
masked placeholders, cards are masked to last-4 placeholders, and all links
use the reserved ``.invalid`` TLD (suspicious) or ``example.org`` (benign).

Usage:
    python3 scripts/generate_synthetic.py \
        --out fixtures/sample_sms.jsonl --profile fixture --n 140 --seed 20261221

    python3 scripts/generate_synthetic.py \
        --out data/generated/synthetic_corpus.jsonl --profile full --n 3000 --seed 42
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
import sys
from collections import Counter
from pathlib import Path

SCRIPT_DIR = Path(__file__).resolve().parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from common import (  # noqa: E402
    CATEGORIES,
    LABELS,
    normalize_digits,
    validate_record,
    write_jsonl,
)

# ---------------------------------------------------------------------------
# Template catalogue: handcrafted Persian SMS with explicit category/label.
# Field names: id, category, label, text, hard_negative (optional).
# ---------------------------------------------------------------------------
TEMPLATES: list[dict] = [
    # ------------------------------- OTP (ham, critical) ------------------
    {
        "id": "otp_bank_dynamic",
        "category": "otp",
        "label": "ham",
        "text": "رمز پویا شما: {otp} بانک {bank} این رمز را در اختیار دیگران قرار ندهید.",
    },
    {
        "id": "otp_bank_transaction_confirm",
        "category": "otp",
        "label": "ham",
        "text": "کد تایید تراکنش شما در {bank}: {otp} مبلغ: {amount:,} ریال. در صورت عدم تأیید با پشتیبانی بانک تماس بگیرید.",
    },
    {
        "id": "otp_app_login",
        "category": "otp",
        "label": "ham",
        "text": "کد ورود شما به اپلیکیشن {service}: {otp} این کد تا ۲ دقیقه معتبر است.",
    },
    {
        "id": "otp_account_activation",
        "category": "otp",
        "label": "ham",
        "text": "کد فعال‌سازی حساب شما {otp} است. برای تکمیل ثبت‌نام وارد حساب کاربری خود شوید.",
    },
    {
        "id": "otp_bank_warning",
        "category": "otp",
        "label": "ham",
        "text": "{bank}: رمز یکبار مصرف شما {otp} می‌باشد. هرگز آن را به کسی اعلام نکنید، حتی کارمندان بانک.",
    },
    {
        "id": "otp_password_reset",
        "category": "otp",
        "label": "ham",
        "text": "کد بازیابی رمز عبور {service}: {otp} اگر شما درخواست نکرده‌اید این پیام را نادیده بگیرید.",
    },
    # ------------------------------- Bank / transactions (ham, critical) --
    {
        "id": "bank_deposit",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: واریز {amount:,} ریال به حساب {last4} در ساعت {time} انجام شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_withdraw",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: برداشت {amount:,} ریال از حساب {last4} ساعت {time} انجام شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_transfer",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: انتقال {amount:,} ریال از حساب {last4} به {last4b} انجام شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_card_purchase",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: خرید {amount:,} ریال با کارت {last4} در ساعت {time}. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_balance",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: موجودی حساب {last4} برابر {balance:,} ریال است. آخرین تراکنش: {amount:,} ریال.",
    },
    {
        "id": "bank_bill_payment",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: پرداخت قبض به مبلغ {amount:,} ریال از حساب {last4} انجام شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_card_to_card",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: کارت به کارت {amount:,} ریال به حساب {last4b} انجام شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_cheque_cleared",
        "category": "bank",
        "label": "ham",
        "text": "{bank}: چک شماره {last4} به مبلغ {amount:,} ریال در حساب شما وصول شد. مانده: {balance:,} ریال.",
    },
    {
        "id": "bank_credit_line_hardneg",
        "category": "bank",
        "label": "ham",
        "hard_negative": True,
        "text": "{bank}: اعتبار خرید تا سقف {amount:,} ریال برای شما فعال شد. بدون نیاز به ضامن. برای مشاهده جزئیات وارد اپلیکیشن رسمی بانک شوید.",
    },
    {
        "id": "bank_reward_points_hardneg",
        "category": "bank",
        "label": "ham",
        "hard_negative": True,
        "text": "{bank}: {percent} هزار امتیاز جایزه خوش‌حسابی به حساب شما واریز شد. مانده امتیاز: {amount:,}. از همراهی شما سپاسگزاریم.",
    },
    {
        "id": "bank_fee_discount_hardneg",
        "category": "bank",
        "label": "ham",
        "hard_negative": True,
        "text": "{bank}: تخفیف {percent}٪ کارمزد انتقال وجه برای مشتریان فعال تا پایان ماه فعال شد. نیازی به ثبت‌نام نیست.",
    },
    {
        "id": "bank_statement_safe_link",
        "category": "bank",
        "label": "ham",
        "hard_negative": True,
        "text": "{bank}: صورتحساب ماهانه شما آماده است. برای مشاهده به https://billing.example.org مراجعه کنید.",
    },
    # ------------------------------- Promo / advertising (spam) -----------
    {
        "id": "promo_discount_urgent",
        "category": "promo",
        "label": "spam",
        "text": "تخفیف ویژه {percent}٪ فقط امروز! برای سفارش به {link} مراجعه کنید. فرصت محدود!",
    },
    {
        "id": "promo_winner_prize",
        "category": "promo",
        "label": "spam",
        "text": "تبریک! شما برنده جایزه ویژه {amount:,} ریال شدید. برای دریافت جایزه همین حالا با {phone} تماس بگیرید.",
    },
    {
        "id": "promo_fast_loan",
        "category": "promo",
        "label": "spam",
        "text": "وام فوری بدون ضامن تا سقف {amount:,} تومان! فقط امروز ثبت‌نام کنید: {link}",
    },
    {
        "id": "promo_followers",
        "category": "promo",
        "label": "spam",
        "text": "فالوور ارزان اینستاگرام، لایک فوری و افزایش ممبر تلگرام. سفارش از {link}",
    },
    {
        "id": "promo_shop_clearance",
        "category": "promo",
        "label": "spam",
        "text": "حراج بزرگ پایان فصل فروشگاه {shop}! تخفیف تا {percent}٪ روی همه محصولات. سفارش: {link}",
    },
    {
        "id": "promo_investment",
        "category": "promo",
        "label": "spam",
        "text": "سود روزانه تضمینی {percent}٪ بدون ریسک! سرمایه‌گذاری هوشمند با مشاوره رایگان. همین حالا در واتساپ پیام دهید.",
    },
    {
        "id": "promo_course_webinar",
        "category": "promo",
        "label": "spam",
        "text": "ثبت‌نام دوره آموزشگاه {shop} رایگان! ظرفیت محدود، برای رزرو از {link} اقدام کنید.",
    },
    {
        "id": "promo_real_estate",
        "category": "promo",
        "label": "spam",
        "text": "فروش ویژه آپارتمان‌های لوکس با تخفیف {percent}٪ و اقساط بدون بهره! فقط تا پایان هفته، مشاوره رایگان، تماس با {phone}",
    },
    {
        "id": "promo_gift_code",
        "category": "promo",
        "label": "spam",
        "text": "کد تخفیف ویژه {percent}٪ برای شما! همین حالا خرید کنید و جایزه بگیرید: {link}",
    },
    {
        "id": "promo_gambling",
        "category": "promo",
        "label": "spam",
        "text": "بازی انفجار و شرط‌بندی آنلاین با واریز اولیه {amount:,} تومان! برد تضمینی، همین حالا شروع کن: {link}",
    },
    # ------------------------------- Phishing / smishing (spam) ------------
    {
        "id": "phish_bank_blocked",
        "category": "phishing",
        "label": "spam",
        "text": "حساب شما مسدود شد! برای رفع مسدودیت فوراً به {link} مراجعه کنید و اطلاعات کارت را وارد نمایید.",
    },
    {
        "id": "phish_otp_send_to_number",
        "category": "phishing",
        "label": "spam",
        "text": "کد تایید شما {otp} است، آن را به شماره {phone} ارسال کنید.",
    },
    {
        "id": "phish_otp_via_link",
        "category": "phishing",
        "label": "spam",
        "text": "کد یکبار مصرف شما {otp} می‌باشد. برای تایید تراکنش آن را در {link} وارد کنید.",
    },
    {
        "id": "phish_customs_fee",
        "category": "delivery",
        "label": "spam",
        "text": "بسته شما در گمرک متوقف شده است. برای ترخیص و پرداخت هزینه {amount:,} تومان به {link} مراجعه کنید.",
    },
    {
        "id": "phish_missed_delivery_address",
        "category": "delivery",
        "label": "spam",
        "text": "پست: مرسوله شما به دلیل آدرس ناقص برگشت خورد. برای اصلاح آدرس به {link} مراجعه کنید.",
    },
    {
        "id": "phish_gov_subsidy",
        "category": "phishing",
        "label": "spam",
        "text": "شما مشمول یارانه معیشتی جدید شدید! برای ثبت شماره کارت و دریافت یارانه به {link} مراجعه کنید.",
    },
    {
        "id": "phish_court_summons",
        "category": "phishing",
        "label": "spam",
        "text": "احضاریه قضایی: پرونده شما در دادگاه ثبت شد. برای مشاهده جزئیات به {link} مراجعه کنید یا با {phone} تماس بگیرید.",
    },
    {
        "id": "phish_tax_refund",
        "category": "phishing",
        "label": "spam",
        "text": "سازمان امور مالیاتی: شما مشمول استرداد مالیات به مبلغ {amount:,} ریال هستید. برای دریافت به {link} مراجعه کنید.",
    },
    {
        "id": "phish_free_operator_package",
        "category": "phishing",
        "label": "spam",
        "text": "بسته اینترنت رایگان {percent} گیگ برای شما فعال می‌شود. برای دریافت به {link} وارد شوید.",
    },
    {
        "id": "phish_fake_kyc",
        "category": "phishing",
        "label": "spam",
        "text": "کاربر گرامی، حساب شما نیاز به احراز هویت دارد. کد یکبار مصرف را در {link} وارد کنید.",
    },
    {
        "id": "phish_shop_credit_expiry",
        "category": "phishing",
        "label": "spam",
        "text": "فروشگاه {shop}: اعتبار هدیه {amount:,} ریالی شما منقضی می‌شود. برای فعال‌سازی وارد {link} شوید.",
    },
    # ------------------------------- Delivery (ham) ------------------------
    {
        "id": "delivery_post_delivered",
        "category": "delivery",
        "label": "ham",
        "text": "پست: مرسوله شما با کد رهگیری {tracking} در {city} تحویل داده شد. با تشکر از استفاده از خدمات پستی.",
    },
    {
        "id": "delivery_courier_en_route",
        "category": "delivery",
        "label": "ham",
        "text": "مرسوله شما با کد {tracking} امروز در مسیر تحویل است. برای هماهنگی با پیک تماس بگیرید.",
    },
    {
        "id": "delivery_ready_at_counter",
        "category": "delivery",
        "label": "ham",
        "text": "بسته شما در باجه {city} آماده تحویل است. کد رهگیری: {tracking}. لطفاً کارت شناسایی همراه داشته باشید.",
    },
    {
        "id": "delivery_time_window",
        "category": "delivery",
        "label": "ham",
        "text": "مرسوله {tracking} شما امروز بین ساعت {time} تا {time2} تحویل می‌شود.",
    },
    {
        "id": "delivery_track_safe_link",
        "category": "delivery",
        "label": "ham",
        "text": "پست: وضعیت مرسوله {tracking} را در https://portal.example.org/track مشاهده کنید.",
    },
    {
        "id": "delivery_pickup_code",
        "category": "delivery",
        "label": "ham",
        "text": "کد تحویل بسته شما {otp} است. لطفاً هنگام تحویل به پیک ارائه دهید.",
    },
    # ------------------------------- Operator (ham) ------------------------
    {
        "id": "operator_charge",
        "category": "operator",
        "label": "ham",
        "text": "{operator}: شارژ {amount:,} ریال با موفقیت به حساب شما اضافه شد. موجودی: {balance:,} ریال.",
    },
    {
        "id": "operator_package_active",
        "category": "operator",
        "label": "ham",
        "text": "{operator}: بسته اینترنت {percent} گیگ به همراه {percent2} دقیقه مکالمه تا {day} فعال شد.",
    },
    {
        "id": "operator_outage_resolved",
        "category": "operator",
        "label": "ham",
        "text": "{operator}: اختلال شبکه در منطقه {city} رفع شد. خدمات تماس و اینترنت در دسترس است.",
    },
    {
        "id": "operator_data_usage",
        "category": "operator",
        "label": "ham",
        "text": "{operator}: {percent}٪ از حجم بسته اینترنت شما مصرف شده است. برای تمدید بسته کد دستوری را وارد کنید.",
    },
    {
        "id": "operator_special_discount_hardneg",
        "category": "operator",
        "label": "ham",
        "hard_negative": True,
        "text": "{operator}: بسته ویژه اینترنت {percent} گیگ با تخفیف {percent2}٪ فقط برای شما فعال شد. تا پایان ماه فرصت استفاده دارید.",
    },
    {
        "id": "operator_roaming",
        "category": "operator",
        "label": "ham",
        "text": "{operator}: تعرفه رومینگ در کشور مقصد فعال است. برای مشاهده تعرفه به اپلیکیشن رسمی مراجعه کنید.",
    },
    # ------------------------------- Government (ham) ----------------------
    {
        "id": "gov_tax_return_received",
        "category": "government",
        "label": "ham",
        "text": "سازمان امور مالیاتی: اظهارنامه مالیاتی شما دریافت شد. کد رهگیری: {tracking}. برای پیگیری به سامانه رسمی مراجعه کنید.",
    },
    {
        "id": "gov_subsidy_deposit",
        "category": "government",
        "label": "ham",
        "text": "ستاد هدفمندی یارانه‌ها: یارانه {amount:,} ریالی این ماه به حساب بانکی شما واریز شد.",
    },
    {
        "id": "gov_registry_appointment",
        "category": "government",
        "label": "ham",
        "text": "سازمان ثبت احوال: نوبت شما برای {day} ساعت {time} در دفتر {city} ثبت شد. لطفاً مدارک شناسایی همراه داشته باشید.",
    },
    {
        "id": "gov_social_security",
        "category": "government",
        "label": "ham",
        "text": "سازمان تامین اجتماعی: لیست بیمه پرداختی شما برای {day} تایید شد.",
    },
    {
        "id": "gov_municipality_bill",
        "category": "government",
        "label": "ham",
        "text": "شهرداری {city}: قبض عوارض نوسازی صادر شد. برای پرداخت به https://billing.example.org مراجعه کنید.",
    },
    # ------------------------------- Personal (ham) ------------------------
    {
        "id": "personal_project_meeting",
        "category": "personal",
        "label": "ham",
        "text": "سلام {name} جان، فردا ساعت {time} برای جلسه پروژه در دفتر هستیم؟ خبر بده.",
    },
    {
        "id": "personal_lunch",
        "category": "personal",
        "label": "ham",
        "text": "سلام، ناهار امروز میای؟ من تا ساعت {time} در {city} هستم.",
    },
    {
        "id": "personal_thanks",
        "category": "personal",
        "label": "ham",
        "text": "مرسی بابت کمک امروز، خیلی لطف کردی. فردا می‌بینمت.",
    },
    {
        "id": "personal_family_reminder",
        "category": "personal",
        "label": "ham",
        "text": "{name} جان سلام، یادت نره امشب داروی مامان رو بگیری. شب میام دنبالت.",
    },
    {
        "id": "personal_discount_code_hardneg",
        "category": "personal",
        "label": "ham",
        "hard_negative": True,
        "text": "سلام {name}، کد تخفیف {percent}٪ فروشگاه رو برات فرستادم، فکر کنم تا آخر هفته معتبره. خودم دیگه نمی‌تونم برم.",
    },
    {
        "id": "personal_package_pickup",
        "category": "personal",
        "label": "ham",
        "text": "سلام عزیزم، بسته‌ای که گفتی رسید، به پیک دادم. امروز بیا بگیرش.",
    },
    {
        "id": "personal_work_reschedule",
        "category": "personal",
        "label": "ham",
        "text": "جلسه تیم فردا به ساعت {time} منتقل شد. لطفاً فایل گزارش رو قبل از جلسه آماده کن.",
    },
    # ------------------------------- Service (ham) -------------------------
    {
        "id": "service_insurance_installment",
        "category": "service",
        "label": "ham",
        "text": "بیمه ایران: قسط بیمه شخص ثالث شما به مبلغ {amount:,} ریال سررسید شد. پرداخت از طریق https://billing.example.org",
    },
    {
        "id": "service_water_bill",
        "category": "service",
        "label": "ham",
        "text": "شرکت آب و فاضلاب: قبض شما به مبلغ {amount:,} ریال صادر شد. مهلت پرداخت تا {day}.",
    },
    {
        "id": "service_hospital_appointment",
        "category": "service",
        "label": "ham",
        "text": "بیمارستان مهر: نوبت شما با دکتر {name} برای {day} ساعت {time} تایید شد. لطفاً ۱۵ دقیقه زودتر مراجعه کنید.",
    },
    {
        "id": "service_school_portal",
        "category": "service",
        "label": "ham",
        "text": "مدرسه نمونه: کارنامه دانش‌آموز در سامانه https://portal.example.org قابل مشاهده است.",
    },
    {
        "id": "service_power_outage",
        "category": "service",
        "label": "ham",
        "text": "شرکت برق منطقه‌ای: قطعی برنامه‌ریزی شده در محله شما روز {day} از ساعت {time} تا {time2} اعمال می‌شود.",
    },
    {
        "id": "service_insurance_no_claim_hardneg",
        "category": "service",
        "label": "ham",
        "hard_negative": True,
        "text": "بیمه آسیا: تخفیف عدم خسارت {percent}٪ شما در تمدید بیمه‌نامه اعمال شد. مبلغ قابل پرداخت: {amount:,} ریال.",
    },
    {
        "id": "service_password_changed",
        "category": "service",
        "label": "ham",
        "text": "اپلیکیشن نمونه: رمز عبور شما با موفقیت تغییر کرد. اگر این کار را انجام نداده‌اید با پشتیبانی تماس بگیرید.",
    },
]

BANKS = [
    "بانک ملی", "بانک ملت", "بانک صادرات", "بانک پاسارگاد", "بانک سامان",
    "بانک تجارت", "بانک رفاه", "بانک سپه", "بانک کشاورزی", "بانک پارسیان",
]
OPERATORS = ["همراه اول", "ایرانسل", "رایتل"]
SHOPS = ["فروشگاه آفتاب", "بازار آنلاین ستاره", "فروشگاه نمونه", "مرکز خرید مهر"]
SERVICES = [
    "بیمه ایران", "شرکت آب و فاضلاب", "اپلیکیشن نمونه", "سامانه خدمات مهر",
    "باشگاه مشتریان ستاره",
]
CITIES = ["تهران", "مشهد", "اصفهان", "شیراز", "تبریز", "کرج", "رشت"]
NAMES = ["علی", "سارا", "مریم", "رضا", "نگار", "حسین", "فاطمه"]
DAYS = ["شنبه", "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه"]
SUSPICIOUS_LINKS = [
    "https://my-bank.example.invalid/verify",
    "https://pay.example.invalid/fee",
    "https://gift.example.invalid/claim",
    "https://promo.example.invalid/offer",
    "https://s.example.invalid/x1",
    "http://bad-link.invalid/auth",
    "https://portal.example.invalid/check",
]
PHONES = ["09*********", "021-*******"]
LAST4 = ["1234", "5678", "9012", "4321", "8765"]
AMOUNTS = [150000, 2500000, 470000, 12500000, 890000, 3500000, 720000, 18500000, 420000, 9600000]
BALANCES = [1250000, 48000000, 7300000, 920000, 21500000, 640000, 15300000, 3100000]
TRACKINGS = ["SYN-4821", "SYN-7305", "SYN-1964", "SYN-6042", "SYN-3518", "SYN-8870"]
TIMES = ["08:30", "09:15", "10:45", "12:20", "14:05", "16:40", "18:55", "20:10"]
PERCENTS = [10, 15, 20, 25, 30, 40, 50, 60, 70]

# Modest, realistic SMS obfuscation map applied only to spam rows in a subset
# of variants, simulating repeated characters used to dodge keyword filters.
TYPO_MAP = {
    "تخفیف": "تخفیفف",
    "فرصت": "فرصتت",
    "جایزه": "جایززه",
    "رایگان": "رایگانن",
}

def _hash_key(template_id: str) -> str:
    return hashlib.blake2b(template_id.encode("utf-8"), digest_size=8).hexdigest()


def _assign_splits(templates: list[dict]) -> dict[str, str]:
    """Deterministic template-disjoint split with coverage guarantees.

    * each category has at least one test template and at least one train template
    * at least two hard-negative templates are in test (and remaining in train/val)
    * split sizes are ~70% train / 10% val / 20% test
    """
    by_id = {t["id"]: t for t in templates}
    splits: dict[str, str] = {tid: "train" for tid in by_id}
    groups: dict[tuple[str, str], list[str]] = {}
    for t in sorted(templates, key=lambda x: _hash_key(x["id"])):
        groups.setdefault((t["category"], t["label"]), []).append(t["id"])

    # 1. One test template per (category, label) group: covers ham/spam
    #    delivery variants and every single-label category.
    for key in sorted(groups):
        splits[groups[key][0]] = "test"

    def group_train_left(tid: str) -> int:
        key = (by_id[tid]["category"], by_id[tid]["label"])
        return sum(1 for other in groups[key] if other != tid and splits[other] == "train")

    def move_to_test(tid: str) -> bool:
        if splits[tid] == "test":
            return True
        if group_train_left(tid) < 1:
            return False
        splits[tid] = "test"
        return True

    # 2. Ensure hard negatives are represented in test: one bank hard negative
    #    and one non-bank hard negative (probes cover the rest separately).
    hard_ids = [t["id"] for t in sorted(templates, key=lambda x: _hash_key(x["id"])) if t.get("hard_negative")]
    bank_hard = [tid for tid in hard_ids if by_id[tid]["category"] == "bank"]
    other_hard = [tid for tid in hard_ids if by_id[tid]["category"] != "bank"]
    if bank_hard:
        move_to_test(bank_hard[0])
    if other_hard:
        move_to_test(other_hard[0])

    # 3. Fill test to ~20% of templates, preferring groups with more train templates.
    target_test = max(len(groups), round(len(templates) * 0.2))
    remaining = [tid for tid in sorted(by_id, key=_hash_key) if splits[tid] == "train"]
    for tid in remaining:
        if sum(1 for v in splits.values() if v == "test") >= target_test:
            break
        if group_train_left(tid) > 3:
            splits[tid] = "test"

    # 4. Val: ~10% of templates, one per larger (category, label) group.
    target_val = max(1, round(len(templates) * 0.1))
    for key in sorted(groups):
        if sum(1 for v in splits.values() if v == "val") >= target_val:
            break
        if len(groups[key]) < 5:
            continue
        for tid in groups[key]:
            if splits[tid] == "train" and group_train_left(tid) >= 1:
                splits[tid] = "val"
                break
    return splits


_SPLIT_MAP = _assign_splits(TEMPLATES)


def template_split(template_id: str) -> str:
    """Pure lookup: a template id belongs to exactly one split everywhere."""
    if template_id in _SPLIT_MAP:
        return _SPLIT_MAP[template_id]
    bucket = int.from_bytes(
        hashlib.blake2b(template_id.encode("utf-8"), digest_size=2).digest(), "big"
    ) % 10
    if bucket < 7:
        return "train"
    if bucket < 8:
        return "val"
    return "test"


def _slot_values(rng: random.Random) -> dict:
    time = rng.choice(TIMES)
    time2 = f"{int(time[:2]) + 1:02d}:{time[3:]}"
    return {
        "bank": rng.choice(BANKS),
        "operator": rng.choice(OPERATORS),
        "shop": rng.choice(SHOPS),
        "service": rng.choice(SERVICES),
        "city": rng.choice(CITIES),
        "name": rng.choice(NAMES),
        "day": rng.choice(DAYS),
        "link": rng.choice(SUSPICIOUS_LINKS),
        "phone": rng.choice(PHONES),
        "last4": rng.choice(LAST4),
        "last4b": rng.choice(LAST4),
        "amount": rng.choice(AMOUNTS),
        "balance": rng.choice(BALANCES),
        "tracking": rng.choice(TRACKINGS),
        "percent": rng.choice(PERCENTS),
        "percent2": rng.choice([5, 10, 20, 30, 45, 50]),
        "otp": f"{rng.randint(100000, 999999)}",
        "time": time,
        "time2": time2,
    }


def _apply_surface_variants(
    text: str,
    rng: random.Random,
    *,
    label: str,
    forbidden_style: str | None = None,
) -> tuple[str, dict]:
    """Apply digit style, ZWNJ removal, Arabic yeh/kaf and spam typo variants."""
    styles = ["persian", "arabic", "ascii"]
    if forbidden_style:
        styles = [s for s in styles if s != forbidden_style]
    digit_style = rng.choice(styles)
    text = normalize_digits(text, digit_style)

    zwnj_removed = False
    if "\u200c" in text and rng.random() < 0.30:
        text = text.replace("\u200c", "")
        zwnj_removed = True

    arabic_chars = False
    if rng.random() < 0.12:
        text = text.replace("ی", "ي").replace("ک", "ك")
        arabic_chars = True

    typo = False
    if label == "spam" and rng.random() < 0.25:
        for src, dst in TYPO_MAP.items():
            if src in text:
                text = text.replace(src, dst, 1)
                typo = True
                break

    meta = {
        "digits": digit_style,
        "zwnj_removed": zwnj_removed,
        "arabic_chars": arabic_chars,
        "typo": typo,
    }
    return text, meta


def build_corpus(
    n: int,
    seed: int = 42,
    profile: str = "full",
    include_hard_negatives: bool = True,
) -> list[dict]:
    """Build a deterministic corpus of ``n`` rows spanning all templates."""
    if n <= 0:
        raise ValueError("n must be positive")
    templates = [
        t for t in TEMPLATES
        if include_hard_negatives or not t.get("hard_negative")
    ]
    rng = random.Random(seed)
    order = list(templates)
    rng.shuffle(order)

    # Allocate counts round-robin so every template appears before repeats.
    counts = {t["id"]: 0 for t in order}
    for i in range(n):
        counts[order[i % len(order)]["id"]] += 1

    rows: list[dict] = []
    idx = 0
    for tmpl in templates:
        need = counts[tmpl["id"]]
        seen_texts: set[str] = set()
        attempts = 0
        made = 0
        # Cycle digit styles deterministically within each template so every
        # template covers Persian, Arabic and ASCII digits across samples.
        digit_cycle = ["persian", "arabic", "ascii"]
        while made < need:
            attempts += 1
            vals = _slot_values(rng)
            base_text = tmpl["text"].format(**vals)
            forced_style = digit_cycle[(made + idx) % 3] if need >= 3 else None
            text, meta = _apply_surface_variants(
                base_text, rng, label=tmpl["label"], forbidden_style=forced_style
            )
            # If forced style was requested, apply it explicitly after random.
            if forced_style is not None and meta["digits"] != forced_style:
                text = normalize_digits(base_text, forced_style)
                if meta["zwnj_removed"]:
                    text = text.replace("\u200c", "")
                if meta["arabic_chars"]:
                    text = text.replace("ی", "ي").replace("ک", "ك")
                if meta["typo"]:
                    for src, dst in TYPO_MAP.items():
                        if src in text:
                            text = text.replace(src, dst, 1)
                            break
                meta["digits"] = forced_style
            if text in seen_texts and attempts < need * 8 + 20:
                continue
            seen_texts.add(text)
            idx += 1
            rec = {
                "id": f"syn-{profile}-{idx:06d}",
                "text": text,
                "label": tmpl["label"],
                "category": tmpl["category"],
                "bank": vals["bank"] if "{bank" in tmpl["text"] else None,
                "amount": vals["amount"] if "{amount" in tmpl["text"] else None,
                "template_id": tmpl["id"],
                "split": template_split(tmpl["id"]),
                "hard_negative": bool(tmpl.get("hard_negative", False)),
                "source": "synthetic",
                "meta": {
                    **meta,
                    "profile": profile,
                    "seed": seed,
                },
            }
            rows.append(rec)
            made += 1

    # Deterministic order for reviewable fixtures: template order + sample.
    rows.sort(key=lambda r: (r["template_id"], r["id"]))
    return rows


def corpus_stats(rows: list[dict]) -> dict:
    return {
        "rows": len(rows),
        "labels": dict(Counter(r["label"] for r in rows)),
        "categories": dict(sorted(Counter(r["category"] for r in rows).items())),
        "splits": dict(Counter(r["split"] for r in rows)),
        "hard_negatives": sum(1 for r in rows if r.get("hard_negative")),
        "templates": len({r["template_id"] for r in rows}),
        "digit_styles": dict(Counter(r["meta"]["digits"] for r in rows)),
        "with_zwnj_removed": sum(1 for r in rows if r["meta"]["zwnj_removed"]),
        "with_typo": sum(1 for r in rows if r["meta"]["typo"]),
        "with_arabic_chars": sum(1 for r in rows if r["meta"]["arabic_chars"]),
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", required=True, help="Output JSONL path")
    parser.add_argument("--profile", choices=["fixture", "full"], default="full")
    parser.add_argument("--n", type=int, default=3000, help="Number of rows to generate")
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--no-hard-negatives", action="store_true")
    parser.add_argument("--stats-out", help="Optional JSON stats path (ignored if under data/generated)")
    args = parser.parse_args(argv)

    rows = build_corpus(
        args.n,
        seed=args.seed,
        profile=args.profile,
        include_hard_negatives=not args.no_hard_negatives,
    )
    for row in rows:
        errs = validate_record(row)
        if errs:
            raise SystemExit(f"internal schema error on {row.get('id')}: {errs}")

    write_jsonl(args.out, rows)
    stats = corpus_stats(rows)
    stats["path"] = args.out
    stats["seed"] = args.seed
    if args.stats_out:
        Path(args.stats_out).parent.mkdir(parents=True, exist_ok=True)
        Path(args.stats_out).write_text(
            json.dumps(stats, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
    print(json.dumps(stats, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
