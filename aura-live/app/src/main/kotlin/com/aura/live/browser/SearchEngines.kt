package com.aura.live.browser

import com.aura.live.core.AppSettings
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * The three search engines MAX can drive. DuckDuckGo is the default because
 * its result page is light and reliable inside a WebView without an API key or
 * account. Google and Bing are choices for users who prefer them.
 */
object SearchEngines {

    fun name(engine: String): String = when (engine) {
        AppSettings.SEARCH_GOOGLE -> "Google"
        AppSettings.SEARCH_BING -> "Bing"
        else -> "DuckDuckGo"
    }

    fun home(engine: String): String = when (engine) {
        AppSettings.SEARCH_GOOGLE -> "https://www.google.com/"
        AppSettings.SEARCH_BING -> "https://www.bing.com/"
        else -> "https://duckduckgo.com/"
    }

    fun search(engine: String, query: String): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return when (engine) {
            AppSettings.SEARCH_GOOGLE -> "https://www.google.com/search?q=$encoded"
            AppSettings.SEARCH_BING -> "https://www.bing.com/search?q=$encoded"
            else -> "https://duckduckgo.com/?q=$encoded"
        }
    }
}
