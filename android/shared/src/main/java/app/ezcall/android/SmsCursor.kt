package app.ezcall.android

data class SmsCursor(val date: Long, val row: Long) : Comparable<SmsCursor> {
    fun encode() = "$date:$row"

    override fun compareTo(other: SmsCursor) = compareValuesBy(this, other, SmsCursor::date, SmsCursor::row)

    companion object {
        val START = SmsCursor(0, 0)

        fun decode(value: String): SmsCursor? {
            if (value.length !in 3..39 || value.any { it !in '0'..'9' && it != ':' }) return null
            val parts = value.split(':', limit = 2)
            val date = parts[0].toLongOrNull() ?: return null
            val row = parts.getOrNull(1)?.toLongOrNull() ?: return null
            return SmsCursor(date, row)
        }
    }
}
