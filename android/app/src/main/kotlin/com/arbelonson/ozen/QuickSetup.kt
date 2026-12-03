package com.arbelonson.ozen

import com.arbelonson.ozen.core.AppLanguage
import com.arbelonson.ozen.core.AppSettings
import com.arbelonson.ozen.core.CloudProvider
import com.arbelonson.ozen.core.DisplayPreferences
import com.arbelonson.ozen.core.TranscriptionEngineKind
import com.arbelonson.ozen.core.UILanguage

/**
 * This build's setup, done by itself instead of the walkthrough: Google's
 * online recognition for the captions, Mongolian unless one of the other
 * three languages was chosen, and Gemini for the sentence corrections.
 * Applied at every start, so a phone set up before keeps to it too.
 */
object QuickSetup {
    val spokenLanguages = listOf(UILanguage.Mongolian, UILanguage.English, UILanguage.ChineseSimplified, UILanguage.Korean)
    val appLanguages = listOf(AppLanguage.Mongolian, AppLanguage.English, AppLanguage.ChineseSimplified, AppLanguage.Korean)

    fun needed(settings: AppSettings): Boolean =
        !settings.hasCompletedOnboarding ||
            settings.engine != TranscriptionEngineKind.AppleSpeech ||
            !settings.allowServerFallbackForAppleSpeech ||
            settings.cloudProvider != CloudProvider.Gemini ||
            settings.spokenLanguage !in spokenLanguages ||
            settings.appLanguage !in appLanguages

    fun apply(settings: AppSettings) {
        // The MARLAA design is light: a phone setting up for the first time starts on it.
        if (!settings.hasCompletedOnboarding) settings.display = settings.display.copy(theme = DisplayPreferences.Theme.Light)
        settings.engine = TranscriptionEngineKind.AppleSpeech
        settings.allowServerFallbackForAppleSpeech = true
        settings.cloudProvider = CloudProvider.Gemini
        if (settings.spokenLanguage !in spokenLanguages) settings.spokenLanguage = UILanguage.Mongolian
        if (settings.appLanguage !in appLanguages) settings.appLanguage = AppLanguage.Mongolian
        settings.hasCompletedOnboarding = true
    }
}
