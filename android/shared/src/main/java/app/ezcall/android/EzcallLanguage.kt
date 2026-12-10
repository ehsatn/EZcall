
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
    "en" to "English", "fa" to "فارسی", "ar" to "العربية", "es" to "Español",
    "fr" to "Français", "tr" to "Türkçe", "it" to "Italiano"
)

open class EzcallApplication : Application() {
    internal open val languageTags = languages.keys.toList()

    override fun onCreate() {
        super.onCreate()
        applyEzcallAppearance()
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = getSystemService(LocaleManager::class.java)
            if (manager.applicationLocales[0]?.language !in languageTags) {
                manager.applicationLocales = LocaleList.forLanguageTags("en")
            }
        } else {
            val saved = LocaleManagerCompat.getApplicationLocales(this)
            AppCompatDelegate.setApplicationLocales(
                if (saved[0]?.language in languageTags) saved else LocaleListCompat.forLanguageTags("en"))
        }
    }
}

internal fun Context.ezcallContext(): Context {
    val locales = if (Build.VERSION.SDK_INT < 33) AppCompatDelegate.getApplicationLocales()
        else LocaleManagerCompat.getApplicationLocales(this)
    val locale = locales[0]?.takeIf { it.language in supportedEzcallLanguages() } ?: Locale.ENGLISH
    return createConfigurationContext(Configuration(resources.configuration).apply { setLocale(locale) })
}

internal fun Context.phoneClockContext(): Context {
    val systemLocale = LocaleManagerCompat.getSystemLocales(this)[0] ?: return this
    val current = resources.configuration
    if (current.locales[0] == systemLocale) return this
    return createConfigurationContext(Configuration(current).apply { setLocale(systemLocale) })
}

private fun Context.supportedEzcallLanguages() =
    (applicationContext as? EzcallApplication)?.languageTags ?: languages.keys.toList()

internal fun AppCompatActivity.languageName() =
    languages.getValue(resources.configuration.locales[0].language
        .takeIf { it in supportedEzcallLanguages() } ?: "en")

internal fun AppCompatActivity.showEzcallLanguage(title: String) {
    val tags = supportedEzcallLanguages()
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
