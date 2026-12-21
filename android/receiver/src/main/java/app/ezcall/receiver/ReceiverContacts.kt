package app.ezcall.receiver

import android.content.Context
import android.content.res.ColorStateList
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import com.google.android.material.button.MaterialButton
import app.ezcall.android.ContactPhoto
import androidx.core.widget.doAfterTextChanged
import com.google.android.material.R as MaterialR
import app.ezcall.android.ModalSheetBuilder
import app.ezcall.android.ModalSheetDialog
import com.google.android.material.color.MaterialColors
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import app.ezcall.shared.R as SharedR

internal fun ReceivedContact.matches(query: String): Boolean {
    if (query.isBlank() || name.contains(query, ignoreCase = true)) return true
    return numbers.any { it.matchesReceiverNumber(query) }
}

internal fun String.matchesReceiverNumber(query: String): Boolean {
    if (contains(query, ignoreCase = true)) return true
    val digits = normalizedNumber(query).filter(Char::isDigit)
    return digits.isNotEmpty() && query.all { it.isDigit() || it in "+-(). " } &&
        normalizedNumber(this).filter(Char::isDigit).contains(digits)
}

internal fun Context.directorySearch(label: Int, initial: String, onChange: (String) -> Unit) =
    TextInputLayout(this).apply {
        isHintEnabled = false
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_FILLED
        boxStrokeWidth = 0
        boxStrokeWidthFocused = 0
        boxBackgroundColor = MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerHigh)
        val radius = 28 * resources.displayMetrics.density
        setBoxCornerRadii(radius, radius, radius, radius)
        endIconMode = TextInputLayout.END_ICON_CLEAR_TEXT
        setStartIconDrawable(R.drawable.receiver_search)
        setStartIconTintList(ColorStateList.valueOf(MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant)))
        addView(TextInputEditText(context).apply {
            hint = getString(label)
            setHintTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant))
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minHeight = (52 * resources.displayMetrics.density + 0.5f).toInt()
            setText(initial)
            doAfterTextChanged { onChange(it?.toString()?.trim().orEmpty()) }
            setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(windowToken, 0)
                clearFocus()
                true
            }
        })
    }

internal fun Context.contactField(label: String, type: Int) =
    TextInputLayout(this, null, MaterialR.attr.textInputOutlinedStyle).apply {
        hint = label
        addView(TextInputEditText(context).apply { inputType = type })
    }

internal fun ReceiverActivity.editReceiverContact(contact: ReceivedContact?): ModalSheetDialog {
    val name = contactField(getString(R.string.r_contact_name), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
    name.editText?.setText(contact?.name.orEmpty())
    val phones = contactField(getString(R.string.r_contact_numbers), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
    phones.helperText = getString(R.string.r_contact_one_per_line)
    phones.editText?.apply {
        textDirection = View.TEXT_DIRECTION_LTR
        minLines = 2
        setText(contact?.numbers?.joinToString("\n").orEmpty())
    }
    var change: String? = null
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        if (ReceiverState.contactPhotos) {
            val preview = android.widget.ImageView(context)
            val size = (80 * resources.displayMetrics.density).toInt()
            addView(preview, LinearLayout.LayoutParams(size, size).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL })
            val remove = MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
            remove.setText(SharedR.string.contact_photo_remove)
            fun refreshPhoto() {
                val value = change ?: contact?.photo
                preview.setImageBitmap(ContactPhoto.decode(value))
                preview.visibility = if (value.isNullOrEmpty()) View.GONE else View.VISIBLE
                remove.visibility = preview.visibility
            }
            addView(MaterialButton(context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                setText(SharedR.string.contact_photo_choose)
                setOnClickListener {
                    choosePhoto { value ->
                        if (!preview.isAttachedToWindow) return@choosePhoto
                        if (value == null) android.widget.Toast.makeText(context, SharedR.string.contact_photo_error,
                            android.widget.Toast.LENGTH_SHORT).show()
                        else { change = value; refreshPhoto() }
                    }
                }
            })
            remove.setOnClickListener { change = if (contact?.photo == null) null else ""; refreshPhoto() }
            addView(remove)
            refreshPhoto()
        }
        addView(name)
        addView(phones)
    }
    val dialog = ModalSheetBuilder(this)
        .setTitle(if (contact == null) R.string.r_contact_add else R.string.r_contact_edit)
        .setView(form)
        .setNegativeButton(SharedR.string.ez_cancel, null)
        .setPositiveButton(R.string.r_contact_save, null).create()
    dialog.setOnShowListener {
        val save = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        val cancel = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)
        save.setOnClickListener {
            val service = ReceiverService.current
            val numbers = phones.editText?.text.toString().lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
            if (service == null || !ReceiverState.canWriteContacts) {
                phones.error = getString(R.string.r_contact_denied)
            } else if (numbers.isEmpty()) {
                phones.error = getString(R.string.r_contact_invalid)
            } else {
                phones.error = null
                save.isEnabled = false
                cancel.isEnabled = false
                dialog.setCancelable(false)
                dialog.behavior.isDraggable = false
                service.saveContact(contact, name.editText?.text.toString(), numbers, change) { status ->
                    if (!dialog.isShowing || isDestroyed) return@saveContact
                    if (status == "saved") dialog.dismiss()
                    else {
                        phones.error = getString(when (status) {
                            "invalid" -> R.string.r_contact_invalid
                            "duplicate" -> R.string.r_contact_duplicate
                            "denied" -> R.string.r_contact_denied
                            "read_only" -> R.string.r_contact_read_only
                            "stale" -> R.string.r_contact_stale
                            "unconfirmed" -> R.string.r_contact_unconfirmed
                            else -> R.string.r_contact_failed
                        })
                        save.isEnabled = status !in setOf("stale", "read_only")
                        cancel.isEnabled = true
                        dialog.setCancelable(true)
                        dialog.behavior.isDraggable = true
                    }
                }
            }
        }
    }
    dialog.show()
    return dialog
}
