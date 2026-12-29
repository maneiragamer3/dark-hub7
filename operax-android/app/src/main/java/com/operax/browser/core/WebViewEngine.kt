package com.operax.browser.core

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Message
import android.view.View
import android.net.http.SslError
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.operax.browser.integration.MediaIntegrationManager
import com.operax.browser.integration.OPeRaXMediaJsBridge
import com.operax.browser.permissions.PermissionManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream

sealed class WebJsDialogRequest {
    abstract val originUrl: String
    abstract val message: String

    data class Alert(
        override val originUrl: String,
        override val message: String,
        val result: JsResult
    ) : WebJsDialogRequest()

    data class Confirm(
        override val originUrl: String,
        override val message: String,
        val result: JsResult
    ) : WebJsDialogRequest()

    data class Prompt(
        override val originUrl: String,
        override val message: String,
        val defaultValue: String,
        val result: JsPromptResult
    ) : WebJsDialogRequest()
}

/**
 * Configures Android System WebView with full Chrome Mobile compatibility
 * (clean Chrome UA, 3rd-party cookies, multi-window OAuth/popups, intent:// deep links,
 * SPA history tracking, JS dialogs, fullscreen video, hardware acceleration,
 * and zero-latency cached DARK HUB Virtual Camera delivery).
 */
object WebViewEngine {
    @Volatile
    private var swMediaIntegration: MediaIntegrationManager? = null

    @Volatile
    private var swHookInstalled = false

    private fun ensureServiceWorkerInterception(mediaIntegration: MediaIntegrationManager) {
        swMediaIntegration = mediaIntegration
        if (swHookInstalled) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)
        ) {
            runCatching {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(
                    object : ServiceWorkerClientCompat() {
                        override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                            val activeMedia = swMediaIntegration ?: return null
                            return handleVirtualCamIntercept(request, activeMedia)
                        }
                    }
                )
                swHookInstalled = true
            }
        }
    }

    private fun handleVirtualCamIntercept(
        request: WebResourceRequest?,
        mediaIntegration: MediaIntegrationManager
    ): WebResourceResponse? {
        val path = request?.url?.path.orEmpty()
        if (!path.endsWith(VirtualCameraShim.STREAM_PATH_SUFFIX)) {
            return null
        }

        if (request?.method.equals("OPTIONS", ignoreCase = true)) {
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                204,
                "No Content",
                mapOf(
                    "Access-Control-Allow-Origin" to "*",
                    "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS",
                    "Access-Control-Allow-Headers" to "Range, Content-Type"
                ),
                ByteArrayInputStream(ByteArray(0))
            )
        }

        val isHead = request?.method.equals("HEAD", ignoreCase = true)
        val rangeHeader = request?.requestHeaders?.entries
            ?.firstOrNull { it.key.equals("Range", ignoreCase = true) }
            ?.value
        val requestedSourceId = runCatching { request?.url?.getQueryParameter("src") }.getOrNull()

        val localSlice = mediaIntegration.openCachedVirtualCamStream(rangeHeader, requestedSourceId)
        if (localSlice != null) {
            val headers = mutableMapOf(
                "Access-Control-Allow-Origin" to "*",
                "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges",
                "Accept-Ranges" to "bytes",
                "Cache-Control" to "no-store",
                "Content-Length" to (localSlice.rangeEnd - localSlice.rangeStart + 1L).toString()
            )
            if (localSlice.statusCode == 206) {
                headers["Content-Range"] =
                    "bytes ${localSlice.rangeStart}-${localSlice.rangeEnd}/${localSlice.totalLength}"
            }
            val bodyStream = if (isHead) {
                runCatching { localSlice.stream.close() }
                ByteArrayInputStream(ByteArray(0))
            } else {
                localSlice.stream
            }
            return WebResourceResponse(
                localSlice.mimeType,
                null,
                localSlice.statusCode,
                if (localSlice.statusCode == 206) "Partial Content" else "OK",
                headers,
                bodyStream
            )
        }

        val okResp = mediaIntegration.executeVirtualCamStreamRequest(rangeHeader, requestedSourceId)
        if (okResp == null || !okResp.isSuccessful || okResp.body == null) {
            okResp?.close()
            return WebResourceResponse(
                "text/plain",
                "UTF-8",
                404,
                "Not Found",
                mapOf("Access-Control-Allow-Origin" to "*"),
                ByteArrayInputStream(ByteArray(0))
            )
        }

        val rawType = okResp.header("Content-Type") ?: "video/mp4"
        val cleanMime = rawType.substringBefore(";").trim().ifBlank { "video/mp4" }
        val headers = mutableMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Expose-Headers" to "Content-Range, Content-Length, Accept-Ranges",
            "Accept-Ranges" to (okResp.header("Accept-Ranges") ?: "bytes"),
            "Cache-Control" to "no-store"
        )
        okResp.header("Content-Range")?.let { headers["Content-Range"] = it }
        okResp.header("Content-Length")?.let { headers["Content-Length"] = it }

        val statusCode = okResp.code
        val reason = if (statusCode == 206) "Partial Content" else "OK"
        val bodyStream = if (isHead) {
            okResp.close()
            ByteArrayInputStream(ByteArray(0))
        } else {
            okResp.body!!.byteStream()
        }
        return WebResourceResponse(
            cleanMime,
            null,
            statusCode,
            reason,
            headers,
            bodyStream
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(
        webView: WebView,
        isPrivate: Boolean,
        isDarkTheme: Boolean,
        isDesktopMode: Boolean = false,
        permissionManager: PermissionManager,
        mediaIntegration: MediaIntegrationManager,
        scope: CoroutineScope,
        onNavigationUpdate: (url: String, title: String?, canGoBack: Boolean, canGoForward: Boolean) -> Unit,
        onProgressUpdate: (Int) -> Unit,
        onDownloadRequested: (url: String, mimeType: String, contentDisposition: String?) -> Unit,
        onRuntimePermissionNeeded: (resources: Array<String>, pendingRequest: PermissionRequest) -> Unit,
        onFileChooserRequested: (callback: ValueCallback<Array<Uri>>, acceptTypes: Array<String>) -> Unit,
        onCreateWindowRequested: (resultMsg: Message) -> Boolean = { false },
        onCloseWindowRequested: (closedView: WebView) -> Unit = {},
        onJsDialogRequested: (WebJsDialogRequest) -> Unit = { req ->
            when (req) {
                is WebJsDialogRequest.Alert -> req.result.confirm()
                is WebJsDialogRequest.Confirm -> req.result.confirm()
                is WebJsDialogRequest.Prompt -> req.result.cancel()
            }
        },
        onEnterFullscreen: (view: View, callback: WebChromeClient.CustomViewCallback) -> Unit = { _, cb ->
            cb.onCustomViewHidden()
        },
        onExitFullscreen: () -> Unit = {},
        onGeolocationPermissionRequested: (origin: String, callback: GeolocationPermissions.Callback) -> Unit = { origin, cb ->
            cb.invoke(origin, true, true)
        },
        onGeolocationPermissionHidden: () -> Unit = {},
        onWebPermissionCanceled: (request: PermissionRequest) -> Unit = {},
        onMainFrameError: (message: String?) -> Unit = {},
        onDirectCameraPermissionRequested: (origin: String) -> Unit = {}
    ) {
        val settings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.setSupportMultipleWindows(true)
        settings.javaScriptCanOpenWindowsAutomatically = true
        settings.loadsImagesAutomatically = true
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        settings.cacheMode = if (isPrivate) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        settings.textZoom = 100
        settings.setGeolocationEnabled(true)
        settings.setNeedInitialFocus(true)

        applyUserAgent(webView, isDesktopMode)
        applyTheme(webView, isDarkTheme)

        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isScrollbarFadingEnabled = true

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        ensureServiceWorkerInterception(mediaIntegration)

        webView.addJavascriptInterface(
            OPeRaXMediaJsBridge(mediaIntegration, permissionManager, onDirectCameraPermissionRequested),
            "OPeRaXMediaBridge"
        )

        val docStartInjected = if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    VirtualCameraShim.DOCUMENT_START_SCRIPT,
                    setOf("*")
                )
                true
            }.getOrDefault(false)
        } else {
            false
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val rawUrl = uri.toString()
                val scheme = uri.scheme?.lowercase().orEmpty()

                if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "blob" || scheme == "data" || scheme == "javascript") {
                    return false
                }

                val ctx = view?.context ?: return true
                if (scheme == "intent") {
                    val intent = runCatching { Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME) }.getOrNull()
                    if (intent != null) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        val launched = runCatching {
                            ctx.startActivity(intent)
                            true
                        }.getOrDefault(false)
                        if (launched) return true

                        val fallbackUrl = intent.getStringExtra("browser_fallback_url")
                        if (!fallbackUrl.isNullOrBlank()) {
                            view.loadUrl(fallbackUrl)
                            return true
                        }
                        val dataStr = intent.dataString
                        if (!dataStr.isNullOrBlank() && (dataStr.startsWith("https://") || dataStr.startsWith("http://"))) {
                            view.loadUrl(dataStr)
                            return true
                        }
                    }
                    return true
                }

                runCatching {
                    val external = Intent(Intent.ACTION_VIEW, uri).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    ctx.startActivity(external)
                }
                return true
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                return handleVirtualCamIntercept(request, mediaIntegration)
                    ?: super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (view != null && url != null) {
                    if (!docStartInjected) {
                        view.evaluateJavascript(VirtualCameraShim.DOCUMENT_START_SCRIPT, null)
                    }
                    onMainFrameError(null)
                    onNavigationUpdate(url, view.title, view.canGoBack(), view.canGoForward())
                }
                if (!isPrivate) {
                    flushCookies()
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (view != null && url != null) {
                    onNavigationUpdate(url, view.title, view.canGoBack(), view.canGoForward())
                }
                if (!isPrivate) {
                    flushCookies()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                if (view != null && url != null) {
                    view.evaluateJavascript(VirtualCameraShim.DOCUMENT_START_SCRIPT, null)
                    onNavigationUpdate(url, view.title, view.canGoBack(), view.canGoForward())
                }
                if (!isPrivate) {
                    flushCookies()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    val desc = error?.description?.toString()?.takeIf { it.isNotBlank() }
                        ?: "Erro de conexão (${error?.errorCode ?: -1})"
                    onMainFrameError("Falha ao carregar página: $desc")
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                val status = errorResponse?.statusCode ?: return
                val reqUrl = request?.url?.toString().orEmpty()
                if (request?.isForMainFrame == true && status >= 400 && !reqUrl.endsWith("/favicon.ico", ignoreCase = true)) {
                    val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() } ?: ""
                    onMainFrameError("Servidor respondeu HTTP $status ${reason}".trim())
                }
            }

            override fun onReceivedSslError(
                view: WebView?,
                handler: SslErrorHandler?,
                error: SslError?
            ) {
                handler?.cancel()
                val errUrl = error?.url?.let { runCatching { Uri.parse(it).host }.getOrNull() } ?: "site"
                onMainFrameError("Erro de certificado SSL em $errUrl (conexão recusada por segurança).")
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                onMainFrameError("O motor da página foi interrompido. Toque em Recarregar para tentar novamente.")
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                onProgressUpdate(newProgress)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                super.onReceivedTitle(view, title)
                val curUrl = view?.url ?: return
                onNavigationUpdate(curUrl, title, view.canGoBack(), view.canGoForward())
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                if (resultMsg == null) return false
                return onCreateWindowRequested(resultMsg)
            }

            override fun onCloseWindow(window: WebView?) {
                if (window != null) {
                    onCloseWindowRequested(window)
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (result == null) return false
                onJsDialogRequested(
                    WebJsDialogRequest.Alert(
                        originUrl = url.orEmpty(),
                        message = message.orEmpty(),
                        result = result
                    )
                )
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (result == null) return false
                onJsDialogRequested(
                    WebJsDialogRequest.Confirm(
                        originUrl = url.orEmpty(),
                        message = message.orEmpty(),
                        result = result
                    )
                )
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (result == null) return false
                onJsDialogRequested(
                    WebJsDialogRequest.Prompt(
                        originUrl = url.orEmpty(),
                        message = message.orEmpty(),
                        defaultValue = defaultValue.orEmpty(),
                        result = result
                    )
                )
                return true
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                if (callback != null && !origin.isNullOrBlank()) {
                    onGeolocationPermissionRequested(origin, callback)
                }
            }

            override fun onGeolocationPermissionsHidePrompt() {
                onGeolocationPermissionHidden()
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (view != null && callback != null) {
                    onEnterFullscreen(view, callback)
                }
            }

            override fun onHideCustomView() {
                onExitFullscreen()
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val origin = PermissionManager.normalizeOrigin(request.origin?.toString() ?: "https://operax.local")
                val resources = request.resources ?: emptyArray()

                if (resources.isNotEmpty() && resources.all { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }) {
                    runCatching { request.grant(resources) }
                    return
                }

                scope.launch {
                    val evaluation = permissionManager.evaluateWebRequest(origin, resources)
                    val grantedList = evaluation.filterValues { it }.keys.toMutableSet()
                    if (resources.contains(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)) {
                        grantedList.add(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID)
                    }
                    val remaining = resources.filterNot { grantedList.contains(it) }.toTypedArray()
                    if (remaining.isEmpty() && grantedList.isNotEmpty()) {
                        runCatching { request.grant(grantedList.toTypedArray()) }
                    } else {
                        onRuntimePermissionNeeded(remaining.ifEmpty { resources }, request)
                    }
                }
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest?) {
                if (request != null) {
                    onWebPermissionCanceled(request)
                }
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                val acceptTypes = fileChooserParams?.acceptTypes ?: arrayOf("*/*")
                onFileChooserRequested(filePathCallback, acceptTypes)
                return true
            }
        }

        webView.setDownloadListener(DownloadListener { url, _, contentDisposition, mimetype, _ ->
            onDownloadRequested(url, mimetype ?: "application/octet-stream", contentDisposition)
        })
    }

    fun applyUserAgent(webView: WebView?, desktopMode: Boolean) {
        if (webView == null) return
        val settings = webView.settings
        val targetUa = if (desktopMode) {
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        } else {
            val baseUa = runCatching { WebSettings.getDefaultUserAgent(webView.context) }
                .getOrElse { settings.userAgentString }
            buildCleanChromeMobileUa(baseUa)
        }
        if (settings.userAgentString != targetUa) {
            settings.userAgentString = targetUa
        }
    }

    fun buildCleanChromeMobileUa(rawDefaultUa: String): String {
        return rawDefaultUa
            .replace("; wv)", ")")
            .replace("; wv;", ";")
            .replace(Regex(";\\s*wv\\b"), "")
            .replace("Version/4.0 ", "")
            .replace(Regex("\\s+OPeRaX/[0-9.]+"), "")
            .trim()
    }

    private val extensionMimeFallback = mapOf(
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "png" to "image/png",
        "webp" to "image/webp",
        "gif" to "image/gif",
        "bmp" to "image/bmp",
        "svg" to "image/svg+xml",
        "heic" to "image/heic",
        "pdf" to "application/pdf",
        "doc" to "application/msword",
        "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        "xls" to "application/vnd.ms-excel",
        "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        "csv" to "text/csv",
        "txt" to "text/plain",
        "zip" to "application/zip",
        "mp4" to "video/mp4",
        "webm" to "video/webm",
        "mov" to "video/quicktime",
        "mp3" to "audio/mpeg",
        "wav" to "audio/wav",
        "ogg" to "audio/ogg"
    )

    fun resolveFileChooserMimeType(acceptTypes: Array<String>): String {
        val resolved = mutableSetOf<String>()
        for (raw in acceptTypes) {
            for (part in raw.split(',')) {
                val token = part.trim().lowercase()
                if (token.isEmpty()) continue
                if (token == "*/*" || token == "*") return "*/*"
                if (token.contains('/')) {
                    val slashIdx = token.indexOf('/')
                    val major = token.substring(0, slashIdx).trim()
                    val minor = token.substring(slashIdx + 1).trim()
                    if (major.isNotEmpty() && minor.isNotEmpty()) {
                        resolved.add("$major/$minor")
                    }
                } else if (token.startsWith('.') && token.length > 1) {
                    val ext = token.removePrefix(".")
                    extensionMimeFallback[ext]?.let { resolved.add(it) } ?: return "*/*"
                }
            }
        }
        if (resolved.isEmpty()) return "*/*"
        if (resolved.size == 1) return resolved.first()
        val majors = resolved.map { it.substringBefore('/') }.toSet()
        return if (majors.size == 1) "${majors.first()}/*" else "*/*"
    }

    @Suppress("DEPRECATION")
    fun applyTheme(webView: WebView?, isDarkTheme: Boolean) {
        if (webView == null) return
        val settings = webView.settings
        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, isDarkTheme)
        } else if (WebViewFeature.isFeatureSupported(WebViewFeature.FORCE_DARK)) {
            WebSettingsCompat.setForceDark(
                settings,
                if (isDarkTheme) WebSettingsCompat.FORCE_DARK_ON else WebSettingsCompat.FORCE_DARK_OFF
            )
        }
    }

    fun flushCookies() {
        runCatching { CookieManager.getInstance().flush() }
    }

    fun clearBrowserData(webView: WebView?) {
        webView?.clearCache(true)
        webView?.clearHistory()
        CookieManager.getInstance().removeAllCookies(null)
        flushCookies()
    }

    fun getWebViewProviderVersion(webView: WebView): String {
        val pkg = WebViewCompat.getCurrentWebViewPackage(webView.context)
        return if (pkg != null) "${pkg.packageName} (${pkg.versionName})" else "Android System WebView"
    }

    fun extractOrigin(url: String): String {
        val uri = Uri.parse(url)
        return "${uri.scheme}://${uri.authority}"
    }
}
