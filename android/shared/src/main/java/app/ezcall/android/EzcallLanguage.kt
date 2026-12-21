
package app.ezcall.android

import android.app.Application
import android.app.LocaleManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.LocaleManagerCompat
import androidx.core.os.LocaleListCompat
import java.util.Locale

private val languages = linkedMapOf(
    "en" to "English", "fa" to "فارسی"
)

class EzcallApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        applyEzcallAppearance()
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = getSystemService(LocaleManager::class.java)
            if (manager.applicationLocales[0]?.language !in languages) {
                manager.applicationLocales = LocaleList.forLanguageTags("en")
            }
        } else {
            val saved = LocaleManagerCompat.getApplicationLocales(this)
            AppCompatDelegate.setApplicationLocales(
                if (saved[0]?.language in languages) saved else LocaleListCompat.forLanguageTags("en"))
        }
    }
}

fun Context.ezcallContext(): Context {
    val locales = if (Build.VERSION.SDK_INT < 33) AppCompatDelegate.getApplicationLocales()
        else LocaleManagerCompat.getApplicationLocales(this)
    val locale = locales[0]?.takeIf { it.language in languages } ?: Locale.ENGLISH
    return createConfigurationContext(Configuration(resources.configuration).apply { setLocale(locale) })
}

fun Context.phoneClockContext(): Context {
    val systemLocale = LocaleManagerCompat.getSystemLocales(this)[0] ?: return this
    val current = resources.configuration
    if (current.locales[0] == systemLocale) return this
    return createConfigurationContext(Configuration(current).apply { setLocale(systemLocale) })
}

fun AppCompatActivity.languageName() =
    languages.getValue(resources.configuration.locales[0].language
        .takeIf { it in languages } ?: "en")

fun AppCompatActivity.showEzcallLanguage(title: String) {
    val tags = languages.keys.toList()
    val labels = tags.map(languages::getValue).toTypedArray()
    val current = tags.indexOf(resources.configuration.locales[0].language).coerceAtLeast(0)
    ModalSheetBuilder(this).setTitle(title)
        .setSingleChoiceItems(labels, current) { dialog, index ->
            dialog.dismiss()
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tags[index]))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
}
