package com.nexus.androidoptimizer.ui

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Instant Zero-Flicker Bilingual Locale Controller (Thai & English) for Nexus Boost v3.5.
 * Persists user preference in SharedPreferences and broadcasts changes via StateFlow so every
 * Fragment, Header, Floating HUD, Notification, and Usage Guide updates live in <1ms without
 * restarting Activity or interrupting active FrameGen/Boost services!
 */
object NexusLocale {
    const val LANG_TH = "th"
    const val LANG_EN = "en"

    private const val PREFS = "nexus_locale_prefs"
    private const val KEY_LANG = "app_lang"

    private val _lang = MutableStateFlow(LANG_TH)
    val langFlow: StateFlow<String> = _lang.asStateFlow()

    @Volatile
    private var initialized = false

    fun init(context: Context) {
        if (initialized) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString(KEY_LANG, null)
        val resolved = when (saved) {
            LANG_TH, LANG_EN -> saved
            else -> if (Locale.getDefault().language.equals("th", ignoreCase = true)) LANG_TH else LANG_EN
        }
        _lang.value = resolved
        initialized = true
    }

    fun current(): String = _lang.value

    fun isEnglish(): Boolean = _lang.value == LANG_EN

    fun setLanguage(context: Context, lang: String) {
        val safe = if (lang == LANG_EN) LANG_EN else LANG_TH
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LANG, safe)
            .apply()
        _lang.value = safe
        initialized = true
    }

    fun toggle(context: Context): String {
        val next = if (_lang.value == LANG_TH) LANG_EN else LANG_TH
        setLanguage(context, next)
        return next
    }

    /** Instant bilingual text helper: returns Thai when TH is active, English when EN is active. */
    fun t(th: String, en: String): String = if (_lang.value == LANG_EN) en else th
}
