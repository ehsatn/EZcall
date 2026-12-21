"""Handcrafted adversarial evaluation probes (not used for training).

Focus: legitimate OTP/bank/service messages that share surface cues with spam
(discount/prize words, links, urgency, digits, ZWNJ, Arabic characters), plus a
few obfuscated spam messages.  Kept separate from the training corpus so the
template-disjoint evaluation also measures adversarial robustness.
"""

from __future__ import annotations

PROBES: list[dict] = [
    # ------------------------- Critical ham: OTP / bank --------------------
    {
        "id": "adv-otp-01", "label": "ham", "category": "otp", "hard_negative": True,
        "text": "رمز پویا شما ۴۸۲۹۱۳ است. بانک ملت. این رمز را به هیچ عنوان در اختیار دیگران قرار ندهید.",
    },
    {
        "id": "adv-otp-02", "label": "ham", "category": "otp", "hard_negative": True,
        "text": "بانک ملی: کد تایید شما ۹۹۱۲۰۴ است. مبلغ تراکنش ۲۵,۰۰۰,۰۰۰ ریال. اگر شما این تراکنش را انجام نداده‌اید فوراً با شماره ۰۲۱-******* تماس بگیرید.",
    },
    {
        "id": "adv-otp-03", "label": "ham", "category": "otp", "hard_negative": True,
        "text": "كد فعال سازي حساب شما ٧٧٤٤١١ است. در صورت عدم درخواست با پشتيباني تماس بگيريد.",
    },
    {
        "id": "adv-otp-04", "label": "ham", "category": "otp", "hard_negative": True,
        "text": "کد ورود شما به اپلیکیشن بانک سامان: ۴۸۲۹۱۳ این کد تا دو دقیقه معتبر است و نباید آن را برای کسی بفرستید.",
    },
    {
        "id": "adv-bank-01", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک ملت", "amount": 12500000,
        "text": "بانک ملت: واریز ۱۲,۵۰۰,۰۰۰ ریال به حساب ۱۲۳۴ در ساعت ۰۹:۳۰ انجام شد. مانده: ۴۸,۰۰۰,۰۰۰ ریال.",
    },
    {
        "id": "adv-bank-02", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک صادرات", "amount": 470000,
        "text": "بانك صادرات: خريد ٤٧٠,٠٠٠ ريال با كارت ٥٦٧٨ در ساعت ١٤:٠٥. مانده: ٣,١٠٠,٠٠٠ ريال.",
    },
    {
        "id": "adv-bank-03", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک سامان",
        "text": "بانک سامان: ۵۰٪ تخفیف کارمزد انتقال وجه فقط تا پایان ماه برای شما فعال است. نیازی به ثبت‌نام نیست.",
    },
    {
        "id": "adv-bank-04", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک پاسارگاد",
        "text": "بانک پاسارگاد: ۲۰۰۰ امتیاز جایزه خوش‌حسابی به حساب شما واریز شد و تا پایان ماه قابل استفاده است. از همراهی شما سپاسگزاریم.",
    },
    {
        "id": "adv-bank-05", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک رفاه",
        "text": "بانک رفاه: اعتبار خرید تا سقف ۵۰,۰۰۰,۰۰۰ ریال بدون نیاز به ضامن برای شما فعال شد. جزئیات در اپلیکیشن رسمی بانک.",
    },
    {
        "id": "adv-bank-06", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک تجارت",
        "text": "بانک تجارت: صورتحساب شما آماده است. مشاهده از https://billing.example.org/?id=4821",
    },
    {
        "id": "adv-bank-07", "label": "ham", "category": "bank", "hard_negative": True, "bank": "بانک ملی",
        "text": "بانک ملی: موجودی حساب شما ۱٬۲۵۰٬۰۰۰ ریال است. آخرین تراکنش: خرید ۳۵۰٬۰۰۰ ریال از فروشگاه آفتاب.",
    },
    # ------------------------- Other ham hard negatives --------------------
    {
        "id": "adv-op-01", "label": "ham", "category": "operator", "hard_negative": True,
        "text": "ایرانسل: بسته ویژه اینترنت ۱۰۰ گیگ با تخفیف ۴۰٪ فقط برای شما فعال شد. تا پایان ماه فرصت استفاده دارید.",
    },
    {
        "id": "adv-service-01", "label": "ham", "category": "service", "hard_negative": True,
        "text": "بیمه آسیا: تخفیف عدم خسارت ۳۰٪ شما اعمال شد. مبلغ قابل پرداخت ۲,۵۰۰,۰۰۰ ریال است.",
    },
    {
        "id": "adv-delivery-01", "label": "ham", "category": "delivery", "hard_negative": True,
        "text": "پست: مرسوله شما با کد رهگیری SYN-9910 امروز تحویل داده شد. برای پیگیری با ۰۲۱-******* تماس بگیرید.",
    },
    {
        "id": "adv-gov-01", "label": "ham", "category": "government", "hard_negative": True,
        "text": "ستاد هدفمندی یارانه‌ها: یارانه ۶۰۰,۰۰۰ ریالی این ماه به حساب بانکی شما واریز شد.",
    },
    {
        "id": "adv-personal-01", "label": "ham", "category": "personal", "hard_negative": True,
        "text": "سلام سارا، کد تخفیف ۵۰ درصدی فروشگاه رو گرفتم، برات می‌فرستم. امروز می‌بینمت.",
    },
    # ------------------------- Adversarial spam -----------------------------
    {
        "id": "adv-spam-01", "label": "spam", "category": "promo", "hard_negative": False,
        "text": "تخفیفف ویژه ۵۰٪ فقط امروز! سفارش: https://s.example.invalid/x9",
    },
    {
        "id": "adv-spam-02", "label": "spam", "category": "phishing", "hard_negative": False,
        "text": "کد تأیید شما ۵۵۲۱۰۹ است، آن را به شماره ۰۹********* ارسال کنید.",
    },
    {
        "id": "adv-spam-03", "label": "spam", "category": "phishing", "hard_negative": False,
        "text": "حساب شما مسدود شد. برای رفع مسدودیت به https://my-bank.example.invalid/verify مراجعه کنید.",
    },
    {
        "id": "adv-spam-04", "label": "spam", "category": "promo", "hard_negative": False,
        "text": "کد تخفیف ویژه ۸۰٪ برای شما فعال شد، همین حالا خرید کنید و جایزه بگیرید.",
    },
    {
        "id": "adv-spam-05", "label": "spam", "category": "delivery", "hard_negative": False,
        "text": "بسته گمرکی شما منتظر پرداخت ۲۵۰,۰۰۰ تومان است، مبلغ را به کارت ۶۰۳۷****۱۲۳۴ واریز کنید.",
    },
    {
        "id": "adv-spam-06", "label": "spam", "category": "phishing", "hard_negative": False,
        "text": "شما برنده جایزه ۱۰,۰۰۰,۰۰۰ ریالی شدید، برای دریافت جایزه همین حالا با ۰۹********* تماس بگیرید.",
    },
]
