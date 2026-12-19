package com.trigrain.webmedia

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Drop-in controller that adds:
 * 1. Brave-style ad, tracker, and popup blocking (AdBlocker)
 * 2. Background playback support (BackgroundPlayWebView + MediaPlaybackService)
 * 3. Full-song MSE/stream MP3 extraction to Downloads (AudioExtractor)
 */
class WebMediaController(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onMediaStateChanged(activeMedia: ActiveMediaInfo?)
        fun onAdOrPopupBlocked(totalBlockedOnPage: Int)
        fun onDownloadProgress(isDownloading: Boolean, statusMessage: String?)
        fun onDownloadComplete(result: AudioExtractor.Result)
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val writeExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    var shieldsEnabled: Boolean = true

    @Volatile
    var backgroundPlayEnabled: Boolean = true
        set(value) {
            field = value
            attachedWebView?.backgroundPlayEnabled = value
        }

    private var attachedWebView: BackgroundPlayWebView? = null
    private var blockedCount = 0
    private var latestPlaylistUrl: String? = null
    private var latestMediaUrl: String? = null
    private val audioSegments = mutableListOf<String>()
    private val mediaSegments = mutableListOf<String>()
    private var mseAudioFile: File? = null
    private val seenChunkHashes = HashSet<String>()
    private var activeMedia: ActiveMediaInfo? = null
    private var isDownloading = false

    /**
     * Configures [webView] with ad/popup blocking, background-play shim,
     * and full-song MP3 capture. Call once when creating your WebView.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun attach(webView: BackgroundPlayWebView) {
        attachedWebView = webView
        webView.backgroundPlayEnabled = backgroundPlayEnabled
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = !shieldsEnabled
        }
        webView.addJavascriptInterface(MediaBridge(), "InAppMediaBridge")
    }

    /**
     * Call from your WebViewClient.shouldInterceptRequest.
     * Returns an empty response when an ad/tracker is blocked, or null to allow.
     */
    fun onShouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse? {
        val url = request?.url?.toString() ?: return null
        if (shieldsEnabled && !request.isForMainFrame && AdBlocker.isAdOrTracker(url)) {
            blockedCount++
            mainHandler.post { listener.onAdOrPopupBlocked(blockedCount) }
            return AdBlocker.emptyResponse()
        }
        if (!request.isForMainFrame && isLikelyMediaUrl(url)) {
            recordNetworkMedia(url)
        }
        return null
    }

    /**
     * Call from your WebViewClient.onPageStarted / onPageFinished.
     */
    fun injectScripts(webView: WebView, isNewNavigation: Boolean = false) {
        if (isNewNavigation) {
            blockedCount = 0
            resetMediaSession()
        }
        if (shieldsEnabled) {
            webView.evaluateJavascript(AdBlocker.COSMETIC_AND_POPUP_SHIELD_JS, null)
        }
        if (backgroundPlayEnabled) {
            webView.evaluateJavascript(AdBlocker.BACKGROUND_PLAY_SHIM_JS, null)
        }
        webView.evaluateJavascript(MEDIA_DETECTOR_JS, null)
    }

    /**
     * Helper for WebChromeClient JS popup blocking (onJsAlert/Confirm/Prompt).
     * Returns true if blocked.
     */
    fun handleJsPopup(result: JsResult?): Boolean {
        if (!shieldsEnabled) return false
        result?.cancel()
        blockedCount++
        listener.onAdOrPopupBlocked(blockedCount)
        return true
    }

    fun handleJsPrompt(result: JsPromptResult?): Boolean {
        if (!shieldsEnabled) return false
        result?.cancel()
        blockedCount++
        listener.onAdOrPopupBlocked(blockedCount)
        return true
    }

    /**
     * Downloads the currently playing video/audio as a single highest-quality 320 kbps MP3
     * to the device Downloads folder without prompting for quality or format.
     */
    fun downloadActiveAudioMp3(userAgent: String = attachedWebView?.settings?.userAgentString.orEmpty()) {
        if (isDownloading) return
        val media = activeMedia ?: return

        val currentMseFile = mseAudioFile
        if (currentMseFile != null && currentMseFile.exists() && currentMseFile.length() > 4096L) {
            isDownloading = true
            listener.onDownloadProgress(true, "Loading full song audio...")
            val wv = attachedWebView
            if (wv != null) {
                wv.evaluateJavascript(
                    "if (window.__inAppBufferFullSong) { window.__inAppBufferFullSong(); } else if (typeof InAppMediaBridge !== 'undefined') { InAppMediaBridge.onFullSongBuffered(); }",
                    null
                )
            } else {
                triggerLocalMseExtraction(media.title)
            }
            return
        }

        val resolvedUrl = if (media.mediaUrl.startsWith("http://", ignoreCase = true) ||
            media.mediaUrl.startsWith("https://", ignoreCase = true)
        ) {
            media.mediaUrl
        } else {
            latestPlaylistUrl ?: latestMediaUrl.orEmpty()
        }
        val segments = audioSegments.takeIf { it.isNotEmpty() }?.toList() ?: mediaSegments.toList()

        isDownloading = true
        listener.onDownloadProgress(true, "Extracting highest-quality MP3...")
        scope.launch {
            val result = AudioExtractor.extractHighestQualityMp3ToDownloads(
                context = appContext,
                mediaInfo = media.copy(mediaUrl = resolvedUrl, segmentUrls = segments),
                userAgent = userAgent
            )
            isDownloading = false
            listener.onDownloadProgress(false, null)
            listener.onDownloadComplete(result)
        }
    }

    fun release() {
        resetMediaSession()
        writeExecutor.shutdown()
        scope.cancel()
        attachedWebView = null
    }

    private fun triggerLocalMseExtraction(title: String) {
        writeExecutor.execute {
            val file = mseAudioFile
            scope.launch {
                if (file == null || !file.exists() || file.length() == 0L) {
                    isDownloading = false
                    listener.onDownloadProgress(false, null)
                    listener.onDownloadComplete(AudioExtractor.Result.Error("No audio data captured"))
                    return@launch
                }
                listener.onDownloadProgress(true, "Extracting highest-quality MP3...")
                val result = AudioExtractor.extractFromLocalFileToMp3Downloads(appContext, file, title)
                isDownloading = false
                listener.onDownloadProgress(false, null)
                listener.onDownloadComplete(result)
            }
        }
    }

    private fun recordNetworkMedia(url: String) {
        val lower = url.lowercase()
        val path = lower.substringBefore('?')
        if (path.endsWith(".m3u8") || path.endsWith(".mpd")) {
            latestPlaylistUrl = url
        } else if (lower.contains("mime=audio") ||
            path.endsWith(".m4a") || path.endsWith(".mp3") ||
            path.endsWith(".aac") || path.endsWith(".ogg") || path.endsWith(".opus")
        ) {
            latestMediaUrl = url
            if (!audioSegments.contains(url)) {
                if (audioSegments.size >= 200) audioSegments.removeAt(0)
                audioSegments.add(url)
            }
        } else {
            if (latestMediaUrl == null) latestMediaUrl = url
            if (!mediaSegments.contains(url)) {
                if (mediaSegments.size >= 200) mediaSegments.removeAt(0)
                mediaSegments.add(url)
            }
        }
    }

    private fun resetMediaSession() {
        latestPlaylistUrl = null
        latestMediaUrl = null
        audioSegments.clear()
        mediaSegments.clear()
        writeExecutor.execute {
            mseAudioFile?.let { if (it.exists()) it.delete() }
            mseAudioFile = null
            seenChunkHashes.clear()
        }
    }

    private inner class MediaBridge {
        @JavascriptInterface
        fun onMediaStateChanged(
            isPlaying: Boolean,
            srcUrl: String?,
            title: String?,
            pageUrl: String?,
            isAudioOnly: Boolean
        ) {
            mainHandler.post {
                if (!isPlaying) {
                    activeMedia = null
                    listener.onMediaStateChanged(null)
                    return@post
                }
                val rawSrc = srcUrl.orEmpty()
                val resolved = if (rawSrc.startsWith("http://", true) || rawSrc.startsWith("https://", true)) {
                    rawSrc
                } else {
                    latestPlaylistUrl ?: latestMediaUrl.orEmpty().ifBlank { rawSrc }
                }
                val info = ActiveMediaInfo(
                    mediaUrl = resolved,
                    segmentUrls = audioSegments.takeIf { it.isNotEmpty() }?.toList() ?: mediaSegments.toList(),
                    pageUrl = pageUrl.orEmpty(),
                    title = title.orEmpty(),
                    isAudioOnly = isAudioOnly
                )
                activeMedia = info
                listener.onMediaStateChanged(info)
            }
        }

        @JavascriptInterface
        fun onMseAudioChunk(base64Data: String?, mimeType: String?) {
            if (base64Data.isNullOrEmpty()) return
            writeExecutor.execute {
                try {
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    if (bytes.isEmpty()) return@execute
                    val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                    val hash = digest.joinToString("") { "%02x".format(it) }
                    if (!seenChunkHashes.add(hash)) return@execute

                    val ext = if (mimeType.orEmpty().contains("webm", true)) "webm" else "m4a"
                    val file = mseAudioFile ?: File(
                        appContext.cacheDir,
                        "trigrain_mse_audio_${System.currentTimeMillis()}.$ext"
                    ).also { mseAudioFile = it }
                    if (file.exists() && file.length() > 80L * 1024L * 1024L) return@execute
                    FileOutputStream(file, true).use { it.write(bytes) }
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun onNewMediaSession(reason: String?) {
            resetMediaSession()
        }

        @JavascriptInterface
        fun onFullSongBuffered() {
            mainHandler.post {
                val title = activeMedia?.title.orEmpty().ifBlank { "audio" }
                triggerLocalMseExtraction(title)
            }
        }
    }

    private fun isLikelyMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore('?')
        if (path.endsWith(".mp4") || path.endsWith(".m4a") || path.endsWith(".mp3") ||
            path.endsWith(".aac") || path.endsWith(".ogg") || path.endsWith(".opus") ||
            path.endsWith(".webm") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".m4f")
        ) return true
        return lower.contains("/videoplayback") || lower.contains("mime=audio") || lower.contains("mime=video")
    }

    companion object {
        private const val MEDIA_DETECTOR_JS = """
            (function() {
                if (window.__inAppMediaDetectorInjected) return;
                window.__inAppMediaDetectorInjected = true;

                try {
                    if (typeof MediaSource !== 'undefined' && typeof SourceBuffer !== 'undefined') {
                        window.__inAppActiveAudioSB = null;
                        const origAddSB = MediaSource.prototype.addSourceBuffer;
                        MediaSource.prototype.addSourceBuffer = function(mimeType) {
                            const sb = origAddSB.apply(this, arguments);
                            try {
                                const lower = (mimeType || '').toLowerCase();
                                if (lower.indexOf('audio') !== -1 || lower.indexOf('mp4a') !== -1) {
                                    window.__inAppActiveAudioSB = sb;
                                    sb.__inAppIsAudio = true;
                                    sb.__inAppMime = mimeType || 'audio/mp4';
                                    if (typeof InAppMediaBridge !== 'undefined') {
                                        InAppMediaBridge.onNewMediaSession('addSourceBuffer');
                                    }
                                }
                            } catch (e) {}
                            return sb;
                        };

                        const origAppend = SourceBuffer.prototype.appendBuffer;
                        SourceBuffer.prototype.appendBuffer = function(data) {
                            try {
                                if (this.__inAppIsAudio &&
                                    this === window.__inAppActiveAudioSB &&
                                    typeof InAppMediaBridge !== 'undefined' &&
                                    data
                                ) {
                                    const bytes = data instanceof ArrayBuffer
                                        ? new Uint8Array(data)
                                        : new Uint8Array(data.buffer, data.byteOffset, data.byteLength);
                                    if (bytes.length > 0) {
                                        let binary = '';
                                        const chunkSize = 0x8000;
                                        for (let i = 0; i < bytes.length; i += chunkSize) {
                                            binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunkSize));
                                        }
                                        InAppMediaBridge.onMseAudioChunk(btoa(binary), this.__inAppMime || 'audio/mp4');
                                    }
                                }
                            } catch (e) {}
                            return origAppend.apply(this, arguments);
                        };
                    }
                } catch (e) {}

                window.__inAppBufferFullSong = function() {
                    const mediaEls = document.querySelectorAll('video, audio');
                    let el = null;
                    for (let i = 0; i < mediaEls.length; i++) {
                        if (!mediaEls[i].paused && !mediaEls[i].ended) { el = mediaEls[i]; break; }
                    }
                    if (!el && mediaEls.length > 0) el = mediaEls[0];
                    if (!el || !isFinite(el.duration) || el.duration <= 0) {
                        if (typeof InAppMediaBridge !== 'undefined') InAppMediaBridge.onFullSongBuffered();
                        return;
                    }
                    const duration = el.duration;
                    const getBufferedEnd = function() {
                        if (!el.buffered || el.buffered.length === 0) return 0;
                        return el.buffered.end(el.buffered.length - 1);
                    };
                    if (getBufferedEnd() >= duration - 1.5) {
                        if (typeof InAppMediaBridge !== 'undefined') InAppMediaBridge.onFullSongBuffered();
                        return;
                    }
                    const origTime = el.currentTime;
                    const origMuted = el.muted;
                    const wasPaused = el.paused;
                    el.muted = true;
                    let ticks = 0;
                    const timer = setInterval(function() {
                        ticks++;
                        const bufEnd = getBufferedEnd();
                        if (bufEnd >= duration - 1.5 || ticks >= 90) {
                            clearInterval(timer);
                            try {
                                el.currentTime = origTime;
                                el.muted = origMuted;
                                if (wasPaused) el.pause();
                            } catch (e) {}
                            if (typeof InAppMediaBridge !== 'undefined') InAppMediaBridge.onFullSongBuffered();
                            return;
                        }
                        try {
                            const nextPos = Math.min(duration - 0.5, Math.max(el.currentTime, bufEnd) + 0.25);
                            if (Math.abs(el.currentTime - nextPos) > 0.1) el.currentTime = nextPos;
                        } catch (e) {}
                    }, 400);
                };

                function reportActiveMedia() {
                    if (typeof InAppMediaBridge === 'undefined') return;
                    const mediaEls = document.querySelectorAll('video, audio');
                    let active = null;
                    for (let i = 0; i < mediaEls.length; i++) {
                        const el = mediaEls[i];
                        if (!el.paused && !el.ended && el.readyState >= 1) { active = el; break; }
                    }
                    if (active) {
                        InAppMediaBridge.onMediaStateChanged(
                            true,
                            active.currentSrc || active.src || '',
                            document.title || '',
                            window.location.href || '',
                            active.tagName === 'AUDIO'
                        );
                    } else {
                        InAppMediaBridge.onMediaStateChanged(false, '', document.title || '', window.location.href || '', false);
                    }
                }

                document.addEventListener('play', reportActiveMedia, true);
                document.addEventListener('playing', reportActiveMedia, true);
                document.addEventListener('pause', reportActiveMedia, true);
                document.addEventListener('ended', reportActiveMedia, true);
                setInterval(reportActiveMedia, 1500);
            })();
        """
    }
}
