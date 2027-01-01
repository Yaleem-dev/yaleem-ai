package com.yaleem.ai.core

import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Free, no-key news: Google News RSS.
 *
 * [parseTitles] is pure (no Android, no network) so the RSS shape is unit-tested; the
 * blocking [fetchTitles] is the only part that touches the network and belongs on
 * Dispatchers.IO. Nothing is summarised here — the router hands the headlines to the model
 * so the briefing is spoken in plain language.
 */
object News {

    private const val TOP_STORIES = "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"
    private const val SEARCH = "https://news.google.com/rss/search?q={q}&hl=en-US&gl=US&ceid=US:en"

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val ITEM = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
    private val TITLE = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)

    /** Pulls the headline list out of an RSS document, newest first, de-duplicated. */
    fun parseTitles(xml: String, limit: Int = 8): List<String> {
        val titles = mutableListOf<String>()
        for (item in ITEM.findAll(xml)) {
            val raw = TITLE.find(item.value)?.groupValues?.get(1) ?: continue
            val clean = cleanTitle(raw)
            if (clean.isEmpty()) continue
            if (titles.contains(clean)) continue
            titles.add(clean)
            if (titles.size >= limit) break
        }
        return titles
    }

    private fun cleanTitle(raw: String): String = raw
        .replace("<![CDATA[", "")
        .replace("]]>", "")
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace(Regex("\\s+"), " ")
        .trim()

    /**
     * Blocking fetch of the top stories, or of a topic when [topic] is given.
     * Throws with the real reason (HTTP status, timeout) — the router reports it verbatim.
     */
    fun fetchTitles(topic: String?, limit: Int = 8): List<String> {
        val url = if (topic.isNullOrBlank()) {
            TOP_STORIES
        } else {
            SEARCH.replace("{q}", URLEncoder.encode(topic.trim(), "UTF-8"))
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "Yaleem/1.0 (Android)")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code} from Google News")
            return parseTitles(response.body?.string().orEmpty(), limit)
        }
    }
}
