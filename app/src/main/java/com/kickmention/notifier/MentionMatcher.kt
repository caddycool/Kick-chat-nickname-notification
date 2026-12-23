package com.kickmention.notifier

import java.util.Locale

data class MentionMatch(
    val keyword: String,
    val displayContent: String
)

object MentionMatcher {
    private val trLocale = Locale("tr", "TR")
    private val emoteRegex = Regex("\\[emote:\\d+:([^\\]]+)\\]")

    fun parseKeywords(raw: String): List<String> {
        return raw.split(',', '\n', ';')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(trLocale) }
    }

    fun cleanContent(raw: String): String {
        return emoteRegex.replace(raw) { mr -> ":${mr.groupValues[1]}:" }.trim()
    }

    fun findMatch(
        senderUsername: String,
        rawContent: String,
        keywords: List<String>,
        wholeWordOnly: Boolean,
        selfUsername: String
    ): MentionMatch? {
        if (keywords.isEmpty()) return null

        val trimmedSelf = selfUsername.trim().removePrefix("@")
        if (trimmedSelf.isNotEmpty()) {
            val sameTr = senderUsername.equals(trimmedSelf, ignoreCase = true) ||
                senderUsername.lowercase(trLocale) == trimmedSelf.lowercase(trLocale)
            if (sameTr) return null
        }

        val cleaned = cleanContent(rawContent)
        if (cleaned.isEmpty()) return null

        val contentTr = cleaned.lowercase(trLocale)
        val contentRoot = cleaned.lowercase(Locale.ROOT)

        for (keyword in keywords) {
            val core = keyword.removePrefix("@").trim()
            if (core.isEmpty()) continue

            val kwTr = core.lowercase(trLocale)
            val kwRoot = core.lowercase(Locale.ROOT)

            val hit = if (wholeWordOnly) {
                matchesWholeWord(contentTr, kwTr) || matchesWholeWord(contentRoot, kwRoot)
            } else {
                contentTr.contains(kwTr) || contentRoot.contains(kwRoot)
            }

            if (hit) {
                return MentionMatch(keyword = keyword, displayContent = cleaned)
            }
        }
        return null
    }

    private fun matchesWholeWord(text: String, keyword: String): Boolean {
        val pattern = "(?<![\\p{L}\\p{N}_])@?${Regex.escape(keyword)}(?![\\p{L}\\p{N}_])"
        return Regex(pattern).containsMatchIn(text)
    }
}
