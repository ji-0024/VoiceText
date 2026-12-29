package com.example.voicefloat.format

import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.example.voicefloat.Prefs

/**
 * Layer 1 of the Aqua Voice 3-layer formatting pipeline:
 * collects target app tone, preceding cursor context (max 100 chars), optional selected
 * text for edit mode, and custom dictionary — while strictly guarding password fields.
 */
enum class AppTone {
    BUSINESS,
    CHAT,
    NOTE,
    DEFAULT
}

data class CollectedTextContext(
    val appTone: AppTone = AppTone.DEFAULT,
    val precedingText: String = "",
    val selectedText: String = "",
    val customDictionary: List<String> = emptyList(),
    val customDictionaryRules: List<String> = emptyList(),
    val isPasswordField: Boolean = false,
    val isSearchBar: Boolean = false
) {
    val isEditMode: Boolean
        get() = !isPasswordField && selectedText.isNotBlank()

    companion object {
        val EMPTY = CollectedTextContext()
    }
}

object TextContextCollector {

    const val MAX_PRECEDING_CHARS = 100
    const val MAX_SELECTED_CHARS = 1500

    private val BUSINESS_PACKAGES = setOf(
        "com.google.android.gm",
        "com.microsoft.office.outlook",
        "com.Slack",
        "com.microsoft.teams",
        "jp.co.yahoo.android.ymail",
        "com.samsung.android.email.provider",
        "com.fsck.k9",
        "com.readdle.spark",
        "com.yahoo.mobile.client.android.mail",
        "ch.protonmail.android",
        "jp.ecstudio.chatworkandroid",
        "com.google.android.apps.dynamite"
    )

    private val CHAT_PACKAGES = setOf(
        "jp.naver.line.android",
        "com.google.android.apps.messaging",
        "com.android.mms",
        "com.samsung.android.messaging",
        "com.whatsapp",
        "com.discord",
        "com.facebook.orca",
        "org.telegram.messenger",
        "com.tencent.mm"
    )

    private val NOTE_PACKAGES = setOf(
        "md.obsidian",
        "com.google.android.keep",
        "notion.id",
        "com.google.android.apps.docs.editors.docs",
        "com.evernote",
        "com.miui.notes",
        "com.samsung.android.app.notes",
        "com.google.android.apps.bard",
        "com.openai.chatgpt",
        "com.anthropic.claude",
        "ai.perplexity.app.android"
    )

    fun isPasswordInputType(inputType: Int): Boolean {
        val cls = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (cls) {
            InputType.TYPE_CLASS_TEXT -> {
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            }
            InputType.TYPE_CLASS_NUMBER -> {
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }
            else -> false
        }
    }

    fun resolveAppTone(packageName: String?): AppTone {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) return AppTone.DEFAULT

        if (pkg in BUSINESS_PACKAGES || pkg.startsWith("jp.co.cybozu.")) {
            return AppTone.BUSINESS
        }
        if (pkg in CHAT_PACKAGES) {
            return AppTone.CHAT
        }
        if (pkg in NOTE_PACKAGES) {
            return AppTone.NOTE
        }

        val lower = pkg.lowercase()
        return when {
            lower.contains("mail") || lower.contains("outlook") || lower.contains("slack") ->
                AppTone.BUSINESS
            lower.contains("messag") || lower.contains("sms") || lower.contains("chat") ->
                AppTone.CHAT
            lower.contains("note") || lower.contains("memo") || lower.contains("obsidian") || lower.contains("notion") ->
                AppTone.NOTE
            else -> AppTone.DEFAULT
        }
    }

    fun collect(
        editorInfo: EditorInfo?,
        inputConnection: InputConnection?,
        prefs: Prefs,
        isSearchBar: Boolean = false
    ): CollectedTextContext {
        val isPassword = editorInfo != null && isPasswordInputType(editorInfo.inputType)
        if (isPassword) {
            // Mandatory password guard: never read surrounding/selected text or send externally.
            return CollectedTextContext(
                appTone = AppTone.DEFAULT,
                precedingText = "",
                selectedText = "",
                customDictionary = emptyList(),
                isPasswordField = true,
                isSearchBar = isSearchBar
            )
        }

        val appTone = if (prefs.enableAutoAppTone) {
            resolveAppTone(editorInfo?.packageName)
        } else {
            AppTone.DEFAULT
        }

        val preceding = if (prefs.enableContextBeforeCursor && inputConnection != null) {
            runCatching {
                inputConnection.getTextBeforeCursor(MAX_PRECEDING_CHARS, 0)?.toString().orEmpty()
            }.getOrDefault("").takeLast(MAX_PRECEDING_CHARS)
        } else {
            ""
        }

        val selected = if (inputConnection != null) {
            runCatching {
                inputConnection.getSelectedText(0)?.toString()?.trim().orEmpty()
            }.getOrDefault("").take(MAX_SELECTED_CHARS)
        } else {
            ""
        }

        return CollectedTextContext(
            appTone = appTone,
            precedingText = preceding,
            selectedText = selected,
            customDictionary = prefs.getCustomDictionaryTerms(),
            customDictionaryRules = prefs.getCustomDictionaryRuleEntries(),
            isPasswordField = false,
            isSearchBar = isSearchBar
        )
    }
}
