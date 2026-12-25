package io.github.mangi.eta.data.repository

import android.app.LocaleConfig
import android.app.LocaleManager
import android.content.Context
import android.os.LocaleList
import java.util.Locale

class LanguageSettingsRepository(context: Context) {
    private val appContext = context.applicationContext
    private val localeManager = appContext.getSystemService(LocaleManager::class.java)

    val supportedLocales: List<Locale> = runCatching {
        LocaleConfig(appContext).supportedLocales
    }.getOrNull()?.let { locales -> List(locales.size()) { locales[it] } }
        ?.takeIf { it.isNotEmpty() }
        ?: FALLBACK_LOCALES

    fun selectedLocale(): Locale? = localeManager?.applicationLocales
        ?.takeIf { !it.isEmpty }
        ?.get(0)

    fun selectLocale(locale: Locale?) {
        require(locale == null || supportedLocales.any { supported ->
            supported == locale ||
                (supported.language == locale.language &&
                    (supported.country.isEmpty() || locale.country.isEmpty() || supported.country == locale.country))
        })
        val manager = localeManager ?: return
        val locales = if (locale == null) LocaleList.getEmptyLocaleList() else LocaleList(locale)
        // The system stores the app language and delivers configuration changes, avoiding a second preference store.
        if (manager.applicationLocales != locales) {
            manager.applicationLocales = locales
        }
    }

    /** First launch defaults to English so a Chinese system locale does not hide the English UI. */
    fun ensureEnglishDefault() {
        val manager = localeManager ?: return
        if (manager.applicationLocales.isEmpty) {
            selectLocale(Locale.forLanguageTag("en-US"))
        }
    }

    private companion object {
        val FALLBACK_LOCALES = listOf(
            Locale.forLanguageTag("en-US"),
            Locale.forLanguageTag("zh-Hans"),
            Locale.forLanguageTag("zh-Hant"),
        )
    }
}
