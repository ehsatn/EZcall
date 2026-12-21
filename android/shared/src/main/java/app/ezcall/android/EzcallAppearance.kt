package app.ezcall.android

import android.content.Context
import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate

private enum class Appearance(val nightMode: Int) {
    SYSTEM(AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM),
    LIGHT(AppCompatDelegate.MODE_NIGHT_NO),
    DARK(AppCompatDelegate.MODE_NIGHT_YES)
}

private fun Context.appearancePreferences() = getSharedPreferences("appearance", Context.MODE_PRIVATE)

private fun Context.appearance() =
    Appearance.entries.getOrElse(appearancePreferences().getInt("mode", 0)) { Appearance.SYSTEM }

fun Context.applyEzcallAppearance() = AppCompatDelegate.setDefaultNightMode(appearance().nightMode)

fun Context.appearanceName(@ArrayRes options: Int) = resources.getStringArray(options)[appearance().ordinal]

fun AppCompatActivity.showEzcallAppearance(
    @StringRes title: Int, @ArrayRes options: Int, onChanged: () -> Unit
) {
    val current = appearance()
    val labels = resources.getStringArray(options)
    ModalSheetBuilder(this).setTitle(title)
        .setSingleChoiceItems(labels, current.ordinal) { dialog, index ->
            dialog.dismiss()
            if (index != current.ordinal) {
                appearancePreferences().edit().putInt("mode", index).apply()
                applyEzcallAppearance()
                onChanged()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}