package app.ezcall.android

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton

fun Context.showCallKeypad(title: Int, numberTest: Boolean = false, onDigit: (Char) -> Unit) {
    var entered = 0
    var close: (() -> Unit)? = null
    val inset = (16 * resources.displayMetrics.density).toInt()
    val keypad = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_LTR
    }
    for (digits in listOf("123", "456", "789", "*0#")) {
        val row = LinearLayout(this)
        for (digit in digits) row.addView(MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            .apply {
                text = digit.toString()
                minHeight = (48 * resources.displayMetrics.density).toInt()
                if (numberTest && !digit.isDigit()) visibility = View.INVISIBLE
                setOnClickListener {
                    onDigit(digit)
                    if (numberTest && ++entered == 2) close?.invoke()
                }
            }, LinearLayout.LayoutParams(0, -2, 1f).apply {
                marginStart = inset / 4
                marginEnd = inset / 4
            })
        keypad.addView(row)
    }
    val sheet = ModalSheetBuilder(this).setTitle(title).setView(keypad)
        .setPositiveButton(android.R.string.ok, null).show()
    if (numberTest) close = { sheet.dismiss() }
}
