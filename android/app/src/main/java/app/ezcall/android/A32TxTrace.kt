package app.ezcall.android

/** Diagnostic observations only. Never supply a routing decision or persist port IDs. */
internal class A32TxTrace {
    private val rows = linkedMapOf<String, String>()

    fun snapshot(phase: String, read: () -> Snapshot) {
        if (phase in rows) return
        val s = runCatching(read).getOrDefault(Snapshot())
        rows[phase] = listOf(s.publicTx, s.rawTx, s.nativeTx, s.activeTx, s.mixToTx, s.deviceToTx)
            .joinToString(":") { count(it) }
    }

    data class Snapshot(val publicTx: Int? = null, val rawTx: Int? = null, val nativeTx: Int? = null,
                        val activeTx: Int? = null, val mixToTx: Int? = null, val deviceToTx: Int? = null)

    fun trial(policy: Boolean, rate: Int, listed: Int, raw: Int?, preferred: Boolean?, actual: Int?, result: String,
              latePublic: Int? = null, lateRaw: Int? = null) {
        val key = (if (policy) "policy" else "direct") + rate / 1000
        rows[key] = listOf(count(listed), count(raw), preferred?.toString() ?: "unset",
            count(actual), result, count(latePublic), count(lateRaw)).joinToString(":")
    }

    private fun count(n: Int?) = n?.takeIf { it in 0..255 }?.toString() ?: "-"

    fun encode(): String? = rows.entries.joinToString(",") { "${it.key}:${it.value}" }.ifEmpty { null }

    companion object {
        private val phases = setOf("before", "capture", "redirect", "playing", "end")
        private val trials = setOf("direct8", "direct16", "direct48", "policy8", "policy16", "policy48")
        private val results = setOf("absent", "ambiguous", "open", "init", "write", "route", "wrong", "matched")
        private val counts = listOf("public_tx", "raw_tx", "native_tx", "active_tx", "mix_to_tx", "device_to_tx")

        // A missing value means the API could not be read. An observed empty list is zero.
        fun decode(value: String): Map<String, Map<String, Any?>>? {
            val rows = linkedMapOf<String, Map<String, Any?>>()
            for (row in value.split(',')) {
                val parts = row.split(':')
                val key = parts.first()
                if (key in rows) return null
                fun number(s: String) = s.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == s }
                val fields = when {
                    key in phases && parts.size == 7 -> counts
                    key in trials && parts.size == 8 -> listOf("public_tx", "raw_tx", "preferred", "output_type",
                        "result", "late_public_tx", "late_raw_tx")
                    else -> return null
                }
                val data = linkedMapOf<String, Any?>()
                for ((i, field) in fields.withIndex()) {
                    val s = parts[i + 1]
                    data[field] = when (field) {
                        "preferred" -> if (s == "unset") null else s.toBooleanStrictOrNull() ?: return null
                        "result" -> s.takeIf { it in results } ?: return null
                        else -> if (s == "-") null else number(s) ?: return null
                    }
                }
                rows[key] = data
            }
            return rows
        }
    }
}
