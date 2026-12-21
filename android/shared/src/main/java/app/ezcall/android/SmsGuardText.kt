package app.ezcall.android

import java.text.Normalizer
import java.util.Locale

/**
 * Persian/Arabic aware text normalization and extraction helpers used by the SMS guard.
 * Everything here is pure Kotlin and independent of Android resources.
 */
object SmsGuardText {
    private val whitespace = Regex("[\\s\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000]+")
    private val tokenPattern = Regex("[\\p{L}\\p{M}\\p{N}]+")
    private val schemeLink = Regex("(?i)\\b(?:https?://|www\\.)[^\\s<>\"']+")
    private val bareLink = Regex(
        "(?i)(?<![\\p{L}\\p{N}@._-])(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+" +
            "(?:com|net|org|ir|info|biz|co|me|app|io|dev|site|online|shop|store|xyz|top|click|link|live|" +
            "icu|buzz|monster|rest|cfd|sbs|bond|cyou|tk|ml|ga|cf|gq|invalid|test|example|work|support|" +
            "win|bid|loan|download|stream|zip|mov|pro|club|vip|wang|tech|space|website|fit|life|world|" +
            "today|news|email|services|solutions|agency|digital|media|network|systems|ly|gd|st|cc|ru|ink|lat|gl)" +
            "(?![\\p{L}\\p{N}-])(?:/[^\\s<>\"']*)?"
    )
    private val iranianMobile = Regex("(?<![0-9+])(?:(?:\\+98|0098|98|0)?9[0-9]{9})(?![0-9])")
    private val landline = Regex("(?<![0-9])(?:0[1-8][0-9]{1,2}[- ]?[0-9]{7,8})(?![0-9])")
    private val numericSender = Regex("\\+?[0-9]+")
    private val senderSeparators = Regex("[\\s\\-_().]")
    private val trailingLinkPunctuation = charArrayOf('.', ',', ';', ':', '!', '?', ')', '(', ']', '}', '>', '»', '…', '،', '؛')

    /** Converts Arabic-Indic and Extended Arabic-Indic (Persian) digits to ASCII digits. */
    fun digitsToAscii(input: String): String {
        var changed = false
        val builder = StringBuilder(input.length)
        for (character in input) {
            val mapped = when (character) {
                in '\u0660'..'\u0669' -> {
                    changed = true
                    ('0' + (character.code - 0x0660))
                }
                in '\u06F0'..'\u06F9' -> {
                    changed = true
                    ('0' + (character.code - 0x06F0))
                }
                else -> character
            }
            builder.append(mapped)
        }
        return if (changed) builder.toString() else input
    }

    /**
     * Normalizes Persian/Arabic variants, digits, invisible characters, surrounding whitespace and
     * case. Zero-width non-joiners are converted to ordinary spaces so tokens such as
     * "کد‌ورود" and "کد ورود" match the same keywords.
     */
    fun normalize(input: String, maxChars: Int = Int.MAX_VALUE): String {
        if (input.isEmpty()) return ""
        val bounded = if (input.length > maxChars) input.take(maxChars) else input
        val folded = foldVariants(digitsToAscii(bounded))
        val decomposed = Normalizer.normalize(folded, Normalizer.Form.NFC)
        val cleaned = StringBuilder(decomposed.length)
        for (character in decomposed) {
            val code = character.code
            when {
                character == '\u200C' || character == '\u200D' -> cleaned.append(' ')
                character == '\u0640' -> Unit
                code == 0x061C || code == 0x200B || code == 0x200E || code == 0x200F ||
                    code == 0xFEFF || code in 0x2060..0x2064 || code in 0x2066..0x2069 -> Unit
                code in 0x064B..0x065F || code == 0x0670 -> Unit
                character == '،' -> cleaned.append(',')
                character == '؛' -> cleaned.append(';')
                character == '؟' -> cleaned.append('?')
                character == '：' -> cleaned.append(':')
                character == '–' || character == '—' || character == '‐' || character == '‑' -> cleaned.append('-')
                else -> cleaned.append(character)
            }
        }
        return whitespace.replace(cleaned, " ").trim().lowercase(Locale.ROOT)
    }

    private fun foldVariants(input: String): String = buildString(input.length) {
        for (character in input) {
            append(
                when (character) {
                    'ك' -> 'ک'
                    'ي', 'ى', 'ئ' -> 'ی'
                    'أ', 'إ', 'آ', 'ٱ', 'ٲ', 'ٳ' -> 'ا'
                    'ؤ' -> 'و'
                    'ة', 'ۀ' -> 'ه'
                    'ہ' -> 'ه'
                    'ے' -> 'ی'
                    else -> character
                }
            )
        }
    }

    /**
     * Canonical sender key used by local black/whitelists and the trusted allowlist. Numeric
     * Iranian mobile numbers are folded to the +98 form; short codes remain plain digits.
     */
    fun normalizeSender(address: String): String {
        val normalized = normalize(address)
        if (normalized.isEmpty()) return ""
        val compact = senderSeparators.replace(normalized, "")
        if (!numericSender.matches(compact)) return compact
        val digits = compact.filter(Char::isDigit)
        if (digits.isEmpty()) return ""
        return when {
            digits.startsWith("0098") -> "+98" + digits.drop(4)
            digits.length == 12 && digits.startsWith("98") -> "+98" + digits.drop(2)
            digits.length == 11 && digits.startsWith("09") -> "+98" + digits.drop(1)
            compact.startsWith('+') -> "+$digits"
            else -> digits
        }
    }

    fun tokenize(normalizedOrRaw: String, limit: Int = Int.MAX_VALUE): List<String> {
        if (normalizedOrRaw.isEmpty() || limit <= 0) return emptyList()
        val tokens = ArrayList<String>()
        for (match in tokenPattern.findAll(normalizedOrRaw)) {
            tokens.add(match.value)
            if (tokens.size >= limit) break
        }
        return tokens
    }

    /** Extracts URLs, www links and bare domains in order of appearance without duplicates. */
    fun extractLinks(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val found = linkedSetOf<String>()
        val schemeRanges = ArrayList<IntRange>()
        for (match in schemeLink.findAll(text)) {
            schemeRanges.add(match.range)
            addLink(found, match.value)
        }
        for (match in bareLink.findAll(text)) {
            val range = match.range
            if (schemeRanges.any { range.first <= it.last && range.last >= it.first }) continue
            val precededByScheme = text.regionMatches(
                maxOf(0, range.first - 7), "http://", 0, 7, ignoreCase = true
            ) || text.regionMatches(
                maxOf(0, range.first - 8), "https://", 0, 8, ignoreCase = true
            )
            if (!precededByScheme) addLink(found, match.value)
        }
        return found.toList()
    }

    private fun addLink(target: MutableSet<String>, raw: String) {
        var value = raw.trim().trimEnd(*trailingLinkPunctuation)
        while (value.endsWith(")") && value.count { it == '(' } < value.count { it == ')' }) {
            value = value.dropLast(1)
        }
        if (value.length >= 4) target.add(value.lowercase(Locale.ROOT))
    }

    /**
     * Extracts Iranian mobile and landline numbers from normalized text. Short codes and OTP-like
     * tokens are intentionally ignored.
     */
    fun extractPhones(normalizedText: String): List<String> {
        if (normalizedText.isEmpty()) return emptyList()
        val found = linkedSetOf<String>()
        for (match in iranianMobile.findAll(normalizedText)) found.add(match.value)
        for (match in landline.findAll(normalizedText)) found.add(match.value)
        return found.toList()
    }

    /** Returns the host part of a link without scheme, port or path. */
    fun linkHost(link: String): String {
        val authority = link.substringAfter("://", link).removePrefix("www.")
            .substringBefore('/').substringBefore('?').substringBefore('#')
        val hostPort = authority.substringAfterLast('@')
        val host = if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            if (close > 0) hostPort.substring(0, close + 1) else ""
        } else hostPort.substringBefore(':')
        return host.trimEnd('.').lowercase(Locale.ROOT)
    }

    fun containsUrlLike(normalizedText: String): Boolean = extractLinks(normalizedText).isNotEmpty()
}
