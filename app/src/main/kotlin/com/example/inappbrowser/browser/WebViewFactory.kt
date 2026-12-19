package com.example.inappbrowser.browser

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

object WebViewFactory {

    const val MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    interface Callbacks {
        fun isShieldsEnabled(): Boolean
        fun isBackgroundPlayEnabled(): Boolean
        fun onPageStarted(tabId: String, url: String)
        fun onPageFinished(tabId: String, url: String, title: String?, canGoBack: Boolean, canGoForward: Boolean)
        fun onProgressChanged(tabId: String, progress: Int)
        fun onTitleReceived(tabId: String, title: String)
        fun onOpenNewTabRequested(url: String)
        fun onShowFullscreenVideo(view: View, callback: WebChromeClient.CustomViewCallback)
        fun onHideFullscreenVideo()
        fun onExternalAppBlocked(schemeOrMessage: String)
        fun onBlockedItem(tabId: String)
        fun onNetworkMediaDetected(tabId: String, mediaUrl: String)
        fun onMediaPlaybackChanged(
            tabId: String,
            isPlaying: Boolean,
            srcUrl: String,
            title: String,
            pageUrl: String,
            isAudioOnly: Boolean
        )
        fun onMseAudioChunk(tabId: String, base64Data: String, mimeType: String)
        fun onNewMediaSession(tabId: String, reason: String)
        fun onFullSongBuffered(tabId: String)
    }

    private class MediaBridge(
        private val tabId: String,
        private val callbacks: Callbacks
    ) {
        private val mainHandler = Handler(Looper.getMainLooper())

        @JavascriptInterface
        fun onMediaStateChanged(
            isPlaying: Boolean,
            srcUrl: String?,
            title: String?,
            pageUrl: String?,
            isAudioOnly: Boolean
        ) {
            mainHandler.post {
                callbacks.onMediaPlaybackChanged(
                    tabId = tabId,
                    isPlaying = isPlaying,
                    srcUrl = srcUrl.orEmpty(),
                    title = title.orEmpty(),
                    pageUrl = pageUrl.orEmpty(),
                    isAudioOnly = isAudioOnly
                )
            }
        }

        @JavascriptInterface
        fun onMseAudioChunk(base64Data: String?, mimeType: String?) {
            if (base64Data.isNullOrEmpty()) return
            callbacks.onMseAudioChunk(
                tabId = tabId,
                base64Data = base64Data,
                mimeType = mimeType.orEmpty()
            )
        }

        @JavascriptInterface
        fun onNewMediaSession(reason: String?) {
            callbacks.onNewMediaSession(tabId, reason.orEmpty())
        }

        @JavascriptInterface
        fun onFullSongBuffered() {
            mainHandler.post {
                callbacks.onFullSongBuffered(tabId)
            }
        }
    }

    private const val MEDIA_DETECTOR_JS = """
        (function() {
            if (window.__inAppMediaDetectorInjected) return;
            window.__inAppMediaDetectorInjected = true;

            // Hook MediaSource/SourceBuffer to capture clean demuxed audio chunks
            // for MSE/SABR players (such as YouTube) where direct URLs use UMP.
            try {
                if (typeof MediaSource !== 'undefined' && typeof SourceBuffer !== 'undefined') {
                    window.__inAppActiveAudioSB = null;
                    window.__inAppLastUrl = window.location.href;

                    const origAddSB = MediaSource.prototype.addSourceBuffer;
                    MediaSource.prototype.addSourceBuffer = function(mimeType) {
                        const sb = origAddSB.apply(this, arguments);
                        try {
                            const lower = (mimeType || '').toLowerCase();
                            if (lower.indexOf('audio') !== -1 || lower.indexOf('mp4a') !== -1) {
                                // New audio SourceBuffer = new song/media session: reset previous buffer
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

            // Expose helper to buffer the entire song before FFmpeg extraction
            window.__inAppBufferFullSong = function() {
                const mediaEls = document.querySelectorAll('video, audio');
                let el = null;
                for (let i = 0; i < mediaEls.length; i++) {
                    if (!mediaEls[i].paused && !mediaEls[i].ended) {
                        el = mediaEls[i];
                        break;
                    }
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
                const maxTicks = 90; // ~36 seconds safety cap

                const timer = setInterval(function() {
                    ticks++;
                    const bufEnd = getBufferedEnd();
                    if (bufEnd >= duration - 1.5 || ticks >= maxTicks) {
                        clearInterval(timer);
                        try {
                            el.currentTime = origTime;
                            el.muted = origMuted;
                            if (wasPaused) el.pause();
                        } catch (e) {}
                        if (typeof InAppMediaBridge !== 'undefined') {
                            InAppMediaBridge.onFullSongBuffered();
                        }
                        return;
                    }
                    try {
                        // Step slightly past buffered end to trigger sequential fetch of remaining chunks
                        const nextPos = Math.min(duration - 0.5, Math.max(el.currentTime, bufEnd) + 0.25);
                        if (Math.abs(el.currentTime - nextPos) > 0.1) {
                            el.currentTime = nextPos;
                        }
                    } catch (e) {}
                }, 400);
            };

            function reportActiveMedia() {
                if (typeof InAppMediaBridge === 'undefined') return;
                const mediaEls = document.querySelectorAll('video, audio');
                let active = null;
                for (let i = 0; i < mediaEls.length; i++) {
                    const el = mediaEls[i];
                    if (!el.paused && !el.ended && el.readyState >= 1) {
                        active = el;
                        break;
                    }
                }
                if (active) {
                    const src = active.currentSrc || active.src || '';
                    InAppMediaBridge.onMediaStateChanged(
                        true,
                        src,
                        document.title || '',
                        window.location.href || '',
                        active.tagName === 'AUDIO'
                    );
                } else {
                    InAppMediaBridge.onMediaStateChanged(
                        false,
                        '',
                        document.title || '',
                        window.location.href || '',
                        false
                    );
                }
            }

            document.addEventListener('play', reportActiveMedia, true);
            document.addEventListener('playing', reportActiveMedia, true);
            document.addEventListener('pause', reportActiveMedia, true);
            document.addEventListener('ended', reportActiveMedia, true);
            setInterval(reportActiveMedia, 1500);
        })();
    """

    private fun isLikelyMediaUrl(url: String): Boolean {
        val lower = url.lowercase()
        val path = lower.substringBefore('?')
        if (path.endsWith(".mp4") || path.endsWith(".m4a") || path.endsWith(".mp3") ||
            path.endsWith(".aac") || path.endsWith(".ogg") || path.endsWith(".opus") ||
            path.endsWith(".webm") || path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            path.endsWith(".ts") || path.endsWith(".m4s") || path.endsWith(".m4f")
        ) {
            return true
        }
        return lower.contains("/videoplayback") ||
            lower.contains("mime=audio") ||
            lower.contains("mime=video")
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun createWebView(
        context: Context,
        tabId: String,
        isDesktopMode: Boolean,
        callbacks: Callbacks
    ): BackgroundPlayWebView {
        val webView = BackgroundPlayWebView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isFocusable = true
            isFocusableInTouchMode = true
            backgroundPlayEnabled = callbacks.isBackgroundPlayEnabled()
        }

        configureSettings(webView, isDesktopMode, callbacks.isShieldsEnabled())
        webView.addJavascriptInterface(MediaBridge(tabId, callbacks), "InAppMediaBridge")

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return null
                if (callbacks.isShieldsEnabled() && !request.isForMainFrame && AdBlocker.isAdOrTracker(url)) {
                    callbacks.onBlockedItem(tabId)
                    return AdBlocker.emptyResponse()
                }
                if (!request.isForMainFrame && isLikelyMediaUrl(url)) {
                    callbacks.onNetworkMediaDetected(tabId, url)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url?.toString() ?: return false
                if (callbacks.isShieldsEnabled() && AdBlocker.isAdOrTracker(url)) {
                    callbacks.onBlockedItem(tabId)
                    return true
                }
                return handleUrlInApp(view, url, callbacks)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
                if (callbacks.isShieldsEnabled() && AdBlocker.isAdOrTracker(url)) {
                    callbacks.onBlockedItem(tabId)
                    return true
                }
                return handleUrlInApp(view, url, callbacks)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) {
                    callbacks.onPageStarted(tabId, url)
                }
                injectProtections(view, callbacks)
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (view != null) {
                    injectProtections(view, callbacks)
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                injectProtections(view, callbacks)
                callbacks.onPageFinished(
                    tabId = tabId,
                    url = url.orEmpty(),
                    title = view.title,
                    canGoBack = view.canGoBack(),
                    canGoForward = view.canGoForward()
                )
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                callbacks.onPageFinished(
                    tabId = tabId,
                    url = url.orEmpty(),
                    title = view.title,
                    canGoBack = view.canGoBack(),
                    canGoForward = view.canGoForward()
                )
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                callbacks.onProgressChanged(tabId, newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    callbacks.onTitleReceived(tabId, title)
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) {
                    callbacks.onShowFullscreenVideo(view, callback)
                }
            }

            override fun onHideCustomView() {
                callbacks.onHideFullscreenVideo()
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (callbacks.isShieldsEnabled()) {
                    result?.cancel()
                    callbacks.onBlockedItem(tabId)
                    return true
                }
                return super.onJsAlert(view, url, message, result)
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (callbacks.isShieldsEnabled()) {
                    result?.cancel()
                    callbacks.onBlockedItem(tabId)
                    return true
                }
                return super.onJsConfirm(view, url, message, result)
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (callbacks.isShieldsEnabled()) {
                    result?.cancel()
                    callbacks.onBlockedItem(tabId)
                    return true
                }
                return super.onJsPrompt(view, url, message, defaultValue, result)
            }

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (callbacks.isShieldsEnabled()) {
                    result?.confirm()
                    return true
                }
                return super.onJsBeforeUnload(view, url, message, result)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val protectedMedia = request.resources.filter {
                    it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                }
                if (protectedMedia.isNotEmpty()) {
                    request.grant(protectedMedia.toTypedArray())
                } else {
                    request.deny()
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                val parentView = view ?: return false

                // Block automatic/unwanted popups when Shields are enabled
                if (callbacks.isShieldsEnabled() && !isUserGesture) {
                    callbacks.onBlockedItem(tabId)
                    return false
                }

                val hitTest = parentView.hitTestResult
                val extraUrl = hitTest.extra
                if (!extraUrl.isNullOrBlank()) {
                    if (callbacks.isShieldsEnabled() && AdBlocker.isAdOrTracker(extraUrl)) {
                        callbacks.onBlockedItem(tabId)
                        return false
                    }
                    if (extraUrl.startsWith("http://") || extraUrl.startsWith("https://")) {
                        callbacks.onOpenNewTabRequested(extraUrl)
                        return false
                    }
                }

                if (callbacks.isShieldsEnabled() && isDialog) {
                    callbacks.onBlockedItem(tabId)
                    return false
                }

                // Capture user-initiated window.open() URLs via a temporary WebView so they open in-app
                val tempWebView = WebView(parentView.context)
                tempWebView.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(
                        temp: WebView,
                        request: WebResourceRequest
                    ): Boolean {
                        val targetUrl = request.url?.toString()
                        if (!targetUrl.isNullOrBlank()) {
                            if (callbacks.isShieldsEnabled() && AdBlocker.isAdOrTracker(targetUrl)) {
                                callbacks.onBlockedItem(tabId)
                            } else if (targetUrl.startsWith("http://") || targetUrl.startsWith("https://")) {
                                callbacks.onOpenNewTabRequested(targetUrl)
                            }
                        }
                        temp.destroy()
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = tempWebView
                resultMsg.sendToTarget()
                return true
            }
        }

        return webView
    }

    private fun injectProtections(view: WebView, callbacks: Callbacks) {
        if (callbacks.isShieldsEnabled()) {
            view.evaluateJavascript(AdBlocker.COSMETIC_AND_POPUP_SHIELD_JS, null)
        }
        if (callbacks.isBackgroundPlayEnabled()) {
            view.evaluateJavascript(AdBlocker.BACKGROUND_PLAY_SHIM_JS, null)
        }
        view.evaluateJavascript(MEDIA_DETECTOR_JS, null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configureSettings(
        webView: WebView,
        isDesktopMode: Boolean,
        shieldsEnabled: Boolean = true
    ) {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = !shieldsEnabled
            allowFileAccess = true
            allowContentAccess = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = if (isDesktopMode) DESKTOP_USER_AGENT else MOBILE_USER_AGENT
        }
    }

    private fun handleUrlInApp(
        view: WebView,
        url: String,
        callbacks: Callbacks
    ): Boolean {
        val lower = url.lowercase()
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("about:") ||
            lower.startsWith("data:") ||
            lower.startsWith("blob:") ||
            lower.startsWith("javascript:")
        ) {
            return false
        }

        if (lower.startsWith("intent://")) {
            try {
                val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME)
                val fallbackUrl = intent.getStringExtra("browser_fallback_url")
                    ?: intent.dataString?.takeIf {
                        it.startsWith("http://") || it.startsWith("https://")
                    }
                if (!fallbackUrl.isNullOrBlank()) {
                    view.loadUrl(fallbackUrl)
                    return true
                }
            } catch (_: Exception) {
                // Ignore malformed intent URIs
            }
            callbacks.onExternalAppBlocked("External app redirect blocked to stay in-app")
            return true
        }

        callbacks.onExternalAppBlocked("Kept in-app (blocked external link)")
        return true
    }
}
