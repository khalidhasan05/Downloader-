package com.example.inappbrowser.browser

import java.util.UUID

data class ActiveMediaInfo(
    val mediaUrl: String,
    val segmentUrls: List<String> = emptyList(),
    val pageUrl: String,
    val title: String,
    val isAudioOnly: Boolean = false
)

data class BrowserTabState(
    val id: String = UUID.randomUUID().toString(),
    val title: String = "New Tab",
    val url: String = "",
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isDesktopMode: Boolean = false,
    val isHomePage: Boolean = true,
    val blockedCount: Int = 0,
    val activeMedia: ActiveMediaInfo? = null
)

data class Bookmark(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String
)

data class QuickLink(
    val title: String,
    val subtitle: String,
    val url: String
)

val DefaultQuickLinks = listOf(
    QuickLink("YouTube", "Watch videos in-app", "https://m.youtube.com"),
    QuickLink("Vimeo", "HD video streaming", "https://vimeo.com"),
    QuickLink("Dailymotion", "Videos & live streams", "https://www.dailymotion.com"),
    QuickLink("DuckDuckGo", "Private web search", "https://duckduckgo.com"),
    QuickLink("Google", "Search the web", "https://www.google.com"),
    QuickLink("Wikipedia", "Free encyclopedia", "https://en.m.wikipedia.org"),
    QuickLink("Twitch", "Live gaming & streams", "https://m.twitch.tv"),
    QuickLink("GitHub", "Code & repositories", "https://github.com")
)
