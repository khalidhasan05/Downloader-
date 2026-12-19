package com.example.inappbrowser.browser

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebStorage
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

data class FullscreenVideoState(
    val view: View,
    val callback: WebChromeClient.CustomViewCallback
)

class BrowserViewModel : ViewModel() {

    private val initialTab = BrowserTabState()
    private val _tabs = MutableStateFlow(listOf(initialTab))
    val tabs: StateFlow<List<BrowserTabState>> = _tabs.asStateFlow()

    private val _activeTabId = MutableStateFlow(initialTab.id)
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    private val _shieldsEnabled = MutableStateFlow(true)
    val shieldsEnabled: StateFlow<Boolean> = _shieldsEnabled.asStateFlow()

    private val _backgroundPlayEnabled = MutableStateFlow(true)
    val backgroundPlayEnabled: StateFlow<Boolean> = _backgroundPlayEnabled.asStateFlow()

    private val _bookmarks = MutableStateFlow(
        listOf(
            Bookmark(title = "YouTube", url = "https://m.youtube.com"),
            Bookmark(title = "Vimeo", url = "https://vimeo.com"),
            Bookmark(title = "DuckDuckGo", url = "https://duckduckgo.com")
        )
    )
    val bookmarks: StateFlow<List<Bookmark>> = _bookmarks.asStateFlow()

    private val _fullscreenVideo = MutableStateFlow<FullscreenVideoState?>(null)
    val fullscreenVideo: StateFlow<FullscreenVideoState?> = _fullscreenVideo.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _isDownloadingAudio = MutableStateFlow(false)
    val isDownloadingAudio: StateFlow<Boolean> = _isDownloadingAudio.asStateFlow()

    private val webViews = mutableMapOf<String, BackgroundPlayWebView>()
    private val latestNetworkMediaUrls = mutableMapOf<String, String>()
    private val latestNetworkPlaylistUrls = mutableMapOf<String, String>()
    private val networkAudioSegments = mutableMapOf<String, MutableList<String>>()
    private val networkMediaSegments = mutableMapOf<String, MutableList<String>>()
    private val mseAudioFiles = mutableMapOf<String, File>()
    private val seenChunkHashes = mutableMapOf<String, MutableSet<String>>()
    private val mseWriteExecutor = Executors.newSingleThreadExecutor()
    @Volatile
    private var appCacheDir: File? = null
    @Volatile
    private var pendingDownloadAppContext: Context? = null
    @Volatile
    private var pendingDownloadTabId: String? = null

    private val webViewCallbacks = object : WebViewFactory.Callbacks {
        override fun isShieldsEnabled(): Boolean = _shieldsEnabled.value

        override fun isBackgroundPlayEnabled(): Boolean = _backgroundPlayEnabled.value

        override fun onPageStarted(tabId: String, url: String) {
            val prevUrl = _tabs.value.firstOrNull { it.id == tabId }?.url
            if (prevUrl != null && prevUrl != url) {
                clearTabMseBuffer(tabId)
            }
            updateTab(tabId) {
                it.copy(
                    url = url,
                    isLoading = true,
                    isHomePage = false,
                    blockedCount = if (it.url != url) 0 else it.blockedCount
                )
            }
        }

        override fun onPageFinished(
            tabId: String,
            url: String,
            title: String?,
            canGoBack: Boolean,
            canGoForward: Boolean
        ) {
            updateTab(tabId) {
                it.copy(
                    url = if (url.isNotBlank()) url else it.url,
                    title = title?.takeIf { t -> t.isNotBlank() } ?: it.title,
                    isLoading = false,
                    progress = 100,
                    canGoBack = canGoBack,
                    canGoForward = canGoForward
                )
            }
        }

        override fun onProgressChanged(tabId: String, progress: Int) {
            updateTab(tabId) {
                it.copy(
                    progress = progress,
                    isLoading = progress < 100
                )
            }
        }

        override fun onTitleReceived(tabId: String, title: String) {
            updateTab(tabId) { it.copy(title = title) }
        }

        override fun onOpenNewTabRequested(url: String) {
            openNewTab(url)
        }

        override fun onShowFullscreenVideo(view: View, callback: WebChromeClient.CustomViewCallback) {
            _fullscreenVideo.value = FullscreenVideoState(view, callback)
        }

        override fun onHideFullscreenVideo() {
            exitFullscreenVideo()
        }

        override fun onExternalAppBlocked(schemeOrMessage: String) {
            _snackbarMessage.value = schemeOrMessage
        }

        override fun onBlockedItem(tabId: String) {
            updateTab(tabId) { it.copy(blockedCount = it.blockedCount + 1) }
        }

        override fun onNetworkMediaDetected(tabId: String, mediaUrl: String) {
            val lower = mediaUrl.lowercase()
            val path = lower.substringBefore('?')
            if (path.endsWith(".m3u8") || path.endsWith(".mpd")) {
                latestNetworkPlaylistUrls[tabId] = mediaUrl
            } else if (lower.contains("mime=audio") ||
                path.endsWith(".m4a") || path.endsWith(".mp3") ||
                path.endsWith(".aac") || path.endsWith(".ogg") || path.endsWith(".opus")
            ) {
                latestNetworkMediaUrls[tabId] = mediaUrl
                val audioList = networkAudioSegments.getOrPut(tabId) { mutableListOf() }
                if (!audioList.contains(mediaUrl)) {
                    if (audioList.size >= 200) audioList.removeAt(0)
                    audioList.add(mediaUrl)
                }
            } else {
                if (!latestNetworkMediaUrls.containsKey(tabId)) {
                    latestNetworkMediaUrls[tabId] = mediaUrl
                }
                val list = networkMediaSegments.getOrPut(tabId) { mutableListOf() }
                if (!list.contains(mediaUrl)) {
                    if (list.size >= 200) list.removeAt(0)
                    list.add(mediaUrl)
                }
            }

            val preferredSegments = networkAudioSegments[tabId]?.takeIf { it.isNotEmpty() }?.toList()
                ?: networkMediaSegments[tabId]?.toList().orEmpty()

            val tab = _tabs.value.firstOrNull { it.id == tabId } ?: return
            if (tab.activeMedia != null && tab.activeMedia.mediaUrl.startsWith("blob:", ignoreCase = true)) {
                val preferredUrl = latestNetworkPlaylistUrls[tabId]
                    ?: latestNetworkMediaUrls[tabId]
                    ?: mediaUrl
                updateTab(tabId) {
                    it.copy(
                        activeMedia = it.activeMedia?.copy(
                            mediaUrl = preferredUrl,
                            segmentUrls = preferredSegments
                        )
                    )
                }
            }
        }

        override fun onMediaPlaybackChanged(
            tabId: String,
            isPlaying: Boolean,
            srcUrl: String,
            title: String,
            pageUrl: String,
            isAudioOnly: Boolean
        ) {
            if (!isPlaying) {
                updateTab(tabId) { it.copy(activeMedia = null) }
                return
            }
            val resolvedMediaUrl = when {
                srcUrl.startsWith("http://", ignoreCase = true) ||
                    srcUrl.startsWith("https://", ignoreCase = true) -> srcUrl
                else -> latestNetworkPlaylistUrls[tabId]
                    ?: latestNetworkMediaUrls[tabId].orEmpty().ifBlank { srcUrl }
            }
            val segments = networkAudioSegments[tabId]?.takeIf { it.isNotEmpty() }?.toList()
                ?: networkMediaSegments[tabId]?.toList().orEmpty()
            updateTab(tabId) {
                it.copy(
                    activeMedia = ActiveMediaInfo(
                        mediaUrl = resolvedMediaUrl,
                        segmentUrls = segments,
                        pageUrl = pageUrl.ifBlank { it.url },
                        title = title.ifBlank { it.title },
                        isAudioOnly = isAudioOnly
                    )
                )
            }
        }

        override fun onMseAudioChunk(tabId: String, base64Data: String, mimeType: String) {
            val dir = appCacheDir ?: return
            mseWriteExecutor.execute {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    if (bytes.isEmpty()) return@execute

                    // Deduplicate chunks so seeking or re-buffering never repeats audio parts
                    val hash = sha256(bytes)
                    val seen = seenChunkHashes.getOrPut(tabId) { HashSet() }
                    if (!seen.add(hash)) return@execute

                    val ext = if (mimeType.contains("webm", ignoreCase = true)) "webm" else "m4a"
                    val file = mseAudioFiles.getOrPut(tabId) {
                        File(dir, "mse_audio_$tabId.$ext")
                    }
                    // Cap single-tab buffer at 80 MB
                    if (file.exists() && file.length() > 80L * 1024L * 1024L) return@execute
                    FileOutputStream(file, true).use { out ->
                        out.write(bytes)
                    }
                } catch (_: Exception) {
                    // Ignore malformed chunks
                }
            }
        }

        override fun onNewMediaSession(tabId: String, reason: String) {
            latestNetworkMediaUrls.remove(tabId)
            latestNetworkPlaylistUrls.remove(tabId)
            networkAudioSegments.remove(tabId)
            networkMediaSegments.remove(tabId)
            clearTabMseBuffer(tabId)
        }

        override fun onFullSongBuffered(tabId: String) {
            val ctx = pendingDownloadAppContext ?: return
            if (pendingDownloadTabId != tabId) return
            pendingDownloadTabId = null
            pendingDownloadAppContext = null

            val tab = _tabs.value.firstOrNull { it.id == tabId } ?: run {
                _isDownloadingAudio.value = false
                return
            }
            val title = tab.activeMedia?.title?.takeIf { it.isNotBlank() } ?: tab.title

            // Wait for any queued chunk writes to flush on mseWriteExecutor before reading file
            mseWriteExecutor.execute {
                val mseFile = mseAudioFiles[tabId]
                viewModelScope.launch {
                    if (mseFile == null || !mseFile.exists() || mseFile.length() == 0L) {
                        _isDownloadingAudio.value = false
                        _snackbarMessage.value = "Audio download failed: no audio data captured"
                        return@launch
                    }
                    _snackbarMessage.value = "Extracting highest-quality MP3..."
                    val result = AudioExtractor.extractFromLocalFileToMp3Downloads(
                        context = ctx,
                        inputFile = mseFile,
                        title = title
                    )
                    _isDownloadingAudio.value = false
                    _snackbarMessage.value = when (result) {
                        is AudioExtractor.Result.Success -> "Downloaded MP3 to Downloads: ${result.fileName}"
                        is AudioExtractor.Result.Error -> "Audio download failed: ${result.message}"
                    }
                }
            }
        }
    }

    fun getOrCreateWebView(context: Context, tabId: String): BackgroundPlayWebView {
        if (appCacheDir == null) {
            appCacheDir = context.applicationContext.cacheDir
        }
        val existing = webViews[tabId]
        if (existing != null) return existing
        val isDesktop = _tabs.value.firstOrNull { it.id == tabId }?.isDesktopMode ?: false
        val created = WebViewFactory.createWebView(
            context = context,
            tabId = tabId,
            isDesktopMode = isDesktop,
            callbacks = webViewCallbacks
        )
        webViews[tabId] = created
        return created
    }

    fun hasActiveWebPage(): Boolean {
        return _tabs.value.any { !it.isHomePage && it.url.isNotBlank() }
    }

    fun activeTabTitle(): String {
        val active = _tabs.value.firstOrNull { it.id == _activeTabId.value }
        return active?.title?.takeIf { it.isNotBlank() && !active.isHomePage }
            ?: "Playing media in background"
    }

    fun loadUrlOrSearch(context: Context, input: String) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return

        val resolvedUrl = normalizeUrl(trimmed)
        val tabId = _activeTabId.value
        latestNetworkMediaUrls.remove(tabId)
        latestNetworkPlaylistUrls.remove(tabId)
        networkAudioSegments.remove(tabId)
        networkMediaSegments.remove(tabId)
        clearTabMseBuffer(tabId)
        updateTab(tabId) {
            it.copy(
                url = resolvedUrl,
                title = resolvedUrl,
                isHomePage = false,
                isLoading = true,
                progress = 10,
                blockedCount = 0
            )
        }
        getOrCreateWebView(context, tabId).loadUrl(resolvedUrl)
    }

    fun openNewTab(url: String? = null) {
        val newTab = if (url.isNullOrBlank()) {
            BrowserTabState()
        } else {
            val resolved = normalizeUrl(url)
            BrowserTabState(
                title = resolved,
                url = resolved,
                isHomePage = false,
                isLoading = true,
                progress = 10
            )
        }
        _tabs.update { it + newTab }
        _activeTabId.value = newTab.id
    }

    fun switchTab(tabId: String) {
        if (_tabs.value.any { it.id == tabId }) {
            _activeTabId.value = tabId
        }
    }

    fun closeTab(tabId: String) {
        webViews.remove(tabId)?.let { wv ->
            wv.stopLoading()
            wv.destroy()
        }
        latestNetworkMediaUrls.remove(tabId)
        latestNetworkPlaylistUrls.remove(tabId)
        networkAudioSegments.remove(tabId)
        networkMediaSegments.remove(tabId)
        clearTabMseBuffer(tabId)

        val currentTabs = _tabs.value
        if (currentTabs.size <= 1) {
            val replacement = BrowserTabState()
            _tabs.value = listOf(replacement)
            _activeTabId.value = replacement.id
            return
        }

        val index = currentTabs.indexOfFirst { it.id == tabId }
        val updated = currentTabs.filterNot { it.id == tabId }
        _tabs.value = updated
        if (_activeTabId.value == tabId) {
            val nextIndex = index.coerceAtMost(updated.lastIndex).coerceAtLeast(0)
            _activeTabId.value = updated[nextIndex].id
        }
    }

    fun goBack() {
        val tabId = _activeTabId.value
        val wv = webViews[tabId]
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        } else {
            goHome()
        }
    }

    fun goForward() {
        val wv = webViews[_activeTabId.value]
        if (wv != null && wv.canGoForward()) {
            wv.goForward()
        }
    }

    fun reloadOrStop() {
        val tab = _tabs.value.firstOrNull { it.id == _activeTabId.value } ?: return
        if (tab.isHomePage) return
        val wv = webViews[tab.id] ?: return
        if (tab.isLoading) {
            wv.stopLoading()
            updateTab(tab.id) { it.copy(isLoading = false) }
        } else {
            updateTab(tab.id) { it.copy(blockedCount = 0) }
            wv.reload()
        }
    }

    fun goHome() {
        val tabId = _activeTabId.value
        webViews[tabId]?.stopLoading()
        latestNetworkMediaUrls.remove(tabId)
        latestNetworkPlaylistUrls.remove(tabId)
        networkAudioSegments.remove(tabId)
        networkMediaSegments.remove(tabId)
        clearTabMseBuffer(tabId)
        updateTab(tabId) {
            it.copy(
                title = "New Tab",
                url = "",
                isLoading = false,
                progress = 0,
                isHomePage = true,
                blockedCount = 0
            )
        }
    }

    fun toggleShields() {
        val next = !_shieldsEnabled.value
        _shieldsEnabled.value = next
        _tabs.value.forEach { tab ->
            webViews[tab.id]?.let { wv ->
                WebViewFactory.configureSettings(wv, tab.isDesktopMode, next)
            }
        }
        val active = _tabs.value.firstOrNull { it.id == _activeTabId.value }
        if (active != null && !active.isHomePage) {
            webViews[active.id]?.reload()
        }
        _snackbarMessage.value = if (next) "Shields ON: Ads & popups blocked" else "Shields OFF"
    }

    fun toggleBackgroundPlay(context: Context) {
        val next = !_backgroundPlayEnabled.value
        _backgroundPlayEnabled.value = next
        webViews.values.forEach { wv ->
            wv.backgroundPlayEnabled = next
        }
        if (!next) {
            MediaPlaybackService.stop(context)
        }
        _snackbarMessage.value = if (next) {
            "Background Play ON: Video/audio continues with screen off"
        } else {
            "Background Play OFF"
        }
    }

    fun toggleDesktopMode() {
        val tabId = _activeTabId.value
        val current = _tabs.value.firstOrNull { it.id == tabId } ?: return
        val nextDesktop = !current.isDesktopMode
        updateTab(tabId) { it.copy(isDesktopMode = nextDesktop) }
        webViews[tabId]?.let { wv ->
            WebViewFactory.configureSettings(wv, nextDesktop, _shieldsEnabled.value)
            if (!current.isHomePage && current.url.isNotBlank()) {
                wv.reload()
            }
        }
        _snackbarMessage.value = if (nextDesktop) "Desktop site enabled" else "Mobile site enabled"
    }

    fun toggleBookmarkCurrentPage() {
        val tab = _tabs.value.firstOrNull { it.id == _activeTabId.value } ?: return
        if (tab.isHomePage || tab.url.isBlank()) {
            _snackbarMessage.value = "Open a website first to bookmark it"
            return
        }
        val existing = _bookmarks.value.firstOrNull { it.url == tab.url }
        if (existing != null) {
            _bookmarks.update { list -> list.filterNot { it.id == existing.id } }
            _snackbarMessage.value = "Removed from bookmarks"
        } else {
            _bookmarks.update { list ->
                list + Bookmark(
                    title = tab.title.ifBlank { tab.url },
                    url = tab.url
                )
            }
            _snackbarMessage.value = "Bookmarked ${tab.title}"
        }
    }

    fun removeBookmark(id: String) {
        _bookmarks.update { list -> list.filterNot { it.id == id } }
    }

    fun clearBrowsingData() {
        webViews.values.forEach { wv ->
            wv.clearCache(true)
            wv.clearHistory()
        }
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
        _snackbarMessage.value = "Cleared cache, cookies, and history"
    }

    fun exitFullscreenVideo() {
        val current = _fullscreenVideo.value ?: return
        _fullscreenVideo.value = null
        try {
            current.callback.onCustomViewHidden()
        } catch (_: Exception) {
            // Ignore if already hidden
        }
    }

    fun consumeSnackbar() {
        _snackbarMessage.value = null
    }

    fun downloadActiveAudio(context: Context) {
        if (_isDownloadingAudio.value) return
        val tab = _tabs.value.firstOrNull { it.id == _activeTabId.value } ?: return
        val media = tab.activeMedia ?: return

        val mseFile = mseAudioFiles[tab.id]
        if (mseFile != null && mseFile.exists() && mseFile.length() > 4096L) {
            _isDownloadingAudio.value = true
            _snackbarMessage.value = "Loading full song audio..."
            pendingDownloadAppContext = context.applicationContext
            pendingDownloadTabId = tab.id
            val wv = webViews[tab.id]
            if (wv != null) {
                wv.evaluateJavascript(
                    "if (window.__inAppBufferFullSong) { window.__inAppBufferFullSong(); } else if (typeof InAppMediaBridge !== 'undefined') { InAppMediaBridge.onFullSongBuffered(); }",
                    null
                )
            } else {
                webViewCallbacks.onFullSongBuffered(tab.id)
            }
            return
        }

        val resolvedUrl = if (media.mediaUrl.startsWith("http://", ignoreCase = true) ||
            media.mediaUrl.startsWith("https://", ignoreCase = true)
        ) {
            media.mediaUrl
        } else {
            latestNetworkPlaylistUrls[tab.id] ?: latestNetworkMediaUrls[tab.id].orEmpty()
        }
        val segments = networkAudioSegments[tab.id]?.takeIf { it.isNotEmpty() }?.toList()
            ?: networkMediaSegments[tab.id]?.toList().orEmpty()

        if (resolvedUrl.isBlank() && segments.isEmpty()) {
            _snackbarMessage.value = "Cannot extract audio: stream URL is protected or unavailable"
            return
        }

        val userAgent = if (tab.isDesktopMode) {
            WebViewFactory.DESKTOP_USER_AGENT
        } else {
            WebViewFactory.MOBILE_USER_AGENT
        }

        _isDownloadingAudio.value = true
        _snackbarMessage.value = if (segments.size > 1 &&
            !resolvedUrl.lowercase().substringBefore('?').endsWith(".m3u8") &&
            !resolvedUrl.lowercase().substringBefore('?').endsWith(".mpd")
        ) {
            "Connecting ${segments.size} audio pieces to MP3..."
        } else {
            "Extracting highest-quality MP3..."
        }

        viewModelScope.launch {
            val result = AudioExtractor.extractHighestQualityMp3ToDownloads(
                context = context,
                mediaInfo = media.copy(mediaUrl = resolvedUrl, segmentUrls = segments),
                userAgent = userAgent
            )
            _isDownloadingAudio.value = false
            _snackbarMessage.value = when (result) {
                is AudioExtractor.Result.Success -> "Downloaded MP3 to Downloads: ${result.fileName}"
                is AudioExtractor.Result.Error -> "Audio download failed: ${result.message}"
            }
        }
    }

    private fun updateTab(tabId: String, transform: (BrowserTabState) -> BrowserTabState) {
        _tabs.update { list ->
            list.map { if (it.id == tabId) transform(it) else it }
        }
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("about:", ignoreCase = true)
        ) {
            return trimmed
        }
        val looksLikeDomain = !trimmed.contains(" ") &&
            (trimmed.contains(".") || trimmed.startsWith("localhost", ignoreCase = true))
        return if (looksLikeDomain) {
            "https://$trimmed"
        } else {
            "https://duckduckgo.com/?q=${Uri.encode(trimmed)}"
        }
    }

    private fun clearTabMseBuffer(tabId: String) {
        mseWriteExecutor.execute {
            val removed = mseAudioFiles.remove(tabId)
            if (removed != null && removed.exists()) {
                removed.delete()
            }
            seenChunkHashes.remove(tabId)
        }
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    override fun onCleared() {
        super.onCleared()
        mseWriteExecutor.execute {
            mseAudioFiles.values.forEach { if (it.exists()) it.delete() }
            mseAudioFiles.clear()
        }
        mseWriteExecutor.shutdown()
        webViews.values.forEach { wv ->
            wv.stopLoading()
            wv.destroy()
        }
        webViews.clear()
    }
}
