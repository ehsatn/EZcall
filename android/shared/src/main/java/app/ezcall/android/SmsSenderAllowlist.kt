package app.ezcall.android

/**
 * A curated public-fact allowlist entry. Aliases are compared against [SmsGuardText.normalizeSender]
 * and cover Iranian and English spellings commonly used as SMS sender IDs.
 */
data class TrustedSenderEntry(
    val id: String,
    val label: String,
    val category: SmsCategory,
    val aliases: Set<String>,
    val numbers: Set<String> = emptySet(),
    val prefixes: Set<String> = emptySet(),
)

/**
 * Maintainable seed allowlist for Iranian public services, banks, payment networks, mobile/telecom
 * operators, delivery companies and government/utility senders. Add new public senders here; do not
 * put user-specific contacts in this list.
 *
 * Sources and limitations: names and spellings are public organization names, not a proprietary
 * caller-ID database. Numeric short codes and number prefixes are included only when they can be
 * verified from the organization's official public information; uncertain bank/operator short codes
 * are intentionally omitted rather than guessed. The emergency entry uses the publicly published
 * 110/112/115/125 emergency lines. Before adding a number or prefix, verify it against the entity's
 * official public website and add a comment noting the source. Unknown senders fall back to content
 * classification, so omitting a short code does not disable spam protection.
 */
object SmsSenderAllowlist {
    val entries: List<TrustedSenderEntry> = listOf(
        // Banks
        bank("bank-melli", "Bank Melli", "bankmelli", "melli", "mellibank", "بانک ملی", "بانک ملی ایران"),
        bank("bank-mellat", "Bank Mellat", "bankmellat", "mellat", "mellatbank", "بانک ملت"),
        bank("bank-saderat", "Bank Saderat", "banksaderat", "saderat", "saderatbank", "بانک صادرات", "صادرات"),
        bank("bank-sepah", "Bank Sepah", "banksepah", "sepah", "sepahbank", "بانک سپه"),
        bank("bank-tejarat", "Bank Tejarat", "banktejarat", "tejarat", "tejaratbank", "بانک تجارت"),
        bank("bank-refah", "Bank Refah", "bankrefah", "refah", "refahbank", "بانک رفاه", "رفاه کارگران"),
        bank("bank-keshavarzi", "Bank Keshavarzi", "bankkeshavarzi", "keshavarzi", "keshavarzibank", "بانک کشاورزی"),
        bank("bank-maskan", "Bank Maskan", "bankmaskan", "maskan", "maskanbank", "بانک مسکن"),
        bank("bank-post", "Post Bank", "postbank", "bankpost", "پست بانک"),
        bank("bank-parsian", "Bank Parsian", "bankparsian", "parsian", "parsianbank", "بانک پارسیان", "پارسیان"),
        bank("bank-pasargad", "Bank Pasargad", "bankpasargad", "pasargad", "pasargadbank", "بانک پاسارگاد", "پاسارگاد"),
        bank("bank-saman", "Bank Saman", "banksaman", "saman", "samanbank", "بانک سامان", "سامان"),
        bank("bank-shahr", "Bank Shahr", "bankshahr", "shahrbank", "بانک شهر"),
        bank("bank-ayandeh", "Bank Ayandeh", "bankayandeh", "ayandeh", "ayandehbank", "بانک آینده"),
        bank("bank-sina", "Bank Sina", "banksina", "sinabank", "بانک سینا", "سینا"),
        bank("bank-mehr", "Bank Mehr Iran", "bankmehr", "mehriran", "mehriranbank", "بانک مهر ایران", "مهر ایران"),
        bank("bank-resalat", "Bank Resalat", "bankresalat", "resalat", "resalatbank", "بانک قرض الحسنه رسالت", "رسالت"),
        bank("bank-blu", "Blu Bank", "blu", "blubank", "بلو", "بانک بلو"),
        bank("bank-karafarin", "Bank Karafarin", "bankkarafarin", "karafarin", "karafarinbank", "بانک کارآفرین"),
        bank("bank-tosee", "Bank Tose'e", "toseebank", "banktosee", "tosee", "بانک توسعه", "توسعه تعاون"),
        bank("bank-sanat", "Bank Sanat", "sanatmadani", "banksanat", "صنعت و معدن"),

        // Payment and card networks / gateways
        payment("shaparak", "Shaparak", "shaparak", "شاپرک", "شاپرک شبکه پرداخت"),
        payment("asan-pardakht", "Asan Pardakht", "asanpardakht", "آسان پرداخت", "آسانپرداخت"),
        payment("beh-pardakht", "Beh Pardakht Mellat", "behpardakht", "به پرداخت", "بهپرداخت"),
        payment("sepehr", "Sepehr", "sepehr", "سپهر", "پرداخت الکترونیک سپهر"),
        payment("zarinpal", "ZarinPal", "zarinpal", "زرین پال", "زرینپال"),
        payment("idpay", "IDPay", "idpay", "آیدی پی"),
        payment("nextpay", "NextPay", "nextpay", "نکست پی"),
        payment("payping", "PayPing", "payping", "پی پینگ"),
        payment("pna", "PNA", "pna", "pnapay", "پرداخت نوین"),
        payment("saman-kish", "Saman Kish", "samankish", "سامان کیش"),
        payment("fanava", "Fanava", "fanavacard", "فن آوا", "فناوا"),
        payment("sep", "Samane Pardakht", "samanehpardakht", "پرداخت الکترونیک سامان", "سپ"),

        // Mobile and telecom operators
        operator("operator-mci", "Hamrah-e Aval / MCI", "mci", "hamrahaval", "hamraheaval", "همراه اول"),
        operator("operator-irancell", "Irancell", "irancell", "mtn", "mtnirancell", "ایرانسل"),
        operator("operator-rightel", "Rightel", "rightel", "رایتل"),
        operator("operator-samantel", "Samantel", "samantel", "سامانتل"),
        operator("telecom-shatel", "Shatel", "shatel", "شاتل"),
        operator("telecom-asiatech", "Asiatech", "asiatech", "آسیاتک"),
        operator("telecom-parsonline", "ParsOnline", "parsonline", "پارس آنلاین", "پارس‌آنلاین"),
        operator("telecom-mokhaberat", "Mokhaberat / TCI", "mokhaberat", "tci", "مخابرات", "شرکت مخابرات"),
        operator("telecom-fava", "FAVA", "fava", "فاوا"),

        // Delivery and postal services
        delivery("delivery-post", "Iran Post", "iranpost", "post", "پست", "پست ایران", "شرکت ملی پست"),
        delivery("delivery-tipax", "Tipax", "tipax", "تیپاکس"),
        delivery("delivery-chapar", "Chapar", "chapar", "چاپار"),
        delivery("delivery-alopeyk", "AloPeyk", "alopeyk", "الوپیک"),
        delivery("delivery-mihan", "Mihan Post", "mihanpost", "پست میهن"),
        delivery("delivery-peyk", "Peyk", "peyk", "پیک"),

        // Government, emergency and public services
        government("gov-police", "Police", "police", "پلیس", "نیروی انتظامی", "راهور", "پلیس راهور"),
        emergency("gov-emergency", "Emergency", "emergency", "اورژانس", "اورژانس ۱۱۵"),
        emergency("gov-fire", "Fire Department", "fire", "آتش نشانی", "آتشنشانی"),
        government("gov-judiciary", "Judiciary / Sana", "judiciary", "sana", "adliran", "قوه قضاییه", "ثنا", "عدل ایران", "ابلاغیه"),
        government("gov-registry", "Civil Registry", "registry", "ثبت احوال", "سازمان ثبت احوال", "گذرنامه"),
        government("gov-tax", "Tax Administration", "tax", "مالیات", "سازمان امور مالیاتی", "مالیات بر ارزش افزوده").copy(category = SmsCategory.BILL),
        government("gov-social-security", "Social Security", "socialsecurity", "tamin ejtemaei", "تامین اجتماعی", "تأمین اجتماعی", "بیمه تامین اجتماعی").copy(category = SmsCategory.BILL),
        government("gov-health", "Health Insurance", "healthinsurance", "بیمه سلامت", "خدمات درمانی").copy(category = SmsCategory.BILL),
        government("gov-municipality", "Municipality", "municipality", "شهرداری").copy(category = SmsCategory.BILL),
        government("gov-subsidy", "Subsidy", "subsidy", "یارانه", "خانواده حمایتی"),
        government("gov-education", "Education / Exams", "sanjeesh", "سنجش", "آموزش و پرورش", "دانشگاه"),
        government("gov-labour", "Labour / Employment", "labour", "وزارت کار", "اداره کار", "بیمه بیکاری").copy(category = SmsCategory.BILL),

        // Utilities and billing
        bill("bill-power", "Power Utility", "tavanir", "bargh", "power", "توانیر", "برق", "شرکت توزیع برق"),
        bill("bill-gas", "Gas Utility", "nigc", "gas", "گاز", "شرکت گاز", "گاز ایران"),
        bill("bill-water", "Water Utility", "abfa", "water", "آبفا", "آب و فاضلاب", "شرکت آب"),
    )

    private val index = SmsSenderAllowlistIndex(entries)

    /** Returns the trusted entry matching [sender], if any. */
    fun lookup(sender: String): TrustedSenderEntry? = index.lookup(sender)

    fun isTrusted(sender: String): Boolean = lookup(sender) != null

    private fun bank(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.BANKING, aliases.toSet())

    private fun payment(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.PAYMENT, aliases.toSet())

    private fun operator(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.OPERATOR, aliases.toSet())

    private fun delivery(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.DELIVERY, aliases.toSet())

    private fun government(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.GOVERNMENT, aliases.toSet())

    private fun emergency(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.GOVERNMENT, aliases.toSet(), numbers = setOf("110", "112", "115", "125"))

    private fun bill(id: String, label: String, vararg aliases: String) =
        TrustedSenderEntry(id, label, SmsCategory.BILL, aliases.toSet())
}

/**
 * Prebuilt alias, number and prefix index for a sender allowlist. Lookup normalizes the sender key
 * so +98, 0098, national 0-prefixed and Persian/Arabic digit forms resolve to the same entry.
 */
internal class SmsSenderAllowlistIndex(entries: List<TrustedSenderEntry>) {
    private val byAlias: Map<String, TrustedSenderEntry>
    private val byNumber: Map<String, TrustedSenderEntry>
    private val prefixEntries: List<Pair<String, TrustedSenderEntry>>

    init {
        val aliasIndex = HashMap<String, TrustedSenderEntry>()
        val numberIndex = HashMap<String, TrustedSenderEntry>()
        val prefixes = mutableListOf<Pair<String, TrustedSenderEntry>>()
        for (entry in entries) {
            for (alias in entry.aliases) {
                val key = SmsGuardText.normalizeSender(alias)
                if (key.isNotEmpty()) aliasIndex.putIfAbsent(key, entry)
            }
            for (number in entry.numbers) {
                val key = SmsGuardText.normalizeSender(number)
                if (key.isNotEmpty()) numberIndex.putIfAbsent(key, entry)
            }
            for (prefix in entry.prefixes) {
                val key = SmsGuardText.normalizeSender(prefix)
                if (key.isNotEmpty()) prefixes.add(key to entry)
            }
        }
        byAlias = aliasIndex
        byNumber = numberIndex
        prefixEntries = prefixes.sortedByDescending { it.first.length }
    }

    fun lookup(sender: String): TrustedSenderEntry? {
        val key = SmsGuardText.normalizeSender(sender)
        if (key.isEmpty()) return null
        byAlias[key]?.let { return it }
        byNumber[key]?.let { return it }
        for ((prefix, entry) in prefixEntries) {
            if (key.startsWith(prefix) && key.length > prefix.length) return entry
        }
        return null
    }
}
