package app.ezcall.android

import android.annotation.SuppressLint
import android.graphics.Typeface
import android.text.SpannableString
import android.text.style.StyleSpan
import android.widget.EditText
import android.widget.LinearLayout
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.button.MaterialButton

internal class DialEntry(val name: String, val number: String, val favorite: Boolean) {
    private val digits = number.asciiDigits().removePrefix("00")
    private val words = wordPattern.findAll(name).map { word ->
        word.range.first to word.value.lowercase().map { letters[it] ?: '_' }.joinToString("")
    }.toList()

    fun match(query: String): DialHit? {
        if (digits.isEmpty() || number.any { !it.isDigit() && !it.isWhitespace() && it !in "+().-" }) return null
        val word = words.firstOrNull { it.second.startsWith(query) }
        val rank = when {
            digits == query -> 0
            word != null -> if (word == words.first()) 1 else 2
            digits.startsWith(query) || digits.startsWith("98") && ("0" + digits.drop(2)).startsWith(query) ||
                query.length > 2 && query.startsWith("98") && digits.startsWith("0" + query.drop(2)) -> 3
            digits.contains(query) -> 4
            else -> return null
        }
        return DialHit(this, rank, word?.first)
    }

    companion object {
        private val wordPattern = Regex("[\\p{L}]+")
        private val legends = listOf("", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ", "", "+", "")
        private val persian = listOf("", "بپتث", "اآأإ", "سشصض", "دذرزژ", "جچحخ", "نوهیيئؤ", "فقکگلمك", "طظعغ")
        private val letters = buildMap {
            for (i in 1..8) for (c in legends[i].lowercase() + persian[i]) put(c, '1' + i)
        }
        fun labels(fa: Boolean) = legends.mapIndexed { i, label ->
            if (fa && i in 1..8) persian[i].take(if (i == 2) 1 else if (i == 6) 4 else if (i == 7) 6 else 5) else label
        }
    }
}

private fun String.asciiDigits() = mapNotNull { it.digitToIntOrNull() }.joinToString("")
internal data class DialHit(val entry: DialEntry, val rank: Int, val start: Int?)

internal fun dialHits(entries: List<DialEntry>, typed: String): List<DialHit> {
    val query = typed.asciiDigits().removePrefix("00")
    if (query.length < 2 || typed.any { it in "*#,;" }) return emptyList()
    return entries.mapNotNull { it.match(query) }.sortedWith(compareBy<DialHit> { it.rank }
        .thenByDescending { it.entry.favorite }.thenBy { it.entry.name })
        .distinctBy { it.entry.number }.take(21)
}

@SuppressLint("ViewConstructor") // Created only by the two dialers with their live input.
internal class DialSuggestions(private val input: EditText, private val countText: Int, private val moreText: Int) : LinearLayout(input.context) {
    private val top = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
    private val more = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
    private var entries = emptyList<DialEntry>()

    init {
        top.isAllCaps = false
        top.maxLines = 1
        top.ellipsize = android.text.TextUtils.TruncateAt.END
        addView(top, LayoutParams(0, -2, 1f))
        addView(more, LayoutParams(-2, -2))
        input.doAfterTextChanged { refresh() }
        refresh()
    }

    fun load(items: List<DialEntry>) {
        entries = items
        refresh()
    }

    private fun choose(hit: DialHit) {
        input.setText(hit.entry.number)
        input.setSelection(input.length())
    }

    private fun refresh() {
        val typed = input.text.toString()
        val hits = dialHits(entries, typed)
        visibility = if (hits.isEmpty()) INVISIBLE else VISIBLE
        val hit = hits.firstOrNull() ?: return
        fun label(item: DialHit) = SpannableString(item.entry.name + "  \u2066" + item.entry.number + "\u2069").apply {
            item.start?.let { setSpan(StyleSpan(Typeface.BOLD), it, minOf(item.entry.name.length,
                it + typed.asciiDigits().removePrefix("00").length), 0) }
        }
        top.text = label(hit)
        top.setOnClickListener { choose(hit) }
        more.visibility = if (hits.size > 1) VISIBLE else GONE
        more.text = resources.getString(countText, hits.size - 1)
        more.contentDescription = resources.getString(moreText, hits.size - 1)
        more.setOnClickListener {
            ModalSheetBuilder(context).setItems(hits.drop(1).map(::label).toTypedArray()) { _, index ->
                choose(hits[index + 1])
            }.show()
        }
    }
}
