package com.onyx.browser.automation.headless

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import java.io.ByteArrayInputStream
import java.util.regex.Pattern

/** Creates small, invisible, fast-loading offscreen WebViews for headless runs. */
object HeadlessWebViewFactory {

    private val BLOCK = Pattern.compile(
        "\\.(png|jpe?g|gif|webp|avif|svg|ico|woff2?|ttf|otf|eot)(\\?|$)|" +
        "(/media/|/video/|googlevideo|doubleclick|googlesyndication|facebook\\.net/tr|segment\\.io|sentry\\.io)",
        Pattern.CASE_INSENSITIVE
    )

    class Ctx(
        val webView: WebView,
        val pageFinished: CompletableDeferred<Unit>,
        val firstCommit: CompletableDeferred<Unit>,
    )

    @SuppressLint("SetJavaScriptEnabled")
    fun create(context: Context, config: HeadlessRunConfig): Ctx {
        val pageFinished = CompletableDeferred<Unit>()
        val firstCommit = CompletableDeferred<Unit>()
        val wv = WebView(context.applicationContext)

        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            loadsImagesAutomatically = !config.blockImages
            blockNetworkImage = config.blockImages
            mediaPlaybackRequiresUserGesture = config.blockMedia
            cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            if (config.desktopUa) {
                userAgentString = userAgentString.replace(" Mobile ", " ")
            }
            try {
                if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST)) {
                    androidx.webkit.WebSettingsCompat.setRequestedWithHeaderOriginAllowList(this, emptySet())
                }
            } catch (_: Throwable) {}
        }

        wv.setLayerType(android.view.View.LAYER_TYPE_NONE, null)
        wv.isVerticalFadingEdgeEnabled = false
        wv.isHorizontalFadingEdgeEnabled = false

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                if (!firstCommit.isCompleted) firstCommit.complete(Unit)
            }
            override fun onPageFinished(view: WebView, url: String?) {
                if (!pageFinished.isCompleted) pageFinished.complete(Unit)
            }
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if ((config.blockImages || config.blockMedia || config.blockFonts) && BLOCK.matcher(url).find()) {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
                return null
            }
        }

        // Offscreen layout: CSS viewport == these px (nativeTap converts via dpr from the executor).
        wv.measure(
            android.view.View.MeasureSpec.makeMeasureSpec(config.widthPx, android.view.View.MeasureSpec.EXACTLY),
            android.view.View.MeasureSpec.makeMeasureSpec(config.heightPx, android.view.View.MeasureSpec.EXACTLY)
        )
        wv.layout(0, 0, config.widthPx, config.heightPx)

        return Ctx(wv, pageFinished, firstCommit)
    }

    fun destroy(ctx: Ctx?) {
        try {
            ctx?.webView?.stopLoading()
            ctx?.webView?.destroy()
        } catch (_: Throwable) {}
    }
}
