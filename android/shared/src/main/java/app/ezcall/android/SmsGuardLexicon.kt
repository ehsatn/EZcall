package app.ezcall.android

/** Shared keyword and URL vocabulary for the deterministic rules and feature scorer. */
internal object SmsGuardLexicon {
    private fun phrase(term: String): String = term.trim().split(Regex("\\s+"))
        .joinToString("\\s+") { Regex.escape(it) }

    private fun regexOf(terms: Collection<String>): Regex {
        val alternatives = terms.asSequence()
            .map { SmsGuardText.normalize(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sortedByDescending { it.length }
            .joinToString("|") { phrase(it) }
        return Regex("(?<![\\p{L}\\p{M}\\p{N}])($alternatives)(?![\\p{L}\\p{M}\\p{N}])")
    }

    val promoHigh: Regex = regexOf(listOf(
        "تخفیف ویژه", "تخفیف", "حراج", "جشنواره", "فروش ویژه", "پیشنهاد ویژه", "قرعه کشی",
        "جایزه", "برنده", "رایگان", "وام", "تسهیلات", "بدون ضامن", "سود تضمینی", "سرمایه گذاری",
        "ارز دیجیتال", "درآمد", "استخدام", "کد تخفیف", "فقط امروز", "فرصت محدود", "ارسال رایگان",
        "فروش اقساطی", "نمایندگی", "cashback", "discount", "sale", "special offer", "lottery",
        "winner", "prize", "coupon", "free", "loan", "crypto", "invest", "earn money", "hiring",
        "promo", "giveaway", "limited offer", "buy now", "order now"
    ))
    val promoGeneric: Regex = regexOf(listOf(
        "خرید", "فروش", "سفارش", "محصول", "ویژه", "درصد", "همین حالا", "ثبت نام", "کلیک کنید",
        "لینک", "order", "buy", "shop", "offer", "deal", "save", "register", "today only"
    ))
    val urgency: Regex = regexOf(listOf(
        "فوری", "فقط امروز", "امروز", "محدود", "آخرین فرصت", "تا پایان", "همین حالا", "به زودی",
        "فرصت محدود", "urgent", "act now", "today only", "limited time", "last chance", "expires", "hurry"
    ))
    val cta: Regex = regexOf(listOf(
        "کلیک کنید", "ثبت نام کنید", "سفارش دهید", "برای خرید", "لینک", "تماس بگیرید", "ارسال کنید",
        "click here", "click", "register", "order now", "buy now", "call now", "apply", "reply yes", "shop now"
    ))
    val bank: Regex = regexOf(listOf(
        "تراکنش", "واریز", "برداشت", "انتقال", "کارت به کارت", "موجودی", "مانده", "حساب", "کارت",
        "خرید", "پرداخت", "مبلغ", "ریال", "تومان", "درگاه", "رسید", "صورتحساب", "صورت حساب", "قسط",
        "وام", "سود", "سپرده", "شبا", "transaction", "balance", "deposit", "withdrawal", "transfer",
        "card", "account", "payment", "purchase", "amount", "rial", "debit", "credit", "statement",
        "receipt", "installment"
    ))
    val bankCore: Regex = regexOf(listOf(
        "تراکنش", "واریز", "برداشت", "انتقال", "موجودی", "مانده", "حساب", "کارت", "خرید",
        "درگاه", "رسید", "قسط", "سپرده", "شبا", "transaction", "balance", "deposit", "withdrawal",
        "transfer", "card", "account", "purchase", "debit", "credit", "statement", "receipt", "installment"
    ))
    val payment: Regex = regexOf(listOf(
        "پرداخت موفق", "پرداخت ناموفق", "پرداخت اینترنتی", "درگاه پرداخت", "رسید پرداخت",
        "تراکنش موفق", "کارت به کارت", "انتقال کارت به کارت", "payment successful", "payment failed",
        "online payment", "card to card", "paid", "checkout", "payment receipt"
    ))
    val bill: Regex = regexOf(listOf(
        "قبض", "صورت حساب", "صورتحساب", "مالیات", "عوارض", "جریمه", "خلافی", "شهرداری", "آبفا",
        "آب و فاضلاب", "برق", "گاز", "تلفن ثابت", "بیمه", "تامین اجتماعی", "اظهارنامه", "ارزش افزوده",
        "bill", "invoice", "tax", "utility", "fine", "municipal", "insurance", "tax return"
    ))
    val delivery: Regex = regexOf(listOf(
        "مرسوله", "بسته پستی", "بسته", "پستی", "پست", "پیک", "تحویل", "رهگیری", "بارکد",
        "ارسال شد", "در راه", "توزیع", "shipment", "parcel", "delivery", "package", "tracking",
        "courier", "postal"
    ))
    val operator: Regex = regexOf(listOf(
        "اینترنت", "بسته اینترنت", "بسته ترافیک", "ترافیک", "حجم", "گیگ", "مگابایت", "شارژ",
        "اعتبار", "سیم کارت", "سیمکارت", "تمدید", "قبض تلفن", "تعرفه", "سرویس", "adsl",
        "اینترنت خانگی", "internet", "data package", "recharge", "top up", "sim", "tariff",
        "credit", "traffic", "mobile", "operator"
    ))
    val government: Regex = regexOf(listOf(
        "پلیس", "راهور", "قوه قضاییه", "ابلاغیه", "ثنا", "ثبت احوال", "گذرنامه", "نظام وظیفه",
        "سربازی", "یارانه", "تامین اجتماعی", "بیمه", "خدمات درمانی", "شهرداری", "جریمه", "خلافی",
        "سامانه", "دولت", "وزارت", "استانداری", "فرمانداری", "دادگستری", "government", "police",
        "court", "passport", "subsidy", "social security", "emergency", "municipality", "ministry"
    ))
    val otpStrong: Regex = regexOf(listOf(
        "کد ورود", "کد تایید", "کد تصدیق", "کد احراز هویت", "کد فعال سازی", "کد اعتبار سنجی",
        "کد امنیتی", "کد یک بار مصرف", "رمز ورود", "رمز یک بار مصرف", "رمز پویا", "رمز موقت",
        "رمز دوم", "رمز امنیتی", "verification code", "login code", "sign in code", "signin code",
        "one time password", "one time code", "one-time password", "one-time code", "security code",
        "authentication code", "auth code", "otp", "passcode"
    ))
    val otpGeneric: Regex = regexOf(listOf("کد", "رمز", "code", "pin", "password"))
    val nonLoginCode: Regex = regexOf(listOf(
        "کد تخفیف", "کد سفارش", "کد رهگیری", "کد پیگیری", "کد مرسوله", "کد پستی", "کد معرف",
        "کد معرفی", "کد کالا", "کد محصول", "کد تراکنش", "کد شعبه", "شماره پیگیری", "شماره سفارش",
        "شماره مرسوله", "order code", "tracking code", "postal code", "zip code", "discount code",
        "coupon code", "referral code", "product code", "invoice number", "tracking number",
        "order number"
    ))
    val otpSendAway: Regex = Regex(
        "(?:" +
            // Persian/Arabic: require imperative/request verb at a word boundary so first-person or
            // future forms such as "ارسال کنم" and "بفرستم" do not match. Read-aloud verbs are
            // checked separately in SmsGuard so reading from the received message can be excluded.
            "(?<![\\p{L}\\p{M}])(?:کد|رمز)(?![\\p{L}\\p{M}])[^.!?\\n]{0,90}?" +
            "(?:ارسال کنید|ارسال نمایید|بفرستید|اعلام کنید|به اشتراک بگذارید|" +
            "در اختیار (?:ما|دیگران|کسی)?\\s*(?:قرار دهید|قرار بدهید|بگذارید)|بازگو کنید|" +
            "ارسال کن|بفرست|اعلام کن)(?![\\p{L}\\p{M}])|" +
            // English code-first: code/OTP followed by an imperative request verb, e.g.
            // "Code: 12345 send it to me", "OTP 12345 please send to me", or "OTP send".
            // Negative/passive first-person forms such as "do not share" or "we will send" and
            // opt-out instructions stripped beforehand are not requests.
            "(?:code|otp|password|pin)\\b[^.!?\\n]{0,70}?" +
            "(?<!\\bwill\\s)(?<!\\bwe\\s)(?<!\\bi\\s)(?<!\\byou\\s)" +
            "(?:(?:please|pls|kindly)\\s+|(?:can|could|would)\\s+you\\s+)?" +
            "(?<!\\bnot\\s)(?<!\\bnever\\s)(?<!\\bdon't\\s)(?<!\\bwon't\\s)(?<!\\bto\\s)" +
            "(?:send|share|reply|provide|give|tell|forward|text)\\b|" +
            // English verb-first: require a request/imperative verb that takes the code as its
            // object, at the start of a sentence or after a polite/modal marker, so "I will send
            // you the code" or "OTP 12345 reply STOP" are not treated as requests.
            "(?:please\\s+|pls\\s+|kindly\\s+|can\\s+you\\s+|could\\s+you\\s+|would\\s+you\\s+|will\\s+you\\s+|" +
            "you\\s+(?:must|should|need\\s+to|have\\s+to)\\s+|(?:^|[.!?;:,\\n]\\s*))" +
            "(?:send|share|reply|provide|give|tell|forward|text)\\b[^.!?\\n]{0,45}?" +
            "(?:code|otp|password|pin)\\b" +
            ")",
        RegexOption.IGNORE_CASE
    )
    val enterCodeAction: Regex = regexOf(listOf(
        "وارد کنید", "وارد شوید", "کلیک", "کلیک کنید", "دنبال کنید", "enter", "click", "visit",
        "verify code", "confirm code", "open link"
    ))
    val passwordTerms: Regex = regexOf(listOf(
        "رمز عبور", "رمز دوم", "رمز پویا", "رمز اینترنتی", "رمز کارت", "رمز حساب", "رمز شبا",
        "cvv2", "cv2", "cvv", "cvc", "password", "passcode", "online password"
    ))
    val cardTerms: Regex = regexOf(listOf(
        "شماره کارت", "اطلاعات کارت", "اطلاعات حساب", "شماره حساب", "شماره شبا", "تاریخ انقضا",
        "کد امنیتی کارت", "card number", "card details", "bank details", "account number", "iban",
        "sheba", "expiry date", "security code"
    ))
    val credentialVerbs: Regex = regexOf(listOf(
        "ارسال کنید", "ارسال نمایید", "بفرستید", "اعلام کنید", "وارد کنید", "وارد نمایید",
        "تکمیل کنید", "ثبت کنید", "در اختیار", "بدهید", "بنویسید", "بازگو کنید", "send", "share",
        "provide", "enter", "submit", "confirm", "update", "verify", "give", "reply"
    ))
    val accountThreat: Regex = regexOf(listOf(
        "حساب شما مسدود", "کارت شما مسدود", "حساب مسدود", "حساب تعلیق", "تعلیق حساب",
        "غیرفعال شدن حساب", "مسدود خواهد شد", "تعلیق خواهد شد", "احراز هویت مجدد",
        "به روزرسانی اطلاعات", "بروزرسانی اطلاعات", "فعال سازی حساب", "فعالسازی حساب",
        "account suspended", "account blocked", "account locked", "card blocked", "card suspended",
        "verify your account", "confirm your identity", "update your details", "reactivate your account"
    ))
    val actionRequest: Regex = regexOf(listOf(
        "کلیک کنید", "کلیک", "وارد شوید", "ورود به", "ثبت نام", "تایید کنید", "فعال کنید",
        "پرداخت کنید", "واریز کنید", "به روزرسانی کنید", "پیگیری کنید", "click", "login", "log in",
        "sign in", "verify", "confirm", "update", "activate", "pay now", "visit", "open link"
    ))
    val percentOff: Regex = Regex("(?:[0-9]{1,3}\\s*(?:%|درصد|percent))")
    val moneyAmount: Regex = Regex("(?:[0-9][0-9,\\.]{2,}\\s*(?:ریال|تومان|rial|irr|toman))")
    val maskedCard: Regex = Regex("(?:(?:\\*|x|•){2,}\\s*[0-9]{4})")
    val strongTransaction: Regex = Regex(
        "(?:(?:واریز|برداشت|انتقال|پرداخت|خرید|موجودی|مانده)[^.!?\\n]{0,45}(?:شد|شدند|موفق|انجام|ثبت|ریال|تومان|:[ ]*[0-9])|" +
            "(?:deposit|withdrawal|payment|purchase|transfer|balance|debited|credited)[^.!?\\n]{0,45}(?:successful|completed|was|is|:?[ ]*[0-9]))",
        RegexOption.IGNORE_CASE
    )
    val greeting: Regex = regexOf(listOf(
        "سلام", "سلام علیکم", "خوبی", "چطوری", "ممنون", "مرسی", "hello", "hi", "how are you", "thanks"
    ))
    val suspiciousTlds: Set<String> = SmsGuardLinkVocabulary.suspiciousTlds
    val shortenerDomains: Set<String> = SmsGuardLinkVocabulary.shortenerDomains

    data class Hits(val count: Int, val distinct: Int)
    private val warningWhitespace = Regex("\\s+")

    fun hits(regex: Regex, text: String): Hits {
        if (text.isEmpty()) return Hits(0, 0)
        var count = 0
        val distinct = HashSet<String>()
        for (match in regex.findAll(text)) {
            count++
            distinct.add(warningWhitespace.replace(match.value, " "))
        }
        return Hits(count, distinct.size)
    }

    fun matches(regex: Regex, text: String): Boolean = regex.containsMatchIn(text)
}

/** Link reputation analysis shared by the rule engine and the linear feature extractor. */
internal data class SmsLinkAnalysis(
    val links: List<String>,
    val suspiciousTld: List<String>,
    val shorteners: List<String>,
    val rawIps: List<String>,
    val phishingLinks: List<String>,
) {
    val hasSuspicious: Boolean get() = suspiciousTld.isNotEmpty() || shorteners.isNotEmpty() || rawIps.isNotEmpty()
    val count: Int get() = links.size
}

internal object SmsGuardLinks {
    private val rawIpv4 = Regex("^(?:\\d{1,3}\\.){3}\\d{1,3}$")

    fun analyze(links: List<String>): SmsLinkAnalysis {
        if (links.isEmpty()) return SmsLinkAnalysis(emptyList(), emptyList(), emptyList(), emptyList(), emptyList())
        val suspicious = ArrayList<String>()
        val shorteners = ArrayList<String>()
        val ips = ArrayList<String>()
        val phishing = ArrayList<String>()
        for (link in links) {
            val host = SmsGuardText.linkHost(link)
            if (host.isEmpty()) continue
            val isIp = rawIpv4.matches(host) || host.startsWith("[") && host.endsWith("]")
            val isShortener = SmsGuardLexicon.shortenerDomains.any { host == it || host.endsWith(".$it") }
            val tld = host.substringAfterLast('.', "")
            val isSuspiciousTld = tld.isNotEmpty() && tld in SmsGuardLexicon.suspiciousTlds
            if (isIp) ips.add(host)
            if (isShortener) shorteners.add(host)
            if (isSuspiciousTld && !isShortener) suspicious.add(host)
            if (isIp || isShortener || isSuspiciousTld) phishing.add(link)
        }
        return SmsLinkAnalysis(links, suspicious, shorteners, ips, phishing)
    }
}
