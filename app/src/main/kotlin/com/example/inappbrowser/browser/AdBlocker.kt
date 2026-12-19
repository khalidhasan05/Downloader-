package com.example.inappbrowser.browser

import android.net.Uri
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream

/**
 * Brave-style network, popup, and cosmetic ad/tracker blocker.
 */
object AdBlocker {

    private val blockedDomains: Set<String> = hashSetOf(
        // Google / YouTube Ads & Trackers
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "adservice.google.com",
        "pagead2.googlesyndication.com",
        "tpc.googlesyndication.com",
        "ads.youtube.com",
        "s0.2mdn.net",
        "admob.com",
        "google-analytics.com",
        "googletagmanager.com",
        "googletagservices.com",
        // Major Ad Networks & Popups
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "adsterra.com",
        "exoclick.com",
        "juicyads.com",
        "trafficjunky.net",
        "hilltopads.net",
        "clickadu.com",
        "admaven.com",
        "adcash.com",
        "revcontent.com",
        "taboola.com",
        "outbrain.com",
        "mgid.com",
        "adnxs.com",
        "pubmatic.com",
        "rubiconproject.com",
        "openx.net",
        "criteo.com",
        "criteo.net",
        "casalemedia.com",
        "smartadserver.com",
        "advertising.com",
        "amazon-adsystem.com",
        "media.net",
        "bidswitch.net",
        "adsrvr.org",
        "yieldmo.com",
        "sharethrough.com",
        "teads.tv",
        "moatads.com",
        "quantserve.com",
        "scorecardresearch.com",
        "chartbeat.com",
        "hotjar.com",
        "mixpanel.com",
        "segment.io",
        "amplitude.com",
        "appsflyer.com",
        "branch.io",
        "adjust.com",
        "zedo.com",
        "adroll.com",
        "buysellads.com",
        "carbonads.net",
        "infolinks.com"
    )

    private val blockedUrlSubstrings: List<String> = listOf(
        "/pagead/",
        "/ptracking",
        "/api/stats/ads",
        "/get_midroll_info",
        "/ad_break",
        "adserver.",
        "/adsystem/",
        "/popunder",
        "/pop-under",
        "doubleclick.net/gampad",
        "googlesyndication.com/pagead",
        "facebook.com/tr/",
        "connect.facebook.net/en_US/fbevents.js"
    )

    fun isAdOrTracker(url: String): Boolean {
        val lower = url.lowercase()
        val host = try {
            Uri.parse(lower).host.orEmpty()
        } catch (_: Exception) {
            ""
        }

        if (host.isNotEmpty() && isHostBlocked(host)) {
            return true
        }

        return blockedUrlSubstrings.any { lower.contains(it) }
    }

    private fun isHostBlocked(host: String): Boolean {
        if (blockedDomains.contains(host)) return true
        var dotIndex = host.indexOf('.')
        while (dotIndex != -1) {
            val parent = host.substring(dotIndex + 1)
            if (blockedDomains.contains(parent)) return true
            dotIndex = host.indexOf('.', dotIndex + 1)
        }
        return false
    }

    fun emptyResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "utf-8",
            ByteArrayInputStream(ByteArray(0))
        )
    }

    /**
     * JavaScript injected into pages when Shields are enabled:
     * 1. Blocks window.open popups from scripts.
     * 2. Hides common ad containers and popup overlays via CSS.
     * 3. Auto-skips YouTube ad overlays/buttons if any slip through.
     */
    const val COSMETIC_AND_POPUP_SHIELD_JS = """
        (function() {
            if (window.__inAppShieldsInjected) return;
            window.__inAppShieldsInjected = true;

            // 1. Neutralize intrusive pop-unders / script-triggered popups
            const origOpen = window.open;
            window.open = function(url) {
                if (!url || url === 'about:blank') return null;
                return null;
            };

            // 2. Inject cosmetic ad-hiding stylesheet
            const style = document.createElement('style');
            style.id = '__inapp_shields_css';
            style.textContent = `
                ins.adsbygoogle,
                .adsbygoogle,
                [id^="google_ads_iframe"],
                [id^="div-gpt-ad"],
                .ad-banner,
                .ad-container,
                .ad-slot,
                .adsbox,
                .sponsored-content,
                ytd-ad-slot-renderer,
                ytd-banner-promo-renderer,
                ytd-promoted-sparkles-web-renderer,
                ytm-promoted-sparkles-web-renderer,
                .ytp-ad-module,
                .ytp-ad-overlay-container,
                .ytp-ad-text-overlay {
                    display: none !important;
                    visibility: hidden !important;
                    height: 0 !important;
                    min-height: 0 !important;
                }
            `;
            (document.head || document.documentElement).appendChild(style);

            // 3. Auto-skip YouTube video ads if any pre-roll/mid-roll appears
            setInterval(function() {
                const skipBtn = document.querySelector(
                    '.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button'
                );
                if (skipBtn) skipBtn.click();

                const adShowing = document.querySelector('.ad-showing, .ad-interrupting');
                if (adShowing) {
                    const video = document.querySelector('video');
                    if (video && isFinite(video.duration) && video.duration > 0) {
                        video.muted = true;
                        video.currentTime = video.duration;
                    }
                }
            }, 600);
        })();
    """

    /**
     * JavaScript injected when Background Playback is enabled so YouTube and other
     * web video players do not pause when the screen turns off or app is backgrounded.
     */
    const val BACKGROUND_PLAY_SHIM_JS = """
        (function() {
            if (window.__inAppBgPlayInjected) return;
            window.__inAppBgPlayInjected = true;

            try {
                Object.defineProperty(document, 'hidden', {
                    configurable: true,
                    get: function() { return false; }
                });
                Object.defineProperty(document, 'visibilityState', {
                    configurable: true,
                    get: function() { return 'visible'; }
                });
                Object.defineProperty(document, 'webkitHidden', {
                    configurable: true,
                    get: function() { return false; }
                });
                Object.defineProperty(document, 'webkitVisibilityState', {
                    configurable: true,
                    get: function() { return 'visible'; }
                });
            } catch (e) {}

            const stopVisibility = function(e) {
                e.stopImmediatePropagation();
            };
            document.addEventListener('visibilitychange', stopVisibility, true);
            document.addEventListener('webkitvisibilitychange', stopVisibility, true);
            window.addEventListener('pagehide', stopVisibility, true);
            window.addEventListener('blur', stopVisibility, true);
        })();
    """
}
