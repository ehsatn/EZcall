package app.ezcall.android

import java.util.Locale
import kotlin.math.exp
import kotlin.math.roundToInt

/** Feature vector computed deterministically from normalized SMS text and extracted links. */
data class SmsFeatureVector(
    val explicit: Map<String, Double>,
    val hashed: Map<Int, Double>,
)

/** Optional tiny offline classifier hook. Hosts may replace the default conservative scorer. */
interface SmsFeatureClassifier {
    fun predict(normalizedText: String, links: List<String> = emptyList(),
                config: SmsGuardConfig = SmsGuardConfig()): Int

    companion object {
        fun default(): SmsFeatureClassifier = LinearSmsFeatureClassifier(SmsLinearModel.conservativeDefault())

        fun fromWeights(text: String): SmsFeatureClassifier =
            LinearSmsFeatureClassifier(SmsLinearModel.parse(text))
    }
}

/** Deterministic sparse feature extraction: named counts plus FNV-1a hashed token buckets. */
object SmsFeatureExtractor {
    fun extract(normalizedText: String, links: List<String>, config: SmsGuardConfig = SmsGuardConfig(),
                dimension: Int = SmsLinearModel.DEFAULT_DIMENSION): SmsFeatureVector {
        require(dimension > 0) { "dimension must be positive" }
        val promoHigh = SmsGuardLexicon.hits(SmsGuardLexicon.promoHigh, normalizedText)
        val promoGeneric = SmsGuardLexicon.hits(SmsGuardLexicon.promoGeneric, normalizedText)
        val urgency = SmsGuardLexicon.hits(SmsGuardLexicon.urgency, normalizedText)
        val cta = SmsGuardLexicon.hits(SmsGuardLexicon.cta, normalizedText)
        val bank = SmsGuardLexicon.hits(SmsGuardLexicon.bank, normalizedText)
        val linkAnalysis = SmsGuardLinks.analyze(links)
        val explicit = HashMap<String, Double>()
        explicit["promo"] = minOf(promoHigh.distinct + promoGeneric.distinct * 0.5, 8.0)
        explicit["urgency"] = minOf(urgency.count, 4).toDouble()
        explicit["cta"] = minOf(cta.count, 4).toDouble()
        explicit["link"] = minOf(links.size, 4).toDouble()
        explicit["suspicious_link"] = minOf(linkAnalysis.phishingLinks.size, 3).toDouble()
        explicit["percent"] = minOf(SmsGuardLexicon.percentOff.findAll(normalizedText).count(), 3).toDouble()
        explicit["exclamation"] = minOf(normalizedText.count { it == '!' }, 6) * 0.5
        explicit["emoji"] = minOf(countEmoji(normalizedText), 6) * 0.5
        explicit["bank"] = minOf(bank.distinct, 4).toDouble()
        explicit["digits"] = if (normalizedText.isEmpty()) 0.0
        else normalizedText.count { it in '0'..'9' }.toDouble() / normalizedText.length

        val tokens = SmsGuardText.tokenize(normalizedText, config.maxTokens)
        val hashed = HashMap<Int, Double>()
        fun add(feature: String, amount: Double) {
            val bucket = bucketOf(feature, dimension)
            hashed[bucket] = (hashed[bucket] ?: 0.0) + amount
        }
        for (token in tokens) add("t:$token", 1.0)
        var previous: String? = null
        for (token in tokens) {
            if (previous != null) add("b:$previous $token", 0.5)
            previous = token
        }
        return SmsFeatureVector(explicit, hashed)
    }

    /** FNV-1a 32-bit hash with an unsigned modulo; stable across JVMs and Kotlin versions. */
    fun bucketOf(feature: String, dimension: Int): Int {
        require(dimension > 0) { "dimension must be positive" }
        var hash = 0x811C9DC5u
        for (byte in feature.toByteArray(Charsets.UTF_8)) {
            hash = hash xor byte.toUByte().toUInt()
            hash *= 0x01000193u
        }
        return (hash % dimension.toUInt()).toInt()
    }

    private fun countEmoji(text: String): Int {
        var count = 0
        var index = 0
        while (index < text.length) {
            val codePoint = text.codePointAt(index)
            val type = Character.getType(codePoint)
            if (codePoint >= 0x1F000 || type == Character.OTHER_SYMBOL.toInt()) count++
            index += Character.charCount(codePoint)
        }
        return count
    }
}

/**
 * Sparse linear model over explicit features and hashed token buckets. Weights are loaded from a
 * tiny deterministic text format so externally trained weights can be shipped later without code
 * changes:
 *
 * ```
 * # comments are ignored
 * dimension 1024
 * bias -3.0
 * feature promo 0.55
 * bucket 17 0.20
 * ```
 */
data class SmsLinearModel(
    val bias: Double = 0.0,
    val featureWeights: Map<String, Double> = emptyMap(),
    val bucketWeights: Map<Int, Double> = emptyMap(),
    val dimension: Int = DEFAULT_DIMENSION,
) {
    init {
        require(dimension > 0) { "dimension must be positive" }
        require(bias.isFinite()) { "bias must be finite" }
        require(featureWeights.values.all { it.isFinite() }) { "feature weights must be finite" }
        require(bucketWeights.all { (index, weight) -> index in 0 until dimension && weight.isFinite() }) {
            "bucket weights must be finite and within dimension"
        }
    }

    fun probability(vector: SmsFeatureVector): Double {
        var z = bias
        for ((name, value) in vector.explicit) {
            val weight = featureWeights[name] ?: continue
            z += weight * value
        }
        for ((bucket, value) in vector.hashed) {
            val weight = bucketWeights[bucket] ?: continue
            z += weight * value
        }
        return sigmoid(z)
    }

    fun predict(normalizedText: String, links: List<String> = emptyList(),
                config: SmsGuardConfig = SmsGuardConfig()): Int {
        val vector = SmsFeatureExtractor.extract(normalizedText, links, config, dimension)
        return (probability(vector) * 100.0).roundToInt().coerceIn(0, 100)
    }

    companion object {
        const val DEFAULT_DIMENSION = 1024
        private const val MAX_WEIGHT_LINES = 50_000
        private const val MAX_WEIGHT_NAME = 128

        fun conservativeDefault(): SmsLinearModel = SmsLinearModel(
            bias = -3.0,
            featureWeights = mapOf(
                "promo" to 0.55,
                "urgency" to 0.40,
                "cta" to 0.35,
                "link" to 0.30,
                "suspicious_link" to 1.20,
                "percent" to 0.20,
                "exclamation" to 0.10,
                "emoji" to 0.10,
                "bank" to -0.20,
                "digits" to -0.10,
            ),
            bucketWeights = emptyMap(),
            dimension = DEFAULT_DIMENSION,
        )

        /**
         * Parses weights text. Throws [IllegalArgumentException] for malformed or non-finite input
         * so a corrupt update can be rejected instead of silently changing classification.
         */
        fun parse(text: String): SmsLinearModel {
            require(text.length <= 2_000_000) { "weights file is too large" }
            var dimension = DEFAULT_DIMENSION
            var bias = 0.0
            val features = LinkedHashMap<String, Double>()
            val buckets = LinkedHashMap<Int, Double>()
            val pendingBuckets = ArrayList<Pair<Int, Double>>()
            var weightLines = 0
            var sawDirective = false
            for ((lineNumber, rawLine) in text.lineSequence().withIndex()) {
                val line = rawLine.substringBefore('#').trim()
                if (line.isEmpty()) continue
                val parts = line.split(Regex("\\s+"))
                val key = parts[0].lowercase(Locale.ROOT)
                when (key) {
                    "dimension", "hash-dim" -> {
                        require(parts.size == 2) { "line ${lineNumber + 1}: dimension needs one value" }
                        val value = parts[1].toIntOrNull()
                        require(value != null && value in 1..65_536) { "line ${lineNumber + 1}: invalid dimension" }
                        require(buckets.isEmpty() && pendingBuckets.isEmpty()) {
                            "line ${lineNumber + 1}: dimension must precede bucket weights"
                        }
                        dimension = value
                        sawDirective = true
                    }
                    "bias" -> {
                        require(parts.size == 2) { "line ${lineNumber + 1}: bias needs one value" }
                        bias = parseWeight(parts[1], lineNumber)
                        sawDirective = true
                    }
                    "feature" -> {
                        require(parts.size == 3) { "line ${lineNumber + 1}: feature needs a name and value" }
                        val name = parts[1].lowercase(Locale.ROOT)
                        require(name.length in 1..MAX_WEIGHT_NAME && name.all { it.isLetterOrDigit() || it in "_:.-" }) {
                            "line ${lineNumber + 1}: invalid feature name"
                        }
                        features[name] = parseWeight(parts[2], lineNumber)
                        weightLines++
                        sawDirective = true
                    }
                    "bucket", "hash" -> {
                        require(parts.size == 3) { "line ${lineNumber + 1}: bucket needs an index and value" }
                        val index = parts[1].toIntOrNull()
                        require(index != null && index >= 0) { "line ${lineNumber + 1}: invalid bucket index" }
                        pendingBuckets.add(index to parseWeight(parts[2], lineNumber))
                        weightLines++
                        sawDirective = true
                    }
                    else -> throw IllegalArgumentException("line ${lineNumber + 1}: unknown field '$key'")
                }
                require(weightLines <= MAX_WEIGHT_LINES) { "too many weight lines" }
            }
            require(sawDirective) { "weights file is empty" }
            for ((index, weight) in pendingBuckets) {
                require(index < dimension) { "bucket index $index exceeds dimension $dimension" }
                buckets[index] = weight
            }
            return SmsLinearModel(bias, features, buckets, dimension)
        }

        fun parseOrNull(text: String): SmsLinearModel? = runCatching { parse(text) }.getOrNull()

        private fun parseWeight(value: String, lineNumber: Int): Double {
            val parsed = value.toDoubleOrNull()
            require(parsed != null && parsed.isFinite() && kotlin.math.abs(parsed) <= 1_000.0) {
                "line ${lineNumber + 1}: invalid weight '$value'"
            }
            return parsed
        }

        private fun sigmoid(value: Double): Double {
            val clamped = value.coerceIn(-40.0, 40.0)
            return 1.0 / (1.0 + exp(-clamped))
        }
    }
}

/** Adapter making [SmsLinearModel] satisfy [SmsFeatureClassifier]. */
class LinearSmsFeatureClassifier(val model: SmsLinearModel) : SmsFeatureClassifier {
    override fun predict(normalizedText: String, links: List<String>, config: SmsGuardConfig): Int =
        model.predict(normalizedText, links, config)
}
