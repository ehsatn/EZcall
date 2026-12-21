package app.ezcall.android

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.DialogInterface
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.RadioGroup
import androidx.core.view.ViewCompat
import androidx.core.widget.NestedScrollView
import com.google.android.material.R as MaterialR
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDragHandleView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.radiobutton.MaterialRadioButton
import com.google.android.material.textview.MaterialTextView

class ModalSheetDialog(owner: Context) : BottomSheetDialog(owner) {
    private val host = generateSequence(owner) { wrapper ->
        (wrapper as? ContextWrapper)?.baseContext?.takeUnless { it === wrapper }
    }.filterIsInstance<Activity>().firstOrNull()
    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPaddingRelative(dp(24), 0, dp(24), dp(20))
    }
    private val header = MaterialTextView(context).apply {
        setTextAppearance(MaterialR.style.TextAppearance_Material3_TitleLarge)
        visibility = View.GONE
        ViewCompat.setAccessibilityHeading(this, true)
    }
    private val message = MaterialTextView(context).apply {
        setTextAppearance(MaterialR.style.TextAppearance_Material3_BodyMedium)
        setTextColor(color(MaterialR.attr.colorOnSurfaceVariant))
        visibility = View.GONE
    }
    private val body = column()
    private val actions = column()
    private val buttons = mutableMapOf<Int, MaterialButton>()

    init {
        root.addView(BottomSheetDragHandleView(context), row())
        root.addView(header, row())
        root.addView(message, row(top = 8))
        root.addView(body, row())
        root.addView(actions, row())
        behavior.maxWidth = dp(600)
        behavior.skipCollapsed = true
    }

    override fun onStart() {
        super.onStart()
        window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        val flags = host?.window?.attributes?.flags ?: 0
        if (flags and WindowManager.LayoutParams.FLAG_SECURE != 0) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        behavior.state = BottomSheetBehavior.STATE_EXPANDED
    }

    fun setHeading(value: CharSequence) {
        header.text = value
        header.visibility = View.VISIBLE
        ViewCompat.setAccessibilityPaneTitle(root, value)
    }

    fun setDetails(value: CharSequence) {
        message.text = value
        message.visibility = View.VISIBLE
    }

    fun setBody(view: View) {
        body.removeAllViews()
        body.addView(view, row(top = 12))
    }

    fun showChoices(labels: Array<out CharSequence>, selected: Int?, onClick: (Int) -> Unit) {
        val choices = if (selected == null) column() else RadioGroup(context)
        labels.forEachIndexed { index, label ->
            val item = if (selected == null) {
                menuButton(label) {
                    dismiss()
                    onClick(index)
                }
            } else {
                MaterialRadioButton(context).apply {
                    text = label
                    id = View.generateViewId()
                    isChecked = index == selected
                    minimumHeight = dp(48)
                    setPaddingRelative(dp(8), dp(6), dp(8), dp(6))
                    setOnClickListener { onClick(index) }
                }
            }
            choices.addView(item, row())
        }
        setBody(choices)
    }

    fun menuButton(label: CharSequence, action: () -> Unit): MaterialButton =
        button(label, false, action).apply {
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(12), dp(8), dp(12), dp(8))
            setTextColor(color(MaterialR.attr.colorOnSurface))
        }

    fun action(which: Int, label: CharSequence, onClick: DialogInterface.OnClickListener?) {
        buttons[which] = button(label, which == DialogInterface.BUTTON_POSITIVE) {
            dismiss()
            onClick?.onClick(this, which)
        }.apply {
            id = when (which) {
                DialogInterface.BUTTON_POSITIVE -> android.R.id.button1
                DialogInterface.BUTTON_NEGATIVE -> android.R.id.button2
                else -> android.R.id.button3
            }
        }
    }

    fun getButton(which: Int): MaterialButton = buttons.getValue(which)

    fun setDestructive() {
        getButton(DialogInterface.BUTTON_POSITIVE).apply {
            backgroundTintList = ColorStateList.valueOf(color(androidx.appcompat.R.attr.colorError))
            setTextColor(color(MaterialR.attr.colorOnError))
        }
    }

    fun prepare() {
        actions.removeAllViews()
        buttons[DialogInterface.BUTTON_NEUTRAL]?.let { actions.addView(it, row(top = 12)) }
        val primary = buttons[DialogInterface.BUTTON_POSITIVE]
        val cancel = buttons[DialogInterface.BUTTON_NEGATIVE]
        when {
            primary != null && cancel != null && context.resources.configuration.fontScale < 1.4f -> {
                actions.addView(LinearLayout(context).apply {
                    gravity = Gravity.END
                    addView(cancel, LinearLayout.LayoutParams(0, -2, 1f))
                    addView(primary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
                }, row(top = 12))
            }
            else -> {
                primary?.let { actions.addView(it, row(top = 12)) }
                cancel?.let { actions.addView(it, row(top = if (primary == null) 12 else 4)) }
            }
        }
        setContentView(NestedScrollView(context).apply {
            isFillViewport = false
            addView(root)
        })
    }

    private fun button(label: CharSequence, filled: Boolean, action: () -> Unit): MaterialButton {
        return MaterialButton(context).apply {
            if (!filled) {
                backgroundTintList = ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
                setTextColor(color(androidx.appcompat.R.attr.colorPrimary))
                rippleColor = ColorStateList.valueOf(color(MaterialR.attr.colorPrimaryContainer))
            }
            text = label
            minimumHeight = dp(48)
            insetTop = 0
            insetBottom = 0
            setAllCaps(false)
            setSingleLine(false)
            setOnClickListener { action() }
        }
    }

    private fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private fun row(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    private fun color(attr: Int) = MaterialColors.getColor(root, attr)
}

class ModalSheetBuilder(private val owner: Context) {
    private val dialog = ModalSheetDialog(owner)

    fun setTitle(id: Int) = setTitle(owner.getText(id))
    fun setTitle(text: CharSequence) = apply { dialog.setHeading(text) }
    fun setMessage(id: Int) = setMessage(owner.getText(id))
    fun setMessage(text: CharSequence) = apply { dialog.setDetails(text) }
    fun setView(view: View) = apply { dialog.setBody(view) }

    fun setPositiveButton(id: Int, action: DialogInterface.OnClickListener?) =
        setPositiveButton(owner.getText(id), action)
    fun setPositiveButton(text: CharSequence, action: DialogInterface.OnClickListener?) = apply {
        dialog.action(DialogInterface.BUTTON_POSITIVE, text, action)
    }
    fun setDestructiveButton(id: Int, action: DialogInterface.OnClickListener) =
        setPositiveButton(id, action).apply { dialog.setDestructive() }

    fun setNegativeButton(id: Int, action: DialogInterface.OnClickListener?) =
        setNegativeButton(owner.getText(id), action)
    fun setNegativeButton(text: CharSequence, action: DialogInterface.OnClickListener?) = apply {
        dialog.action(DialogInterface.BUTTON_NEGATIVE, text, action)
    }

    fun setNeutralButton(id: Int, action: DialogInterface.OnClickListener) = apply {
        dialog.action(DialogInterface.BUTTON_NEUTRAL, owner.getText(id), action)
    }

    fun setItems(labels: Array<out CharSequence>, action: DialogInterface.OnClickListener) = apply {
        dialog.showChoices(labels, null) { action.onClick(dialog, it) }
    }

    fun setSingleChoiceItems(labels: Array<out CharSequence>, selected: Int, action: DialogInterface.OnClickListener) =
        apply { dialog.showChoices(labels, selected) { action.onClick(dialog, it) } }

    fun create() = dialog.also { it.prepare() }
    fun show() = create().also { it.show() }
}
