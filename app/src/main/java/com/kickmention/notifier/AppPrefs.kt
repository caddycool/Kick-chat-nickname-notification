package com.kickmention.notifier

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class MentionRecord(
    val id: String,
    val channelSlug: String,
    val sender: String,
    val content: String,
    val matchedKeyword: String,
    val timestampMs: Long
)

data class MonitorConfig(
    val channelInput: String,
    val channelSlug: String,
    val keywordsRaw: String,
    val selfUsername: String,
    val manualChatroomId: String,
    val wholeWordOnly: Boolean,
    val cooldownSeconds: Int
)

object AppPrefs {
    private const val PREF_NAME = "kick_mention_prefs"
    private const val KEY_CHANNEL = "channel_slug"
    private const val KEY_KEYWORDS = "keywords_raw"
    private const val KEY_SELF_USER = "self_username"
    private const val KEY_CHATROOM_ID = "manual_chatroom_id"
    private const val KEY_WHOLE_WORD = "whole_word_only"
    private const val KEY_COOLDOWN = "cooldown_seconds"
    private const val KEY_HISTORY = "mention_history"
    private const val MAX_HISTORY = 60

    fun loadConfig(context: Context): MonitorConfig {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val rawChannel = sp.getString(KEY_CHANNEL, "revanch") ?: "revanch"
        return MonitorConfig(
            channelInput = rawChannel,
            channelSlug = extractChannelSlug(rawChannel),
            keywordsRaw = sp.getString(KEY_KEYWORDS, "") ?: "",
            selfUsername = sp.getString(KEY_SELF_USER, "") ?: "",
            manualChatroomId = sp.getString(KEY_CHATROOM_ID, "") ?: "",
            wholeWordOnly = sp.getBoolean(KEY_WHOLE_WORD, true),
            cooldownSeconds = sp.getInt(KEY_COOLDOWN, 0)
        )
    }

    fun saveConfig(context: Context, config: MonitorConfig) {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        sp.edit()
            .putString(KEY_CHANNEL, config.channelSlug)
            .putString(KEY_KEYWORDS, config.keywordsRaw)
            .putString(KEY_SELF_USER, config.selfUsername.trim())
            .putString(KEY_CHATROOM_ID, config.manualChatroomId.trim())
            .putBoolean(KEY_WHOLE_WORD, config.wholeWordOnly)
            .putInt(KEY_COOLDOWN, config.cooldownSeconds.coerceIn(0, 300))
            .apply()
    }

    fun loadHistory(context: Context): List<MentionRecord> {
        val sp = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val raw = sp.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        MentionRecord(
                            id = obj.optString("id"),
                            channelSlug = obj.optString("channelSlug", "revanch"),
                            sender = obj.optString("sender"),
                            content = obj.optString("content"),
                            matchedKeyword = obj.optString("matchedKeyword"),
                            timestampMs = obj.optLong("timestampMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun appendHistory(context: Context, record: MentionRecord): List<MentionRecord> {
        val updated = (listOf(record) + loadHistory(context)).take(MAX_HISTORY)
        val arr = JSONArray()
        for (item in updated) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("channelSlug", item.channelSlug)
                    put("sender", item.sender)
                    put("content", item.content)
                    put("matchedKeyword", item.matchedKeyword)
                    put("timestampMs", item.timestampMs)
                }
            )
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HISTORY, arr.toString())
            .apply()
        return updated
    }

    fun clearHistory(context: Context) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_HISTORY)
            .apply()
    }

    fun extractChannelSlug(input: String): String {
        val cleaned = input.trim()
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .removePrefix("kick.com/")
            .trim()
        val slug = cleaned.substringBefore('/').substringBefore('?').substringBefore('#').trim()
        return slug.lowercase().replace(Regex("[^a-z0-9_\\-]"), "")
    }
}
