package app.ezcall.android

/** Age on the transmitting phone, from a sealed packet being ready until its GATT submission. */
internal class BleAudioQueueDelay {
    private val buckets = IntArray(201)
    private var count = 0
    private var maximum = 0L

    @Synchronized
    fun record(ageMs: Long) {
        val age = ageMs.coerceAtLeast(0)
        buckets[minOf(age, buckets.lastIndex.toLong()).toInt()]++
        count++
        maximum = maxOf(maximum, age)
    }

    @Synchronized
    fun report(): String {
        if (count == 0) return "queueSamples=0"
        val rank = (count.toLong() * 95 + 99) / 100
        var accumulated = 0L
        val percentile = buckets.indices.first { index ->
            accumulated += buckets[index]
            accumulated >= rank
        }
        val p95 = if (percentile == buckets.lastIndex) "${percentile}+" else percentile.toString()
        return "queueSamples=$count queueP95Ms=$p95 queueMaxMs=$maximum"
    }
}

/** Counts missing authenticated sequence numbers between the first and last observed packets. */
internal class BleAudioReception {
    private var last: Long? = null
    private var received = 0L
    private var missing = 0L

    @Synchronized
    fun record(sequence: Long) {
        val previous = last
        if (previous != null && sequence <= previous) return
        if (previous != null) missing += sequence - previous - 1
        last = sequence
        received++
    }

    @Synchronized
    fun report(packetMs: Int) =
        "received=$received missingInSpan=$missing missingAudioMs=${missing * packetMs}"
}
