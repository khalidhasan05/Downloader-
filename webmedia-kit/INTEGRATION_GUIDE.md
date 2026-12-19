# Trigrain WebMedia Pack (`webmedia-kit`)

This pack bundles three standalone features extracted from `InAppBrowser` so you can merge them into **Trigrain**:
1. **Background Playback** (`BackgroundPlayWebView` + `MediaPlaybackService`) — keeps YouTube and web audio/video playing when minimized or screen is off.
2. **Ad, Tracker & Popup Blocker** (`AdBlocker` + `WebMediaController`) — blocks ad/tracker requests, cosmetic ads, YouTube ad overlays, and unwanted JS popups.
3. **Full-Song MP3 Audio Extraction** (`AudioExtractor` + `WebMediaController`) — captures MSE/SABR, `.m3u8`, byte-range, or split-segment streams and extracts a single **320 kbps MP3** into `Downloads`.

---

## Option A: Merge Using the Prebuilt `.aar` (`webmedia-kit-release.aar`)

1. Copy `webmedia-kit-release.aar` into `app/libs/` in your **Trigrain** project.
2. In your **Trigrain** `app/build.gradle.kts`:
   ```kotlin
   dependencies {
       implementation(files("libs/webmedia-kit-release.aar"))

       // Required transitive dependencies for the AAR:
       implementation("androidx.core:core-ktx:1.18.0")
       implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
       implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.7")
       implementation("com.arthenica:smart-exception-java:0.2.1")
   }
   ```
   *(Make sure `mavenCentral()` is in `settings.gradle.kts`.)*

## Option B: Merge as a Gradle Module or Source Files

- Copy the entire `webmedia-kit/` folder into your **Trigrain** root directory and add `include(":webmedia-kit")` to `settings.gradle.kts` + `implementation(project(":webmedia-kit"))` to `app/build.gradle.kts`.
- Or copy the `.kt` files from `src/com/trigrain/webmedia/` directly into your app package and add the `ffmpeg-kit-full` + `smart-exception-java` dependencies above.

---

## Quick Usage in Trigrain

1. **Use `BackgroundPlayWebView`** in your layout/Compose `AndroidView`:
   ```kotlin
   val webView = BackgroundPlayWebView(context)
   val mediaController = WebMediaController(context, object : WebMediaController.Listener {
       override fun onMediaStateChanged(activeMedia: ActiveMediaInfo?) {
           // Show/hide your Download MP3 button when activeMedia != null
       }
       override fun onAdOrPopupBlocked(totalBlockedOnPage: Int) { }
       override fun onDownloadProgress(isDownloading: Boolean, statusMessage: String?) { }
       override fun onDownloadComplete(result: AudioExtractor.Result) {
           // AudioExtractor.Result.Success(fileName) or Error(message)
       }
   })
   mediaController.attach(webView)
   ```

2. **Hook `WebViewClient` & `WebChromeClient`**:
   ```kotlin
   webView.webViewClient = object : WebViewClient() {
       override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?) =
           mediaController.onShouldInterceptRequest(request)

       override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
           mediaController.injectScripts(view, isNewNavigation = true)
       }

       override fun onPageFinished(view: WebView, url: String?) {
           mediaController.injectScripts(view, isNewNavigation = false)
       }
   }

   webView.webChromeClient = object : WebChromeClient() {
       override fun onJsAlert(v: WebView?, u: String?, m: String?, r: JsResult?) =
           mediaController.handleJsPopup(r)
       override fun onJsConfirm(v: WebView?, u: String?, m: String?, r: JsResult?) =
           mediaController.handleJsPopup(r)
       override fun onJsPrompt(v: WebView?, u: String?, m: String?, d: String?, r: JsPromptResult?) =
           mediaController.handleJsPrompt(r)
   }
   ```

3. **Trigger MP3 Download**:
   ```kotlin
   mediaController.downloadActiveAudioMp3()
   ```

4. **Background Playback in your `Activity`**:
   ```kotlin
   override fun onStart() {
       super.onStart()
       MediaPlaybackService.stop(this)
   }

   override fun onStop() {
       super.onStop()
       if (!isChangingConfigurations && mediaController.backgroundPlayEnabled) {
           MediaPlaybackService.start(
               context = this,
               title = webView.title ?: "Playing media",
               appName = "Trigrain",
               targetActivity = MainActivity::class.java
           )
       }
   }
   ```
