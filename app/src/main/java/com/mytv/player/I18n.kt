package com.mytv.player

import android.content.Context
import java.util.Locale

enum class AppLanguage(val code: String) {
    AUTO("auto"),
    ZH("zh"),
    EN("en");

    companion object {
        fun fromCode(code: String?): AppLanguage {
            return values().firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUTO
        }
    }
}

object I18n {
    @Volatile
    private var currentLang: AppLanguage = AppLanguage.AUTO

    fun init(context: Context) {
        currentLang = AppLanguage.fromCode(AppStore.getSettings(context).language)
    }

    fun setLanguage(lang: AppLanguage) {
        currentLang = lang
    }

    fun getLanguage(): AppLanguage = currentLang

    fun isChinese(): Boolean {
        return when (currentLang) {
            AppLanguage.ZH -> true
            AppLanguage.EN -> false
            AppLanguage.AUTO -> Locale.getDefault().language.equals("zh", ignoreCase = true)
        }
    }

    fun t(zh: String, en: String): String = if (isChinese()) zh else en

    fun appName(): String = t("外壳播放器", "ShellPlayer")
}
