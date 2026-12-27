package com.example.voicefloat

/**
 * Classifies the target Android application from `EditorInfo.packageName` so the
 * formatting engine can automatically adjust tone & layout per app category.
 */
object AppContextClassifier {

    enum class Category(val label: String) {
        MAIL("メール"),
        MESSAGE("メッセージ"),
        AI_NOTE_SEARCH("AIチャット・メモ・検索"),
        OTHER("その他")
    }

    data class AppTarget(
        val category: Category,
        val displayLabel: String
    )

    private val MAIL_PACKAGES = mapOf(
        "com.google.android.gm" to "Gmail",
        "com.microsoft.office.outlook" to "Outlook",
        "jp.co.yahoo.android.ymail" to "Yahoo!メール",
        "com.samsung.android.email.provider" to "メール",
        "com.fsck.k9" to "K-9 Mail",
        "com.readdle.spark" to "Spark",
        "com.yahoo.mobile.client.android.mail" to "Yahoo Mail",
        "ch.protonmail.android" to "Proton Mail",
        "jp.softbank.mb.mail" to "メール",
        "jp.co.nttdocomo.carriermail" to "ドコモメール"
    )

    private val MESSAGE_PACKAGES = mapOf(
        "jp.naver.line.android" to "LINE",
        "com.google.android.apps.messaging" to "SMS/メッセージ",
        "com.android.mms" to "SMS/メッセージ",
        "com.samsung.android.messaging" to "SMS/メッセージ",
        "jp.ecstudio.chatworkandroid" to "Chatwork",
        "com.Slack" to "Slack",
        "com.discord" to "Discord",
        "com.whatsapp" to "WhatsApp",
        "com.facebook.orca" to "Messenger",
        "com.microsoft.teams" to "Teams",
        "org.telegram.messenger" to "Telegram",
        "com.tencent.mm" to "WeChat",
        "com.google.android.apps.dynamite" to "Google Chat"
    )

    private val AI_NOTE_SEARCH_PACKAGES = mapOf(
        "com.google.android.apps.bard" to "Gemini",
        "com.openai.chatgpt" to "ChatGPT",
        "com.anthropic.claude" to "Claude",
        "ai.perplexity.app.android" to "Perplexity",
        "md.obsidian" to "Obsidian",
        "com.google.android.keep" to "Google Keep",
        "notion.id" to "Notion",
        "com.evernote" to "Evernote",
        "com.miui.notes" to "メモ",
        "com.samsung.android.app.notes" to "メモ",
        "com.google.android.googlequicksearchbox" to "Google検索",
        "com.android.chrome" to "Chrome検索",
        "com.sec.android.app.sbrowser" to "ブラウザ検索",
        "org.mozilla.firefox" to "Firefox検索",
        "com.microsoft.emmx" to "Edge検索",
        "com.brave.browser" to "Brave検索"
    )

    fun classify(packageName: String?, isSearchBar: Boolean = false): AppTarget {
        val pkg = packageName?.trim().orEmpty()
        if (pkg.isEmpty()) {
            return if (isSearchBar) {
                AppTarget(Category.AI_NOTE_SEARCH, "AIチャット・メモ・検索（検索欄）")
            } else {
                AppTarget(Category.OTHER, "その他（未指定）")
            }
        }

        MAIL_PACKAGES[pkg]?.let { name ->
            return AppTarget(Category.MAIL, "メール（$name）")
        }
        MESSAGE_PACKAGES[pkg]?.let { name ->
            return AppTarget(Category.MESSAGE, "メッセージ（$name）")
        }
        AI_NOTE_SEARCH_PACKAGES[pkg]?.let { name ->
            return AppTarget(Category.AI_NOTE_SEARCH, "AIチャット・メモ・検索（$name）")
        }

        val lower = pkg.lowercase()
        return when {
            isSearchBar -> AppTarget(Category.AI_NOTE_SEARCH, "AIチャット・メモ・検索（検索欄）")
            lower.contains("mail") -> AppTarget(Category.MAIL, "メール（$pkg）")
            lower.contains("chat") || lower.contains("messag") || lower.contains("sms") ->
                AppTarget(Category.MESSAGE, "メッセージ（$pkg）")
            lower.contains("note") || lower.contains("memo") || lower.contains("browser") || lower.contains("search") ->
                AppTarget(Category.AI_NOTE_SEARCH, "AIチャット・メモ・検索（$pkg）")
            else -> AppTarget(Category.OTHER, "その他（$pkg）")
        }
    }
}
