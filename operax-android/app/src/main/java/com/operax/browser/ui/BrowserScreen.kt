package com.operax.browser.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Message
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.operax.browser.BuildConfig
import com.operax.browser.R
import com.operax.browser.camera.CameraEngine
import com.operax.browser.core.BrowserTab
import com.operax.browser.core.SearchEngine
import com.operax.browser.core.TabManager
import com.operax.browser.core.WebJsDialogRequest
import com.operax.browser.core.WebViewEngine
import com.operax.browser.diagnostics.BrowserDiagnostics
import com.operax.browser.integration.BridgeConnectionState
import com.operax.browser.integration.DarkBridgeClient
import com.operax.browser.integration.MediaIntegrationManager
import com.operax.browser.integration.MediaOutputPlayer
import com.operax.browser.lab.MediaApiTestSuite
import com.operax.browser.navigation.DownloadManagerHelper
import com.operax.browser.permissions.PermissionManager
import com.operax.browser.service.MediaProjectionService
import com.operax.browser.storage.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

private data class QuickShortcut(
    val title: String,
    val url: String
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun BrowserScreen(
    tabManager: TabManager,
    dao: OPeRaXDao,
    permissionManager: PermissionManager,
    cameraEngine: CameraEngine,
    mediaIntegration: MediaIntegrationManager,
    diagnostics: BrowserDiagnostics,
    defaultHubUrl: String,
    isDarkTheme: Boolean,
    onToggleTheme: (Boolean) -> Unit,
    externalUrlFlow: StateFlow<String?>? = null,
    onExternalUrlConsumed: () -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val tabs by tabManager.tabs.collectAsState()
    val activeTabId by tabManager.activeTabId.collectAsState()
    val activeTab = tabs.find { it.id == activeTabId } ?: tabs.first()

    val bridgeState by mediaIntegration.connectionState.collectAsState()
    val hubSources by mediaIntegration.sources.collectAsState()
    val activeHubSession by mediaIntegration.activeSession.collectAsState()
    val integrationError by mediaIntegration.integrationError.collectAsState()
    val bridgeClientId by mediaIntegration.clientId.collectAsState()
    val lastHeartbeatMs by mediaIntegration.lastHeartbeatEpochMs.collectAsState()
    val availableRelease by mediaIntegration.availableRelease.collectAsState()
    val virtualCamEnabled by mediaIntegration.virtualCameraEnabled.collectAsState()
    val forceVirtualCamPrimary by mediaIntegration.forceVirtualCameraPrimary.collectAsState()
    val hideNativeCameras by mediaIntegration.hideNativeCameras.collectAsState()
    val latestCredentials by mediaIntegration.latestCredentials.collectAsState()
    val projectionState by MediaProjectionService.serviceState.collectAsState()

    val bookmarks by dao.observeBookmarks().collectAsState(initial = emptyList())
    val history by dao.observeHistory().collectAsState(initial = emptyList())
    val downloads by dao.observeDownloads().collectAsState(initial = emptyList())
    val sitePermissions by permissionManager.observeSitePermissions().collectAsState(initial = emptyList())

    // Per-tab persistent WebView instances (Chrome Mobile architecture: preserves cookies, login, scroll & popups)
    val tabWebViews = remember { mutableStateMapOf<String, WebView>() }

    val clipboardManager = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val homeSearchRequester = remember { BringIntoViewRequester() }

    var addressInput by remember {
        mutableStateOf(TextFieldValue(if (activeTab.url == "operax://home") "" else activeTab.url))
    }
    var isAddressFocused by remember { mutableStateOf(false) }
    var copiedLinkFeedback by remember { mutableStateOf(false) }
    var homeSearchInput by remember { mutableStateOf("") }

    var showHubSheet by remember { mutableStateOf(false) }
    var showTabsSheet by remember { mutableStateOf(false) }
    var showMenuSheet by remember { mutableStateOf(false) }
    var showPermissionsSheet by remember { mutableStateOf(false) }
    var tabSwitcherPrivateFilter by remember { mutableStateOf(false) }

    val pendingWebPermQueue = remember { mutableStateListOf<Pair<Array<String>, PermissionRequest>>() }
    val pendingGeoPermQueue = remember { mutableStateListOf<Pair<String, GeolocationPermissions.Callback>>() }
    val pendingDirectCameraPermQueue = remember { mutableStateListOf<String>() }
    var geoPendingRemember by remember { mutableStateOf(true) }
    var awaitingOsLocationLauncher by remember { mutableStateOf(false) }
    var awaitingOsCameraLauncher by remember { mutableStateOf(false) }
    var geoPermissionBlockedInOs by remember { mutableStateOf(false) }
    var cameraPermissionBlockedInOs by remember { mutableStateOf(false) }
    var showLocationServicesHint by remember { mutableStateOf(false) }
    var permRefreshTick by remember { mutableIntStateOf(0) }
    val tabLoadErrors = remember { mutableStateMapOf<String, String>() }
    var pendingFileCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingJsDialog by remember { mutableStateOf<WebJsDialogRequest?>(null) }
    var jsPromptInput by remember { mutableStateOf("") }
    var customFullscreenView by remember { mutableStateOf<Pair<View, WebChromeClient.CustomViewCallback>?>(null) }
    val tabHostContainer = remember { mutableStateOf<FrameLayout?>(null) }

    var hubUrlInput by remember { mutableStateOf(defaultHubUrl) }
    var hubTokenInput by remember { mutableStateOf("") }
    var pairingBusy by remember { mutableStateOf(false) }
    var healthCheckBusy by remember { mutableStateOf(false) }
    var healthCheckOk by remember { mutableStateOf<String?>(null) }
    var updateCheckBusy by remember { mutableStateOf(false) }
    var updateStatusText by remember { mutableStateOf<String?>(null) }
    var cameraPreviewActive by remember { mutableStateOf(false) }

    var selectedTxSourceId by remember { mutableStateOf("") }
    var selectedTxProtocol by remember { mutableStateOf("HTTP_STREAM") }
    var selectedTxResolution by remember { mutableStateOf("ORIGINAL") }
    var selectedTxFps by remember { mutableStateOf(30) }
    var txLoopEnabled by remember { mutableStateOf(true) }
    var showAdvancedTxConfig by remember { mutableStateOf(false) }
    var showAdvancedHubCamConfig by remember { mutableStateOf(false) }

    val browserPrefs = remember(context) {
        context.getSharedPreferences("operax_browser_prefs", Context.MODE_PRIVATE)
    }
    var defaultSearchEngine by remember {
        mutableStateOf(
            SearchEngine.fromStored(browserPrefs.getString("default_search_engine", SearchEngine.GOOGLE.name))
        )
    }

    val colors = MaterialTheme.colorScheme
    val isHubConnected = bridgeState == BridgeConnectionState.CONNECTED
    val isNativeComposePage = activeTab.url == "operax://home" || activeTab.url == "operax://about"
    val activeWebView = tabWebViews[activeTab.id]

    val defaultShortcuts = remember {
        listOf(
            QuickShortcut("Compatibility Lab", "operax://lab"),
            QuickShortcut("API v1 Docs", "/api/v1/docs"),
            QuickShortcut("Permissões", "operax://permissions"),
            QuickShortcut("Segurança APK", "operax://about")
        )
    }

    fun notifyWebViewsCameraPermission(origin: String, state: String) {
        val normOrigin = PermissionManager.normalizeOrigin(origin)
        val qOrigin = org.json.JSONObject.quote(normOrigin)
        val qState = org.json.JSONObject.quote(state)
        tabWebViews.values.forEach { wv ->
            wv.post {
                wv.evaluateJavascript(
                    "window.__operaxNotifyCameraPermission && window.__operaxNotifyCameraPermission($qOrigin, $qState);",
                    null
                )
            }
        }
    }

    val runtimePermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        awaitingOsCameraLauncher = false
        permRefreshTick++
        val camGranted = grants[Manifest.permission.CAMERA] == true ||
            permissionManager.hasAndroidPermission(Manifest.permission.CAMERA)
        val pending = pendingWebPermQueue.firstOrNull()
        if (pending != null) {
            pendingWebPermQueue.removeAt(0)
            val origin = PermissionManager.normalizeOrigin(pending.second.origin?.toString().orEmpty())
            val fullResources = pending.second.resources ?: pending.first
            val requestedCam = fullResources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
            scope.launch {
                val allowedResources = fullResources.filter { res ->
                    when (res) {
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE -> camGranted
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                            grants[Manifest.permission.RECORD_AUDIO] == true ||
                                permissionManager.hasAndroidPermission(Manifest.permission.RECORD_AUDIO)
                        PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> true
                        else -> true
                    }
                }.toTypedArray()

                if (allowedResources.isNotEmpty()) {
                    allowedResources.forEach { res ->
                        permissionManager.setSitePermission(origin, res, true)
                    }
                    runCatching { pending.second.grant(allowedResources) }
                } else {
                    runCatching { pending.second.deny() }
                }
                if (requestedCam) {
                    if (camGranted) {
                        cameraPermissionBlockedInOs = false
                        pendingDirectCameraPermQueue.removeAll { it == origin }
                        notifyWebViewsCameraPermission(origin, "granted")
                    } else {
                        cameraPermissionBlockedInOs = true
                        pendingDirectCameraPermQueue.removeAll { it == origin }
                        notifyWebViewsCameraPermission(origin, "denied")
                    }
                }
            }
        } else if (pendingDirectCameraPermQueue.isNotEmpty()) {
            val directOrigins = pendingDirectCameraPermQueue.toList()
            pendingDirectCameraPermQueue.clear()
            scope.launch {
                if (camGranted) {
                    cameraPermissionBlockedInOs = false
                    directOrigins.forEach { orig ->
                        permissionManager.setSitePermission(orig, PermissionRequest.RESOURCE_VIDEO_CAPTURE, true)
                        notifyWebViewsCameraPermission(orig, "granted")
                    }
                } else {
                    cameraPermissionBlockedInOs = true
                    directOrigins.forEach { orig ->
                        notifyWebViewsCameraPermission(orig, "denied")
                    }
                }
            }
        }
    }

    val locationPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        awaitingOsLocationLauncher = false
        permRefreshTick++
        val ok = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            permissionManager.hasLocationPermission()
        val rememberDecision = geoPendingRemember
        val snapshot = pendingGeoPermQueue.toList()
        if (ok) {
            geoPermissionBlockedInOs = false
            val origins = snapshot.map { PermissionManager.normalizeOrigin(it.first) }.distinct()
            pendingGeoPermQueue.clear()
            snapshot.forEach { (origin, cb) ->
                runCatching { cb.invoke(origin, true, rememberDecision) }
            }
            if (rememberDecision) {
                scope.launch {
                    origins.forEach { normOrigin ->
                        permissionManager.setSitePermission(
                            normOrigin,
                            PermissionManager.GEOLOCATION_PERMISSION,
                            true
                        )
                    }
                }
            }
            if (!permissionManager.isSystemLocationEnabled()) {
                showLocationServicesHint = true
            }
        } else if (snapshot.isNotEmpty()) {
            pendingGeoPermQueue.clear()
            snapshot.forEach { (origin, cb) ->
                runCatching { cb.invoke(origin, false, false) }
            }
            geoPermissionBlockedInOs = true
        }
    }

    val fileChooserLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        pendingFileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        pendingFileCallback = null
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val parts = activeHubSession?.resolution?.split("x")
            val w = parts?.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 } ?: 720
            val h = parts?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1280
            MediaProjectionService.startWithMediaProjection(
                context = context,
                resultCode = result.resultCode,
                data = result.data!!,
                sourceName = activeHubSession?.sourceName ?: "DARK HUB Mobile",
                width = w,
                height = h,
                fps = (activeHubSession?.fps ?: 30).coerceIn(24, 30)
            )
        }
    }

    fun closeTabAndWebView(tabId: String) {
        tabLoadErrors.remove(tabId)
        tabWebViews.remove(tabId)?.let { wv ->
            runCatching {
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.stopLoading()
                wv.destroy()
            }
        }
        tabManager.closeTab(tabId)
    }

    fun getOrCreateWebViewForTab(tab: BrowserTab, ctx: Context): WebView {
        tabWebViews[tab.id]?.let { return it }
        val wv = WebView(ctx)
        var lastRecordedHistoryUrl: String? = null
        WebViewEngine.configure(
            webView = wv,
            isPrivate = tab.isPrivate,
            isDarkTheme = isDarkTheme,
            isDesktopMode = tab.isDesktopMode,
            permissionManager = permissionManager,
            mediaIntegration = mediaIntegration,
            scope = scope,
            onNavigationUpdate = { url, title, canBack, canFwd ->
                if (!url.startsWith("data:") && url != "https://operax.local/" && url != "about:blank") {
                    val resolvedTitle = title?.takeIf { t -> t.isNotBlank() } ?: url
                    val current = tabManager.tabs.value.find { it.id == tab.id }
                    if (current == null ||
                        current.url != url ||
                        current.title != resolvedTitle ||
                        current.canGoBack != canBack ||
                        current.canGoForward != canFwd
                    ) {
                        tabManager.updateTab(tab.id) {
                            it.copy(
                                url = url,
                                title = resolvedTitle,
                                canGoBack = canBack,
                                canGoForward = canFwd
                            )
                        }
                    }
                    if (!tab.isPrivate && lastRecordedHistoryUrl != url) {
                        lastRecordedHistoryUrl = url
                        scope.launch {
                            dao.insertHistory(
                                HistoryEntity(
                                    id = "${System.currentTimeMillis()}_${tab.id.take(4)}",
                                    title = resolvedTitle,
                                    url = url,
                                    visitedAt = System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
            },
            onProgressUpdate = { prog ->
                tabManager.updateTab(tab.id) { it.copy(progress = prog) }
            },
            onDownloadRequested = { dlUrl, mime, contentDisp ->
                val ua = runCatching { wv.settings.userAgentString }.getOrNull()
                val id = runCatching {
                    DownloadManagerHelper.enqueueDownload(ctx, dlUrl, mime, contentDisp, ua)
                }.getOrDefault(-1L)
                scope.launch {
                    dao.insertDownload(
                        DownloadEntity(
                            id = "${System.currentTimeMillis()}_$id",
                            filename = dlUrl.substringAfterLast('/').ifBlank { "download" },
                            url = dlUrl,
                            mimeType = mime,
                            sizeBytes = 0L,
                            status = if (id >= 0) "ENQUEUED" else "FAILED",
                            createdAt = System.currentTimeMillis()
                        )
                    )
                }
            },
            onRuntimePermissionNeeded = { resources, req ->
                if (pendingWebPermQueue.none { it.second === req }) {
                    pendingWebPermQueue.add(resources to req)
                }
            },
            onFileChooserRequested = { callback, acceptTypes ->
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = callback
                val mime = WebViewEngine.resolveFileChooserMimeType(acceptTypes)
                runCatching {
                    fileChooserLauncher.launch(mime)
                }.onFailure {
                    pendingFileCallback?.onReceiveValue(null)
                    pendingFileCallback = null
                }
            },
            onCreateWindowRequested = { resultMsg ->
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return@configure false
                val popupTab = tabManager.createTab(url = "about:blank", isPrivate = tab.isPrivate)
                val popupWv = getOrCreateWebViewForTab(popupTab, ctx)
                tabHostContainer.value?.let { host ->
                    if (popupWv.parent !== host) {
                        (popupWv.parent as? ViewGroup)?.removeView(popupWv)
                        host.addView(
                            popupWv,
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                        )
                    }
                }
                transport.webView = popupWv
                resultMsg.sendToTarget()
                true
            },
            onCloseWindowRequested = { closedWv ->
                val targetId = tabWebViews.entries.firstOrNull { it.value === closedWv }?.key
                if (targetId != null) {
                    closeTabAndWebView(targetId)
                }
            },
            onJsDialogRequested = { req ->
                pendingJsDialog?.let { prev ->
                    runCatching {
                        when (prev) {
                            is WebJsDialogRequest.Alert -> prev.result.confirm()
                            is WebJsDialogRequest.Confirm -> prev.result.cancel()
                            is WebJsDialogRequest.Prompt -> prev.result.cancel()
                        }
                    }
                }
                if (req is WebJsDialogRequest.Prompt) {
                    jsPromptInput = req.defaultValue
                }
                pendingJsDialog = req
            },
            onEnterFullscreen = { view, cb ->
                customFullscreenView = view to cb
            },
            onExitFullscreen = {
                customFullscreenView = null
            },
            onGeolocationPermissionRequested = { origin, cb ->
                val normOrigin = PermissionManager.normalizeOrigin(origin)
                scope.launch {
                    val savedDecision = permissionManager.getSitePermissionDecision(
                        normOrigin,
                        PermissionManager.GEOLOCATION_PERMISSION
                    )
                    val hasLoc = permissionManager.hasLocationPermission()
                    if (savedDecision == true && hasLoc) {
                        runCatching { cb.invoke(origin, true, true) }
                        if (!permissionManager.isSystemLocationEnabled()) {
                            showLocationServicesHint = true
                        }
                    } else if (savedDecision == false) {
                        runCatching { cb.invoke(origin, false, false) }
                    } else {
                        if (pendingGeoPermQueue.none { it.second === cb }) {
                            pendingGeoPermQueue.add(origin to cb)
                        }
                    }
                }
            },
            onGeolocationPermissionHidden = {
                if (!awaitingOsLocationLauncher && pendingGeoPermQueue.isNotEmpty()) {
                    pendingGeoPermQueue.removeAt(0)
                }
            },
            onWebPermissionCanceled = { canceledReq ->
                pendingWebPermQueue.removeAll { it.second === canceledReq }
            },
            onMainFrameError = { msg ->
                if (msg == null) {
                    tabLoadErrors.remove(tab.id)
                } else {
                    tabLoadErrors[tab.id] = msg
                }
            },
            onDirectCameraPermissionRequested = { rawOrigin ->
                wv.post {
                    val normOrigin = PermissionManager.normalizeOrigin(rawOrigin)
                    when (permissionManager.getCameraPermissionState(normOrigin)) {
                        "granted" -> {
                            notifyWebViewsCameraPermission(normOrigin, "granted")
                        }
                        "denied" -> {
                            notifyWebViewsCameraPermission(normOrigin, "denied")
                        }
                        else -> {
                            val alreadyInWebQueue = pendingWebPermQueue.any { (res, req) ->
                                res.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE) &&
                                    PermissionManager.normalizeOrigin(req.origin?.toString().orEmpty()) == normOrigin
                            }
                            if (!alreadyInWebQueue && !awaitingOsCameraLauncher && !pendingDirectCameraPermQueue.contains(normOrigin)) {
                                pendingDirectCameraPermQueue.add(normOrigin)
                            }
                        }
                    }
                }
            }
        )
        tabWebViews[tab.id] = wv
        return wv
    }

    DisposableEffect(Unit) {
        onDispose {
            tabWebViews.values.forEach { wv ->
                runCatching {
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.stopLoading()
                    wv.destroy()
                }
            }
            tabWebViews.clear()
        }
    }

    LaunchedEffect(Unit) {
        permissionManager.preloadSitePermissions()
        val saved = dao.getBridgeConfig()
        val initialHubUrl = if (saved != null) {
            hubUrlInput = saved.hubBaseUrl
            hubTokenInput = saved.pairingToken
            if (saved.autoReconnect && saved.pairingToken.isNotBlank()) {
                mediaIntegration.connectToHub(saved.hubBaseUrl, saved.pairingToken)
            }
            saved.hubBaseUrl
        } else {
            defaultHubUrl
        }
        mediaIntegration.checkForAppUpdate(initialHubUrl, BuildConfig.VERSION_CODE)
    }

    val fallbackUrlFlow = remember { kotlinx.coroutines.flow.MutableStateFlow<String?>(null) }
    val incomingExternalUrl by (externalUrlFlow ?: fallbackUrlFlow).collectAsState()
    LaunchedEffect(incomingExternalUrl) {
        val url = incomingExternalUrl?.trim()
        if (!url.isNullOrBlank()) {
            tabManager.createTab(url = url, isPrivate = false)
            onExternalUrlConsumed()
        }
    }

    LaunchedEffect(latestCredentials) {
        val creds = latestCredentials ?: return@LaunchedEffect
        hubUrlInput = creds.first
        hubTokenInput = creds.second
        dao.saveBridgeConfig(
            BridgeConfigEntity(
                hubBaseUrl = creds.first,
                pairingToken = creds.second,
                autoReconnect = true
            )
        )
    }

    LaunchedEffect(showHubSheet, showMenuSheet) {
        if ((showHubSheet || showMenuSheet) && isHubConnected) {
            mediaIntegration.requestSync()
        }
    }

    LaunchedEffect(hubSources) {
        if (selectedTxSourceId.isBlank() && hubSources.isNotEmpty()) {
            selectedTxSourceId = hubSources.first().id
        } else if (selectedTxSourceId.isNotBlank() && hubSources.none { it.id == selectedTxSourceId }) {
            selectedTxSourceId = hubSources.firstOrNull()?.id.orEmpty()
        }
    }

    LaunchedEffect(activeTab.id, activeTab.url, isAddressFocused) {
        if (!isAddressFocused) {
            val targetText = if (activeTab.url == "operax://home") "" else activeTab.url
            if (addressInput.text != targetText) {
                addressInput = TextFieldValue(targetText)
            }
        }
    }

    LaunchedEffect(isAddressFocused) {
        if (isAddressFocused && addressInput.text.isNotEmpty()) {
            delay(50)
            addressInput = addressInput.copy(selection = TextRange(0, addressInput.text.length))
        }
    }

    LaunchedEffect(copiedLinkFeedback) {
        if (copiedLinkFeedback) {
            delay(1800)
            copiedLinkFeedback = false
        }
    }

    LaunchedEffect(isDarkTheme, activeTab.id, activeTab.isDesktopMode) {
        tabWebViews[activeTab.id]?.let { wv ->
            WebViewEngine.applyTheme(wv, isDarkTheme)
            WebViewEngine.applyUserAgent(wv, activeTab.isDesktopMode)
        }
    }

    LaunchedEffect(Unit) {
        mediaIntegration.studioConfigUpdates.collect { studioJson ->
            val quoted = org.json.JSONObject.quote(studioJson)
            tabWebViews.values.forEach { wv ->
                wv.evaluateJavascript(
                    "window.__operaxOnStudioConfig && window.__operaxOnStudioConfig($quoted);",
                    null
                )
            }
        }
    }

    LaunchedEffect(activeHubSession, virtualCamEnabled, forceVirtualCamPrimary, hideNativeCameras, activeTab.id) {
        if (virtualCamEnabled && (forceVirtualCamPrimary || activeHubSession != null)) {
            val parts = activeHubSession?.resolution?.split("x")
            val w = parts?.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 } ?: 720
            val h = parts?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1280
            MediaProjectionService.startDarkHubInjection(
                context = context,
                sourceName = activeHubSession?.sourceName ?: "DARK HUB Mobile",
                width = w,
                height = h,
                fps = (activeHubSession?.fps ?: 30).coerceIn(24, 30)
            )
        } else {
            MediaProjectionService.stop(context)
        }
        tabWebViews.values.forEach { wv ->
            wv.evaluateJavascript(
                "window.__operaxNotifyDeviceChange && window.__operaxNotifyDeviceChange();",
                null
            )
        }
    }

    fun navigateBrowserUrl(rawInput: String) {
        val trimmed = rawInput.trim()
        val hubBase = hubUrlInput.trim().trimEnd('/')
        val resolved = if (trimmed.startsWith("/")) "$hubBase$trimmed" else trimmed

        when {
            resolved.isBlank() || resolved == "operax://home" -> {
                tabManager.updateTab(activeTab.id) {
                    it.copy(
                        url = "operax://home",
                        title = if (it.isPrivate) "Aba Anônima" else "OPeRaX Home",
                        progress = 0
                    )
                }
            }
            resolved == "operax://about" -> {
                tabManager.updateTab(activeTab.id) {
                    it.copy(url = "operax://about", title = "Segurança APK", progress = 0)
                }
            }
            resolved == "operax://permissions" -> {
                showPermissionsSheet = true
            }
            resolved == "operax://lab" -> {
                tabManager.updateTab(activeTab.id) {
                    it.copy(url = "operax://lab", title = "Compatibility Lab", progress = 0)
                }
                tabWebViews[activeTab.id]?.loadDataWithBaseURL(
                    "https://operax.local/",
                    MediaApiTestSuite.buildCompatibilityLabHtml(),
                    "text/html",
                    "utf-8",
                    null
                )
            }
            else -> {
                val normalized = TabManager.normalizeUrl(resolved, defaultSearchEngine)
                tabManager.updateTab(activeTab.id) {
                    it.copy(url = normalized, title = normalized)
                }
                tabWebViews[activeTab.id]?.loadUrl(normalized)
            }
        }
    }

    BackHandler {
        when {
            customFullscreenView != null -> {
                customFullscreenView?.second?.onCustomViewHidden()
                customFullscreenView = null
            }
            showMenuSheet -> showMenuSheet = false
            showHubSheet -> showHubSheet = false
            showTabsSheet -> showTabsSheet = false
            showPermissionsSheet -> {
                cameraEngine.stopPreview()
                cameraPreviewActive = false
                showPermissionsSheet = false
            }
            !isNativeComposePage && activeWebView?.canGoBack() == true -> {
                activeWebView.goBack()
            }
            !isNativeComposePage -> {
                navigateBrowserUrl("operax://home")
            }
        }
    }

    suspend fun pairAndSaveHub() {
        if (pairingBusy) return
        pairingBusy = true
        healthCheckOk = null
        try {
            val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
            hubUrlInput = cleanUrl
            val res = mediaIntegration.pairAndConnect(cleanUrl, "OPeRaX Android")
            res.onSuccess { token ->
                hubTokenInput = token
                dao.saveBridgeConfig(
                    BridgeConfigEntity(
                        hubBaseUrl = cleanUrl,
                        pairingToken = token,
                        autoReconnect = true
                    )
                )
            }
        } finally {
            pairingBusy = false
        }
    }

    fun startNetworkApkUpdate(apkUrl: String, versionName: String) {
        val clean = apkUrl.trim()
        if (!clean.startsWith("https://") && !clean.startsWith("http://")) {
            updateStatusText = "URL da atualização inválida."
            return
        }
        val enqueuedId = runCatching {
            DownloadManagerHelper.enqueueDownload(
                context = context,
                url = clean,
                mimeType = "application/vnd.android.package-archive"
            )
        }.getOrElse { -1L }
        if (enqueuedId >= 0) {
            updateStatusText = "Download da v$versionName iniciado nas notificações do Android."
            scope.launch {
                dao.insertDownload(
                    DownloadEntity(
                        id = "${System.currentTimeMillis()}_$enqueuedId",
                        filename = "operax-v$versionName.apk",
                        url = clean,
                        mimeType = "application/vnd.android.package-archive",
                        sizeBytes = 0L,
                        status = "ENQUEUED",
                        createdAt = System.currentTimeMillis()
                    )
                )
            }
        } else {
            runCatching {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(clean)))
                updateStatusText = "Abrindo link de download da v$versionName..."
            }.onFailure {
                navigateBrowserUrl(clean)
            }
        }
    }

    fun requestCorePermissions() {
        val list = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        runtimePermLauncher.launch(list.toTypedArray())
    }

    fun openAppSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", context.packageName, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    fun openLocationSettings() {
        runCatching {
            val intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        }
    }

    // Exact Google Chrome Mobile Palette
    val chromeBarBg = if (activeTab.isPrivate) {
        Color(0xFF202124)
    } else if (isDarkTheme) {
        Color(0xFF202124)
    } else {
        Color(0xFFFFFFFF)
    }
    val chromeBarFg = if (activeTab.isPrivate || isDarkTheme) Color(0xFFE8EAED) else Color(0xFF202124)
    val chromeBarMuted = if (activeTab.isPrivate || isDarkTheme) Color(0xFF9AA0A6) else Color(0xFF5F6368)
    val omniboxBg = if (activeTab.isPrivate || isDarkTheme) {
        Color(0xFF303134)
    } else {
        Color(0xFFF1F3F4)
    }

    val bridgeDotColor = when {
        isHubConnected && activeHubSession != null -> Color(0xFF8B5CF6)
        isHubConnected -> Color(0xFF10B981)
        bridgeState == BridgeConnectionState.CONNECTING ||
            bridgeState == BridgeConnectionState.AUTHENTICATING -> Color(0xFFF59E0B)
        else -> Color(0xFFEF4444)
    }

    Scaffold(
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        containerColor = colors.background,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(chromeBarBg)
                    .statusBarsPadding()
                    .displayCutoutPadding()
            ) {
                // Google Chrome Mobile Top Omnibox Bar (compact & safe inside status bar/notch)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .background(chromeBarBg)
                        .padding(horizontal = 4.dp)
                ) {
                    IconButton(
                        onClick = {
                            focusManager.clearFocus()
                            navigateBrowserUrl("operax://home")
                        },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = if (activeTab.isPrivate) Icons.Default.VisibilityOff else Icons.Default.Home,
                            contentDescription = "Início",
                            modifier = Modifier.size(19.dp),
                            tint = chromeBarFg
                        )
                    }

                    // Pill-shaped Chrome Omnibox with auto-select-all & 1-tap Copy Link
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f)
                            .height(38.dp)
                            .clip(RoundedCornerShape(22.dp))
                            .background(omniboxBg)
                            .then(
                                if (isAddressFocused) {
                                    Modifier.border(1.2.dp, colors.primary.copy(alpha = 0.7f), RoundedCornerShape(22.dp))
                                } else {
                                    Modifier
                                }
                            )
                            .padding(horizontal = 10.dp)
                    ) {
                        Icon(
                            imageVector = when {
                                activeTab.url == "operax://home" -> Icons.Default.Search
                                activeTab.url.startsWith("https://") -> Icons.Default.Lock
                                else -> Icons.Default.Language
                            },
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = if (activeTab.url.startsWith("https://")) Color(0xFF34A853) else chromeBarMuted
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (addressInput.text.isEmpty()) {
                                Text(
                                    text = if (activeTab.isPrivate) "Pesquisa anônima (${defaultSearchEngine.label}) ou URL" else "Pesquisar no ${defaultSearchEngine.label} ou digitar URL",
                                    fontSize = 14.sp,
                                    color = chromeBarMuted,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = addressInput,
                                onValueChange = { addressInput = it },
                                singleLine = true,
                                textStyle = TextStyle(
                                    color = chromeBarFg,
                                    fontSize = 14.sp
                                ),
                                cursorBrush = SolidColor(colors.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                                keyboardActions = KeyboardActions(
                                    onGo = {
                                        focusManager.clearFocus()
                                        navigateBrowserUrl(addressInput.text)
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { focusState ->
                                        isAddressFocused = focusState.isFocused
                                    }
                            )
                        }

                        if (addressInput.text.isNotEmpty() && (isAddressFocused || !isNativeComposePage)) {
                            IconButton(
                                onClick = {
                                    val toCopy = addressInput.text.ifBlank { activeTab.url }
                                    clipboardManager.setText(AnnotatedString(toCopy))
                                    copiedLinkFeedback = true
                                    addressInput = addressInput.copy(
                                        selection = TextRange(0, addressInput.text.length)
                                    )
                                },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = if (copiedLinkFeedback) Icons.Default.Check else Icons.Default.ContentCopy,
                                    contentDescription = "Copiar link",
                                    modifier = Modifier.size(15.dp),
                                    tint = if (copiedLinkFeedback) Color(0xFF34A853) else chromeBarMuted
                                )
                            }
                        }

                        if (isAddressFocused && addressInput.text.isNotEmpty()) {
                            IconButton(
                                onClick = { addressInput = TextFieldValue("") },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Close,
                                    contentDescription = "Limpar texto",
                                    modifier = Modifier.size(16.dp),
                                    tint = chromeBarMuted
                                )
                            }
                        } else if (!isNativeComposePage) {
                            IconButton(
                                onClick = {
                                    if (activeTab.progress in 1..99) {
                                        activeWebView?.stopLoading()
                                    } else {
                                        activeWebView?.reload() ?: navigateBrowserUrl(addressInput.text)
                                    }
                                },
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = if (activeTab.progress in 1..99) Icons.Default.Close else Icons.Default.Refresh,
                                    contentDescription = if (activeTab.progress in 1..99) "Parar" else "Atualizar",
                                    modifier = Modifier.size(16.dp),
                                    tint = chromeBarMuted
                                )
                            }
                        }
                    }

                    // DARK HUB + Virtual Cam Indicator Button
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .clickable { showHubSheet = true }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Hub,
                            contentDescription = "DARK HUB",
                            modifier = Modifier.size(19.dp),
                            tint = chromeBarFg
                        )
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(top = 5.dp, end = 5.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(bridgeDotColor)
                        )
                    }

                    // Chrome Mobile Tab Switcher Square [N]
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .padding(horizontal = 2.dp)
                            .size(22.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .border(
                                width = 1.6.dp,
                                color = if (activeTab.isPrivate) Color(0xFFA78BFA) else chromeBarFg,
                                shape = RoundedCornerShape(6.dp)
                            )
                            .clickable {
                                tabSwitcherPrivateFilter = activeTab.isPrivate
                                showTabsSheet = true
                            }
                    ) {
                        Text(
                            text = if (tabs.size > 99) ":D" else "${tabs.size}",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (activeTab.isPrivate) Color(0xFFA78BFA) else chromeBarFg
                        )
                    }

                    // Chrome 3-Dot Overflow Menu
                    IconButton(
                        onClick = { showMenuSheet = true },
                        modifier = Modifier.size(32.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "Mais opções",
                            modifier = Modifier.size(19.dp),
                            tint = chromeBarFg
                        )
                    }
                }

                // Thin Chrome Loading Progress Bar
                if (!isNativeComposePage && activeTab.progress in 1..99) {
                    LinearProgressIndicator(
                        progress = { activeTab.progress / 100f },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(2.dp),
                        color = Color(0xFF1A73E8),
                        trackColor = Color.Transparent
                    )
                } else {
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.5f), thickness = 0.5.dp)
                }

                if (copiedLinkFeedback) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF1E8E3E).copy(alpha = 0.14f))
                            .padding(horizontal = 14.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            Icons.Default.Check,
                            contentDescription = null,
                            tint = Color(0xFF34A853),
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "Link copiado para a área de transferência",
                            fontSize = 11.sp,
                            color = if (isDarkTheme) Color(0xFF81C995) else Color(0xFF137333),
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                if (showLocationServicesHint && !isNativeComposePage) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0x1AF59E0B))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.LocationOff,
                            contentDescription = null,
                            tint = Color(0xFFF59E0B),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "GPS do celular desligado. Sites como Daycoval exigem localização ativa.",
                            fontSize = 11.sp,
                            color = chromeBarFg,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { openLocationSettings() },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Ativar GPS", fontSize = 11.sp, color = Color(0xFFF59E0B))
                        }
                        IconButton(
                            onClick = { showLocationServicesHint = false },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Fechar", tint = chromeBarMuted, modifier = Modifier.size(14.dp))
                        }
                    }
                }

                val currentTabError = tabLoadErrors[activeTab.id]
                if (!isNativeComposePage && !currentTabError.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0x1AEF4444))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = null,
                            tint = Color(0xFFF87171),
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = currentTabError,
                            fontSize = 11.sp,
                            color = chromeBarFg,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                tabLoadErrors.remove(activeTab.id)
                                activeWebView?.reload()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Recarregar", fontSize = 11.sp, color = Color(0xFFF87171))
                        }
                        IconButton(
                            onClick = { tabLoadErrors.remove(activeTab.id) },
                            modifier = Modifier.size(22.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "Fechar", tint = chromeBarMuted, modifier = Modifier.size(14.dp))
                        }
                    }
                }
            }
        },
        bottomBar = {
            // Only display compact live stream bar when an active media session is transmitting (maximizes screen real estate)
            activeHubSession?.let { session ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(chromeBarBg)
                        .windowInsetsPadding(
                            WindowInsets.navigationBars.union(WindowInsets.ime)
                                .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
                        )
                ) {
                    HorizontalDivider(color = colors.outline, thickness = 0.5.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(chromeBarBg)
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x268B5CF6))
                                .border(1.dp, Color(0x668B5CF6), RoundedCornerShape(8.dp))
                                .clickable { showHubSheet = true }
                        ) {
                            Icon(
                                imageVector = if (session.mediaType.equals("IMAGE", ignoreCase = true)) {
                                    Icons.Default.Image
                                } else {
                                    Icons.Default.Videocam
                                },
                                contentDescription = "Abrir DARK HUB",
                                tint = Color(0xFFA78BFA),
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .clickable { showHubSheet = true }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(7.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (session.state == "ACTIVE") Color(0xFF10B981)
                                            else Color(0xFFF59E0B)
                                        )
                                )
                                Text(
                                    text = session.sourceName,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = chromeBarFg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                text = "VCam ${session.fps.coerceIn(24, 30)}fps · ${session.resolution} · ${session.state}",
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = chromeBarMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (!session.mediaType.equals("IMAGE", ignoreCase = true)) {
                            IconButton(
                                onClick = {
                                    scope.launch {
                                        if (session.state == "PAUSED") {
                                            mediaIntegration.resumeActiveSession()
                                        } else {
                                            mediaIntegration.pauseActiveSession()
                                        }
                                    }
                                },
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                                    .background(Color(0x33F59E0B))
                            ) {
                                Icon(
                                    if (session.state == "PAUSED") Icons.Default.PlayArrow else Icons.Default.Pause,
                                    contentDescription = if (session.state == "PAUSED") "Retomar" else "Pausar",
                                    tint = Color(0xFFF59E0B),
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        IconButton(
                            onClick = { scope.launch { mediaIntegration.endActiveSession() } },
                            modifier = Modifier
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(Color(0x33EF4444))
                        ) {
                            Icon(
                                Icons.Default.Stop,
                                contentDescription = "Encerrar transmissão",
                                tint = Color(0xFFF87171),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        val contentInsetsModifier = if (activeHubSession == null) {
            Modifier.windowInsetsPadding(
                WindowInsets.navigationBars.union(WindowInsets.ime)
                    .only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal)
            )
        } else {
            Modifier.windowInsetsPadding(
                WindowInsets.navigationBars.only(WindowInsetsSides.Horizontal)
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .then(contentInsetsModifier)
        ) {
            // Persistent Multi-Tab WebView Host (keeps background tabs & window.opener banking popups alive)
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    FrameLayout(ctx).also { host ->
                        tabHostContainer.value = host
                    }
                },
                update = { host ->
                    if (isNativeComposePage) {
                        host.visibility = View.GONE
                    } else {
                        host.visibility = View.VISIBLE
                        val activeWv = getOrCreateWebViewForTab(activeTab, host.context)
                        if (activeWv.parent !== host) {
                            (activeWv.parent as? ViewGroup)?.removeView(activeWv)
                            host.addView(
                                activeWv,
                                ViewGroup.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.MATCH_PARENT
                                )
                            )
                        }
                        if (activeTab.url == "operax://lab" && activeWv.url != "https://operax.local/") {
                            activeWv.loadDataWithBaseURL(
                                "https://operax.local/",
                                MediaApiTestSuite.buildCompatibilityLabHtml(),
                                "text/html",
                                "utf-8",
                                null
                            )
                        } else if ((activeTab.url.startsWith("http://") || activeTab.url.startsWith("https://")) && activeWv.url.isNullOrBlank()) {
                            activeWv.loadUrl(activeTab.url)
                        }
                        for (i in 0 until host.childCount) {
                            val child = host.getChildAt(i)
                            child.visibility = if (child === activeWv) View.VISIBLE else View.GONE
                        }
                    }
                }
            )

            // Google Chrome Mobile Style Home View (operax://home)
            if (activeTab.url == "operax://home") {
                val homeBg = if (activeTab.isPrivate || isDarkTheme) {
                    Color(0xFF202124)
                } else {
                    Color(0xFFFFFFFF)
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(homeBg)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(10.dp))

                    // Centered Chrome-style Luxurious OPeRaX Brand Emblem
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (activeTab.isPrivate) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .size(64.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFF303134))
                            ) {
                                Icon(
                                    Icons.Default.VisibilityOff,
                                    contentDescription = "Aba Anônima",
                                    tint = Color(0xFFA78BFA),
                                    modifier = Modifier.size(30.dp)
                                )
                            }
                        } else {
                            Image(
                                painter = painterResource(id = R.drawable.ic_operax_logo),
                                contentDescription = "OPeRaX Logo",
                                modifier = Modifier.size(62.dp)
                            )
                        }
                        Text(
                            text = if (activeTab.isPrivate) "Você está no modo anônimo" else "OPeRaX",
                            fontSize = if (activeTab.isPrivate) 17.sp else 28.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (activeTab.isPrivate || isDarkTheme) Color(0xFFE8EAED) else Color(0xFF202124),
                            textAlign = TextAlign.Center
                        )
                        if (activeTab.isPrivate) {
                            Text(
                                text = "O Chrome/OPeRaX não salvará o histórico nem os dados dos sites desta aba.",
                                fontSize = 12.sp,
                                color = Color(0xFF9AA0A6),
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    // Large Chrome-style Pill Search Box (smoothly brings into view above soft keyboard)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .bringIntoViewRequester(homeSearchRequester)
                            .height(54.dp)
                            .clip(RoundedCornerShape(27.dp))
                            .background(omniboxBg)
                            .padding(horizontal = 18.dp)
                    ) {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = null,
                            tint = chromeBarMuted,
                            modifier = Modifier.size(20.dp)
                        )
                        Box(
                            modifier = Modifier.weight(1f),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (homeSearchInput.isEmpty()) {
                                Text(
                                    text = "Pesquisar no ${defaultSearchEngine.label} ou digitar endereço web",
                                    fontSize = 15.sp,
                                    color = chromeBarMuted
                                )
                            }
                            BasicTextField(
                                value = homeSearchInput,
                                onValueChange = { homeSearchInput = it },
                                singleLine = true,
                                textStyle = TextStyle(color = chromeBarFg, fontSize = 15.sp),
                                cursorBrush = SolidColor(colors.primary),
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(
                                    onSearch = {
                                        if (homeSearchInput.isNotBlank()) {
                                            focusManager.clearFocus()
                                            navigateBrowserUrl(homeSearchInput)
                                            homeSearchInput = ""
                                        }
                                    }
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onFocusChanged { fs ->
                                        if (fs.isFocused) {
                                            scope.launch {
                                                delay(180)
                                                homeSearchRequester.bringIntoView()
                                            }
                                        }
                                    }
                            )
                        }
                        if (homeSearchInput.isNotBlank()) {
                            IconButton(
                                onClick = {
                                    focusManager.clearFocus()
                                    navigateBrowserUrl(homeSearchInput)
                                    homeSearchInput = ""
                                },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = "Ir",
                                    tint = colors.primary
                                )
                            }
                        }
                    }

                    // Chrome Mobile 4-Column Circular Shortcut Tiles
                    val allCards = remember(bookmarks, defaultShortcuts) {
                        val userCards = bookmarks.map { QuickShortcut(it.title, it.url) }
                        (defaultShortcuts + userCards).distinctBy { it.url }.take(8)
                    }
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        allCards.chunked(4).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { card ->
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(12.dp))
                                            .clickable { navigateBrowserUrl(card.url) }
                                            .padding(vertical = 6.dp)
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier
                                                .size(48.dp)
                                                .clip(CircleShape)
                                                .background(omniboxBg)
                                        ) {
                                            val icon = when (card.url) {
                                                "operax://lab" -> Icons.Default.Videocam
                                                "operax://permissions" -> Icons.Default.Security
                                                "operax://about" -> Icons.Default.Shield
                                                else -> Icons.Default.Language
                                            }
                                            Icon(
                                                imageVector = icon,
                                                contentDescription = null,
                                                tint = colors.primary,
                                                modifier = Modifier.size(20.dp)
                                            )
                                        }
                                        Text(
                                            text = card.title,
                                            fontSize = 11.sp,
                                            color = if (activeTab.isPrivate) Color(0xFFE8EAED) else colors.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            textAlign = TextAlign.Center
                                        )
                                    }
                                }
                                repeat(4 - rowItems.size) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }

                    // Compact Dark Hub & Virtual Camera Card
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.outline, RoundedCornerShape(16.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(9.dp)
                                        .clip(CircleShape)
                                        .background(bridgeDotColor)
                                )
                                Text(
                                    text = "DARK HUB · Câmera Virtual",
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = colors.onSurface
                                )
                            }
                            Text(
                                text = when {
                                    isHubConnected && activeHubSession != null -> "AO VIVO 60fps"
                                    isHubConnected -> "CONECTADO"
                                    else -> bridgeState.name
                                },
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.Bold,
                                color = bridgeDotColor
                            )
                        }
                        Text(
                            text = if (virtualCamEnabled && forceVirtualCamPrimary) {
                                activeHubSession?.let {
                                    "Transmitindo ${it.sourceName} como câmera primária para todos os sites."
                                } ?: "Câmera virtual pronta como primária (nativa em 2º plano). ${hubSources.size} fontes no Hub."
                            } else {
                                "Câmera nativa ativa. Ative a câmera virtual no Painel DARK HUB."
                            },
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = { showHubSheet = true },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Painel DARK HUB", fontSize = 12.sp)
                            }
                            OutlinedButton(
                                onClick = {
                                    val target = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
                                    if (target.isNotBlank()) navigateBrowserUrl(target)
                                },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Abrir Studio Web", fontSize = 12.sp)
                            }
                        }
                    }

                    availableRelease?.let { rel ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Color(0x1A3B82F6))
                                .border(1.dp, Color(0x663B82F6), RoundedCornerShape(16.dp))
                                .padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = "Atualização disponível: OPeRaX v${rel.versionName}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold,
                                color = colors.primary
                            )
                            if (rel.notes.isNotBlank()) {
                                Text(rel.notes, fontSize = 11.sp, color = colors.onSurfaceVariant)
                            }
                            Button(
                                onClick = { startNetworkApkUpdate(rel.apkUrl, rel.versionName) },
                                shape = RoundedCornerShape(20.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Baixar Atualização (.apk)", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // Native OPeRaX About / Security Integrity View (operax://about)
            if (activeTab.url == "operax://about") {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(colors.background)
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            Icons.Default.Shield,
                            contentDescription = null,
                            tint = Color(0xFF10B981),
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = "Integridade e Conformidade Android",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF10B981)
                        )
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.surface)
                            .border(1.dp, colors.outline, RoundedCornerShape(12.dp))
                            .padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "Menor Privilégio: Sem leitura ampla de galeria. Uploads usam o seletor nativo do Android.",
                            fontSize = 12.sp,
                            color = colors.onSurface
                        )
                        Text(
                            text = "Motor Web Chrome Mobile: Cookies primários/terceiros, multi-janelas OAuth, intent:// bancário e aceleração GPU.",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )
                        Text(
                            text = "Versão: v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFFA78BFA)
                        )
                    }
                    Button(
                        onClick = { navigateBrowserUrl("operax://home") },
                        shape = RoundedCornerShape(20.dp)
                    ) {
                        Text("Voltar para Início")
                    }
                }
            }

            // Fullscreen HTML5 Video Container Overlay
            customFullscreenView?.let { (fsView, cb) ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black)
                ) {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = {
                            (fsView.parent as? ViewGroup)?.removeView(fsView)
                            fsView
                        }
                    )
                    IconButton(
                        onClick = {
                            cb.onCustomViewHidden()
                            customFullscreenView = null
                        },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .padding(12.dp)
                            .clip(CircleShape)
                            .background(Color(0x88000000))
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Sair da tela cheia", tint = Color.White)
                    }
                }
            }
        }
    }

    // JS Alert / Confirm / Prompt Material 3 Dialog
    pendingJsDialog?.let { dlg ->
        AlertDialog(
            onDismissRequest = {
                when (dlg) {
                    is WebJsDialogRequest.Alert -> dlg.result.confirm()
                    is WebJsDialogRequest.Confirm -> dlg.result.cancel()
                    is WebJsDialogRequest.Prompt -> dlg.result.cancel()
                }
                pendingJsDialog = null
            },
            title = {
                Text(
                    text = runCatching { Uri.parse(dlg.originUrl).host }.getOrNull() ?: "Aviso da página",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(dlg.message, fontSize = 13.sp)
                    if (dlg is WebJsDialogRequest.Prompt) {
                        OutlinedTextField(
                            value = jsPromptInput,
                            onValueChange = { jsPromptInput = it },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        when (dlg) {
                            is WebJsDialogRequest.Alert -> dlg.result.confirm()
                            is WebJsDialogRequest.Confirm -> dlg.result.confirm()
                            is WebJsDialogRequest.Prompt -> dlg.result.confirm(jsPromptInput)
                        }
                        pendingJsDialog = null
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = if (dlg !is WebJsDialogRequest.Alert) {
                {
                    TextButton(
                        onClick = {
                            when (dlg) {
                                is WebJsDialogRequest.Confirm -> dlg.result.cancel()
                                is WebJsDialogRequest.Prompt -> dlg.result.cancel()
                                is WebJsDialogRequest.Alert -> dlg.result.confirm()
                            }
                            pendingJsDialog = null
                        }
                    ) {
                        Text("Cancelar")
                    }
                }
            } else null
        )
    }

    // Geolocation Permission Dialog (FIFO queued, persists per origin + triggers Android OS dialog)
    val activeGeoPrompt = pendingGeoPermQueue.firstOrNull()
    if (activeGeoPrompt != null && !awaitingOsLocationLauncher) {
        val (geoOrigin, geoCb) = activeGeoPrompt
        val normGeoOrigin = PermissionManager.normalizeOrigin(geoOrigin)
        val hasOsLoc = permissionManager.hasLocationPermission()
        val displayHost = runCatching { Uri.parse(normGeoOrigin).host }.getOrNull() ?: normGeoOrigin
        AlertDialog(
            onDismissRequest = {
                pendingGeoPermQueue.removeAll { PermissionManager.normalizeOrigin(it.first) == normGeoOrigin }
                runCatching { geoCb.invoke(geoOrigin, false, false) }
            },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Default.LocationOn, contentDescription = null, tint = colors.primary)
                    Text("Permissão de Localização", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                }
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "$displayHost deseja acessar a localização deste dispositivo para validar a sessão.",
                        color = colors.onSurfaceVariant,
                        fontSize = 13.sp
                    )
                    if (!hasOsLoc) {
                        Text(
                            "O Android também solicitará sua confirmação em seguida.",
                            color = colors.primary,
                            fontSize = 11.sp
                        )
                    }
                    if (!permissionManager.isSystemLocationEnabled()) {
                        Text(
                            "Atenção: o GPS/Localização do celular está desligado no momento.",
                            color = Color(0xFFF59E0B),
                            fontSize = 11.sp
                        )
                    }
                }
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        geoPendingRemember = false
                        val matching = pendingGeoPermQueue.filter {
                            PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                        }
                        if (hasOsLoc) {
                            pendingGeoPermQueue.removeAll {
                                PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                            }
                            matching.forEach { (orig, cb) -> runCatching { cb.invoke(orig, true, false) } }
                            if (!permissionManager.isSystemLocationEnabled()) {
                                showLocationServicesHint = true
                            }
                        } else {
                            awaitingOsLocationLauncher = true
                            locationPermLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    }) {
                        Text("Só desta vez", fontSize = 12.sp)
                    }
                    Button(onClick = {
                        geoPendingRemember = true
                        val matching = pendingGeoPermQueue.filter {
                            PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                        }
                        if (hasOsLoc) {
                            pendingGeoPermQueue.removeAll {
                                PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                            }
                            matching.forEach { (orig, cb) -> runCatching { cb.invoke(orig, true, true) } }
                            scope.launch {
                                permissionManager.setSitePermission(
                                    normGeoOrigin,
                                    PermissionManager.GEOLOCATION_PERMISSION,
                                    true
                                )
                            }
                            if (!permissionManager.isSystemLocationEnabled()) {
                                showLocationServicesHint = true
                            }
                        } else {
                            awaitingOsLocationLauncher = true
                            locationPermLauncher.launch(
                                arrayOf(
                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                )
                            )
                        }
                    }) {
                        Text("Permitir", fontSize = 12.sp)
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val matching = pendingGeoPermQueue.filter {
                        PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                    }
                    pendingGeoPermQueue.removeAll {
                        PermissionManager.normalizeOrigin(it.first) == normGeoOrigin
                    }
                    matching.forEach { (orig, cb) -> runCatching { cb.invoke(orig, false, false) } }
                    scope.launch {
                        permissionManager.setSitePermission(
                            normGeoOrigin,
                            PermissionManager.GEOLOCATION_PERMISSION,
                            false
                        )
                    }
                }) {
                    Text("Bloquear")
                }
            }
        )
    }

    if (geoPermissionBlockedInOs) {
        AlertDialog(
            onDismissRequest = { geoPermissionBlockedInOs = false },
            title = { Text("Localização bloqueada no Android", fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Text(
                    "O sistema Android negou a permissão de localização para o OPeRaX. Abra as Configurações do App e permita a Localização para que sites como Daycoval e Mercado Pago funcionem corretamente.",
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(onClick = {
                    geoPermissionBlockedInOs = false
                    openAppSettings()
                }) {
                    Text("Abrir Configurações")
                }
            },
            dismissButton = {
                TextButton(onClick = { geoPermissionBlockedInOs = false }) {
                    Text("Fechar")
                }
            }
        )
    }

    // Web Permission Request Modal (FIFO queued; native Android CAMERA popup required, media served from DARK HUB when active)
    val activeWebPerm = pendingWebPermQueue.firstOrNull()
    if (activeWebPerm != null && activeGeoPrompt == null) {
        val (resources, req) = activeWebPerm
        val origin = PermissionManager.normalizeOrigin(req.origin?.toString().orEmpty())
        val vcamActiveForWebPerm = virtualCamEnabled && (forceVirtualCamPrimary || activeHubSession != null)
        val requestsCamera = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val readableResources = resources
            .map { PermissionManager.formatPermissionLabel(it) }
            .distinct()
            .joinToString(", ")
        AlertDialog(
            onDismissRequest = {
                pendingWebPermQueue.remove(activeWebPerm)
                runCatching { req.deny() }
            },
            title = { Text("Permissão do Site", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "$origin solicitou acesso a: $readableResources",
                        color = colors.onSurfaceVariant
                    )
                    if (requestsCamera && vcamActiveForWebPerm) {
                        Text(
                            "Após permitir no Android, a mídia de câmera será enviada diretamente do DARK HUB.",
                            fontSize = 11.sp,
                            color = colors.primary
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val fullResources = req.resources ?: resources
                    val missing = fullResources.filterNot { res ->
                        when (res) {
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                                permissionManager.hasAndroidPermission(Manifest.permission.CAMERA)
                            PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                                permissionManager.hasAndroidPermission(Manifest.permission.RECORD_AUDIO)
                            else -> true
                        }
                    }
                    if (missing.isEmpty()) {
                        pendingWebPermQueue.remove(activeWebPerm)
                        pendingDirectCameraPermQueue.removeAll { it == origin }
                        scope.launch {
                            fullResources.forEach { r ->
                                permissionManager.setSitePermission(origin, r, true)
                            }
                            runCatching { req.grant(fullResources) }
                            if (fullResources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                                notifyWebViewsCameraPermission(origin, "granted")
                            }
                        }
                    } else {
                        val androidPerms = mutableListOf<String>()
                        if (missing.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                            androidPerms.add(Manifest.permission.CAMERA)
                        }
                        if (missing.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                            androidPerms.add(Manifest.permission.RECORD_AUDIO)
                        }
                        if (androidPerms.isNotEmpty()) {
                            if (androidPerms.contains(Manifest.permission.CAMERA)) {
                                awaitingOsCameraLauncher = true
                            }
                            runtimePermLauncher.launch(androidPerms.toTypedArray())
                        } else {
                            pendingWebPermQueue.remove(activeWebPerm)
                            runCatching { req.grant(fullResources) }
                        }
                    }
                }) {
                    Text("Permitir")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingWebPermQueue.remove(activeWebPerm)
                    pendingDirectCameraPermQueue.removeAll { it == origin }
                    scope.launch {
                        resources.forEach { r ->
                            permissionManager.setSitePermission(origin, r, false)
                        }
                    }
                    if (resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
                        notifyWebViewsCameraPermission(origin, "denied")
                    }
                    runCatching { req.deny() }
                }) {
                    Text("Negar")
                }
            }
        )
    }

    // Direct Camera Permission Modal (triggered via JS bridge for liveness pages like Mercado Livre & iframes)
    val activeDirectCamOrigin = pendingDirectCameraPermQueue.firstOrNull()
    if (activeDirectCamOrigin != null && activeWebPerm == null && activeGeoPrompt == null) {
        val vcamActiveForDirectCam = virtualCamEnabled && (forceVirtualCamPrimary || activeHubSession != null)
        AlertDialog(
            onDismissRequest = {
                pendingDirectCameraPermQueue.remove(activeDirectCamOrigin)
                notifyWebViewsCameraPermission(activeDirectCamOrigin, "denied")
            },
            title = { Text("Permissão de Câmera", fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        "$activeDirectCamOrigin solicitou acesso à câmera para verificação.",
                        color = colors.onSurfaceVariant
                    )
                    if (vcamActiveForDirectCam) {
                        Text(
                            "Após permitir no Android, a mídia de câmera será enviada diretamente do DARK HUB.",
                            fontSize = 11.sp,
                            color = colors.primary
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    if (permissionManager.hasAndroidPermission(Manifest.permission.CAMERA)) {
                        pendingDirectCameraPermQueue.remove(activeDirectCamOrigin)
                        scope.launch {
                            permissionManager.setSitePermission(
                                activeDirectCamOrigin,
                                PermissionRequest.RESOURCE_VIDEO_CAPTURE,
                                true
                            )
                            notifyWebViewsCameraPermission(activeDirectCamOrigin, "granted")
                        }
                    } else {
                        awaitingOsCameraLauncher = true
                        runtimePermLauncher.launch(arrayOf(Manifest.permission.CAMERA))
                    }
                }) {
                    Text("Permitir")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingDirectCameraPermQueue.remove(activeDirectCamOrigin)
                    scope.launch {
                        permissionManager.setSitePermission(
                            activeDirectCamOrigin,
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE,
                            false
                        )
                    }
                    notifyWebViewsCameraPermission(activeDirectCamOrigin, "denied")
                }) {
                    Text("Negar")
                }
            }
        )
    }

    if (cameraPermissionBlockedInOs) {
        AlertDialog(
            onDismissRequest = { cameraPermissionBlockedInOs = false },
            title = { Text("Câmera bloqueada no Android", fontWeight = FontWeight.Bold, fontSize = 16.sp) },
            text = {
                Text(
                    "O sistema Android negou a permissão de câmera para o OPeRaX. Abra as Configurações do App e permita a Câmera para autorizar sites como Mercado Livre e Daycoval a usarem a mídia do DARK HUB.",
                    color = colors.onSurfaceVariant,
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(onClick = {
                    cameraPermissionBlockedInOs = false
                    openAppSettings()
                }) {
                    Text("Abrir Configurações")
                }
            },
            dismissButton = {
                TextButton(onClick = { cameraPermissionBlockedInOs = false }) {
                    Text("Fechar")
                }
            }
        )
    }

    // DARK HUB Dark Bridge Bottom Sheet
    if (showHubSheet) {
        ModalBottomSheet(
            onDismissRequest = { showHubSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_operax_logo),
                            contentDescription = null,
                            modifier = Modifier.size(32.dp)
                        )
                        Column {
                            Text(
                                "DARK HUB — Dark Bridge",
                                fontWeight = FontWeight.Bold,
                                color = colors.onSurface
                            )
                            val hbSuffix = if (lastHeartbeatMs != null) " · Sync OK" else ""
                            val cidSuffix = if (!bridgeClientId.isNullOrBlank()) " · $bridgeClientId" else ""
                            Text(
                                text = "Estado: ${bridgeState.name}$hbSuffix$cidSuffix",
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (isHubConnected) Color(0xFF10B981) else colors.onSurfaceVariant
                            )
                        }
                    }
                    if (isHubConnected) {
                        IconButton(onClick = { mediaIntegration.requestSync() }) {
                            Icon(
                                Icons.Default.Refresh,
                                contentDescription = "Sincronizar fontes agora",
                                tint = colors.onSurface
                            )
                        }
                    }
                }

                integrationError?.let { errText ->
                    Text(
                        text = errText,
                        color = Color(0xFFF87171),
                        fontSize = 11.sp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x1AEF4444))
                            .border(1.dp, Color(0x4DEF4444), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                }

                healthCheckOk?.let { okText ->
                    Text(
                        text = okText,
                        color = Color(0xFF10B981),
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x1A10B981))
                            .border(1.dp, Color(0x4D10B981), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                }

                OutlinedTextField(
                    value = hubUrlInput,
                    onValueChange = {
                        hubUrlInput = it
                        healthCheckOk = null
                    },
                    label = { Text("URL do Servidor DARK HUB") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = hubTokenInput,
                    onValueChange = { hubTokenInput = it },
                    label = { Text("Token de Pareamento (dkb_...)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
                            hubUrlInput = cleanUrl
                            healthCheckOk = null
                            scope.launch {
                                dao.saveBridgeConfig(
                                    BridgeConfigEntity(
                                        hubBaseUrl = cleanUrl,
                                        pairingToken = hubTokenInput.trim(),
                                        autoReconnect = true
                                    )
                                )
                            }
                            mediaIntegration.connectToHub(cleanUrl, hubTokenInput)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Conectar e Salvar", fontSize = 12.sp)
                    }
                    Button(
                        enabled = !pairingBusy,
                        onClick = { scope.launch { pairAndSaveHub() } },
                        colors = ButtonDefaults.buttonColors(containerColor = colors.secondary),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (pairingBusy) "Pareando..." else "Parear Novo Token",
                            fontSize = 12.sp
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !healthCheckBusy,
                        onClick = {
                            scope.launch {
                                healthCheckBusy = true
                                healthCheckOk = null
                                val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
                                hubUrlInput = cleanUrl
                                mediaIntegration.testHubHealth(cleanUrl)
                                    .onSuccess { msg -> healthCheckOk = msg }
                                healthCheckBusy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (healthCheckBusy) "Testando..." else "Testar API", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        enabled = !updateCheckBusy,
                        onClick = {
                            scope.launch {
                                updateCheckBusy = true
                                updateStatusText = null
                                val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
                                hubUrlInput = cleanUrl
                                mediaIntegration.checkForAppUpdate(cleanUrl, BuildConfig.VERSION_CODE)
                                    .onSuccess { rel ->
                                        updateStatusText = if (rel != null) {
                                            "Nova versão disponível: v${rel.versionName} (code ${rel.versionCode})"
                                        } else {
                                            "OPeRaX v${BuildConfig.VERSION_NAME} já está na versão mais recente."
                                        }
                                    }
                                    .onFailure { err ->
                                        updateStatusText = err.message ?: "Erro ao verificar atualização."
                                    }
                                updateCheckBusy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (updateCheckBusy) "Buscando..." else "Atualizar App", fontSize = 11.sp)
                    }
                }

                updateStatusText?.let { msg ->
                    Text(
                        text = msg,
                        color = colors.primary,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x1A3B82F6))
                            .border(1.dp, Color(0x4D3B82F6), RoundedCornerShape(8.dp))
                            .padding(10.dp)
                    )
                }

                availableRelease?.let { rel ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0x1A10B981))
                            .border(1.dp, Color(0x4D10B981), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "Nova versão v${rel.versionName} pronta (instalada: v${BuildConfig.VERSION_NAME})",
                            color = Color(0xFF10B981),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (rel.notes.isNotBlank()) {
                            Text(rel.notes, color = colors.onSurfaceVariant, fontSize = 11.sp)
                        }
                        Button(
                            onClick = { startNetworkApkUpdate(rel.apkUrl, rel.versionName) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Baixar Atualização pela Rede (.apk)", fontSize = 12.sp)
                        }
                    }
                }

                // Câmera Virtual Primária nos Sites — Perfil Mobile Camera2 30fps
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(colors.surfaceVariant)
                        .border(
                            1.dp,
                            if (virtualCamEnabled && (forceVirtualCamPrimary || activeHubSession != null)) {
                                Color(0x668B5CF6)
                            } else {
                                colors.outline
                            },
                            RoundedCornerShape(10.dp)
                        )
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Forçar câmera virtual como primária",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = colors.onSurface
                            )
                            Text(
                                text = when {
                                    !virtualCamEnabled ->
                                        "Desativada — sites usarão a câmera física do Android"
                                    activeHubSession != null && forceVirtualCamPrimary ->
                                        "TRANSMITINDO: ${activeHubSession!!.sourceName} (720×1280 @ ${activeHubSession!!.fps.coerceIn(24, 30)}fps)"
                                    forceVirtualCamPrimary ->
                                        "PRIMÁRIA ATIVA (Standby): câmera nativa em 2º plano"
                                    else ->
                                        "Modo secundário — selecione uma fonte abaixo"
                                },
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (virtualCamEnabled && (forceVirtualCamPrimary || activeHubSession != null)) {
                                    Color(0xFFA78BFA)
                                } else {
                                    colors.onSurfaceVariant
                                }
                            )
                        }
                        Switch(
                            checked = virtualCamEnabled && forceVirtualCamPrimary,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    mediaIntegration.setVirtualCameraEnabled(true)
                                    mediaIntegration.setForceVirtualCameraPrimary(true)
                                } else {
                                    mediaIntegration.setForceVirtualCameraPrimary(false)
                                }
                            }
                        )
                    }

                    Text(
                        text = "Perfil Setado: Mobile 9:16 (720×1280 @ 30fps · HTTP_STREAM)" +
                            if (projectionState.isRunning) " · ${projectionState.framesInjected} frames" else "",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (projectionState.isRunning) Color(0xFF10B981) else colors.onSurfaceVariant
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                showHubSheet = false
                                navigateBrowserUrl("operax://lab")
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Testar no Lab", fontSize = 11.sp)
                        }
                        OutlinedButton(
                            onClick = { showAdvancedHubCamConfig = !showAdvancedHubCamConfig },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                if (showAdvancedHubCamConfig) "Ocultar Avançado" else "Ajustes Avançados",
                                fontSize = 11.sp
                            )
                        }
                    }

                    if (showAdvancedHubCamConfig) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Motor da Câmera Virtual ativo", fontSize = 11.sp, color = colors.onSurfaceVariant)
                            Switch(
                                checked = virtualCamEnabled,
                                onCheckedChange = { mediaIntegration.setVirtualCameraEnabled(it) }
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Ocultar câmera nativa na lista dos sites",
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = hideNativeCameras,
                                enabled = virtualCamEnabled,
                                onCheckedChange = { mediaIntegration.setHideNativeCameras(it) }
                            )
                        }
                        OutlinedButton(
                            onClick = {
                                val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                mediaProjectionLauncher.launch(mgr.createScreenCaptureIntent())
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("Ativar Captura OS (MediaProjection)", fontSize = 11.sp)
                        }
                    }
                }

                if (isHubConnected) {
                    OutlinedButton(
                        onClick = { mediaIntegration.disconnect() },
                        border = BorderStroke(1.dp, Color(0x66EF4444)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Desconectar", color = Color(0xFFF87171), fontSize = 12.sp)
                    }
                }

                activeHubSession?.let { session ->
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(colors.surfaceVariant)
                            .border(1.dp, Color(0x4D10B981), RoundedCornerShape(8.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Sessão ${session.state}: ${session.sourceName}",
                                color = if (session.state == "PAUSED") Color(0xFFF59E0B) else Color(0xFF10B981),
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (!session.mediaType.equals("IMAGE", ignoreCase = true)) {
                                    Text(
                                        text = if (session.state == "PAUSED") "Retomar" else "Pausar",
                                        color = Color(0xFFF59E0B),
                                        fontSize = 11.sp,
                                        modifier = Modifier.clickable {
                                            scope.launch {
                                                if (session.state == "PAUSED") {
                                                    mediaIntegration.resumeActiveSession()
                                                } else {
                                                    mediaIntegration.pauseActiveSession()
                                                }
                                            }
                                        }
                                    )
                                }
                                Text(
                                    text = "Encerrar",
                                    color = Color(0xFFF87171),
                                    fontSize = 11.sp,
                                    modifier = Modifier.clickable {
                                        scope.launch { mediaIntegration.endActiveSession() }
                                    }
                                )
                            }
                        }
                        MediaOutputPlayer(
                            streamUrl = session.streamUrl,
                            mediaType = session.mediaType,
                            isPaused = session.state == "PAUSED",
                            loop = session.loop,
                            studioConfigJson = session.studioConfigJson,
                            cachedLocalFile = mediaIntegration.getCachedLocalStreamFile(session.sourceId),
                            height = 160.dp,
                            useController = true
                        )
                    }
                }

                Text(
                    text = "Fontes Disponíveis (${hubSources.size})",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurfaceVariant
                )

                if (hubSources.isEmpty()) {
                    Text(
                        text = if (isHubConnected) {
                            "Nenhuma fonte publicada no DARK HUB no momento."
                        } else {
                            "Conecte ou clique em Parear Novo Token para sincronizar as fontes do DARK HUB."
                        },
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .border(1.dp, colors.outline, RoundedCornerShape(8.dp))
                            .padding(12.dp)
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        hubSources.forEach { src ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(colors.surfaceVariant)
                                    .border(1.dp, colors.outline, RoundedCornerShape(8.dp))
                                    .padding(10.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        src.name,
                                        color = colors.onSurface,
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        "${src.mediaType} · ${src.resolution} · ${src.fps}fps · ${src.state}",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = colors.onSurfaceVariant
                                    )
                                }
                                Button(
                                    onClick = {
                                        selectedTxSourceId = src.id
                                        scope.launch {
                                            mediaIntegration.selectAndStartSession(
                                                source = src,
                                                protocol = selectedTxProtocol,
                                                loop = txLoopEnabled,
                                                resolutionPreset = selectedTxResolution,
                                                fps = selectedTxFps
                                            )
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(32.dp)
                                ) {
                                    Text("Ativar", fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    // Chrome Mobile Style 2-Column Tab Grid Sheet
    if (showTabsSheet) {
        val normalTabs = tabs.filter { !it.isPrivate }
        val privateTabs = tabs.filter { it.isPrivate }
        val displayedTabs = if (tabSwitcherPrivateFilter) privateTabs else normalTabs

        ModalBottomSheet(
            onDismissRequest = { showTabsSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = if (tabSwitcherPrivateFilter) Color(0xFF17171B) else colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Chrome Tab Group Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = !tabSwitcherPrivateFilter,
                            onClick = { tabSwitcherPrivateFilter = false },
                            label = { Text("Abas (${normalTabs.size})", fontSize = 12.sp) }
                        )
                        FilterChip(
                            selected = tabSwitcherPrivateFilter,
                            onClick = { tabSwitcherPrivateFilter = true },
                            leadingIcon = {
                                Icon(Icons.Default.VisibilityOff, contentDescription = null, modifier = Modifier.size(14.dp))
                            },
                            label = { Text("Anônimas (${privateTabs.size})", fontSize = 12.sp) }
                        )
                    }
                    FilledTonalButton(
                        onClick = {
                            tabManager.createTab(isPrivate = tabSwitcherPrivateFilter)
                            showTabsSheet = false
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("Nova aba", fontSize = 12.sp)
                    }
                }

                if (displayedTabs.isEmpty()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 28.dp)
                    ) {
                        Icon(
                            imageVector = if (tabSwitcherPrivateFilter) Icons.Default.VisibilityOff else Icons.Default.Tab,
                            contentDescription = null,
                            tint = colors.onSurfaceVariant,
                            modifier = Modifier.size(32.dp)
                        )
                        Text(
                            text = if (tabSwitcherPrivateFilter) "Nenhuma aba anônima aberta" else "Nenhuma aba aberta",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                } else {
                    // 2-Column Chrome Grid Cards
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        displayedTabs.chunked(2).forEach { pair ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                pair.forEach { tab ->
                                    val isCurrent = tab.id == activeTab.id
                                    val cardBg = if (tab.isPrivate) Color(0xFF242131) else colors.surfaceVariant
                                    val cardBorder = if (isCurrent) {
                                        if (tab.isPrivate) Color(0xFFA78BFA) else Color(0xFF1A73E8)
                                    } else {
                                        colors.outline
                                    }
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(128.dp)
                                            .clip(RoundedCornerShape(14.dp))
                                            .background(cardBg)
                                            .border(if (isCurrent) 2.dp else 1.dp, cardBorder, RoundedCornerShape(14.dp))
                                            .clickable {
                                                tabManager.selectTab(tab.id)
                                                showTabsSheet = false
                                            }
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                                modifier = Modifier.weight(1f)
                                            ) {
                                                Icon(
                                                    imageVector = if (tab.isPrivate) Icons.Default.VisibilityOff else Icons.Default.Language,
                                                    contentDescription = null,
                                                    tint = if (tab.isPrivate) Color(0xFFA78BFA) else colors.primary,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                                Text(
                                                    text = tab.title,
                                                    fontSize = 12.sp,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = if (tab.isPrivate) Color.White else colors.onSurface,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                            IconButton(
                                                onClick = { closeTabAndWebView(tab.id) },
                                                modifier = Modifier.size(22.dp)
                                            ) {
                                                Icon(
                                                    Icons.Default.Close,
                                                    contentDescription = "Fechar aba",
                                                    tint = colors.onSurfaceVariant,
                                                    modifier = Modifier.size(15.dp)
                                                )
                                            }
                                        }

                                        Column(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (tab.isPrivate) Color(0xFF181622) else colors.surface)
                                                .padding(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Text(
                                                text = tab.url.removePrefix("https://").removePrefix("http://"),
                                                fontSize = 10.sp,
                                                fontFamily = FontFamily.Monospace,
                                                color = colors.onSurfaceVariant,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            if (isCurrent) {
                                                Text(
                                                    text = "ATIVA",
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (tab.isPrivate) Color(0xFFA78BFA) else Color(0xFF1A73E8)
                                                )
                                            }
                                        }
                                    }
                                }
                                if (pair.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }
        }
    }

    // Google Chrome Mobile 3-Dot Overflow Menu Sheet
    if (showMenuSheet) {
        ModalBottomSheet(
            onDismissRequest = { showMenuSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Chrome Top Quick Action Icon Row
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(colors.surfaceVariant)
                        .padding(vertical = 8.dp, horizontal = 4.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    ChromeQuickAction(
                        icon = Icons.AutoMirrored.Filled.ArrowBack,
                        label = "Voltar",
                        enabled = !isNativeComposePage && activeTab.canGoBack,
                        onClick = {
                            activeWebView?.goBack()
                            showMenuSheet = false
                        }
                    )
                    ChromeQuickAction(
                        icon = Icons.AutoMirrored.Filled.ArrowForward,
                        label = "Avançar",
                        enabled = !isNativeComposePage && activeTab.canGoForward,
                        onClick = {
                            activeWebView?.goForward()
                            showMenuSheet = false
                        }
                    )
                    ChromeQuickAction(
                        icon = Icons.Default.Star,
                        label = "Favoritar",
                        enabled = true,
                        onClick = {
                            scope.launch {
                                dao.insertBookmark(
                                    BookmarkEntity(
                                        id = "${System.currentTimeMillis()}",
                                        title = activeTab.title,
                                        url = activeTab.url,
                                        createdAt = System.currentTimeMillis()
                                    )
                                )
                            }
                            showMenuSheet = false
                        }
                    )
                    ChromeQuickAction(
                        icon = Icons.Default.Hub,
                        label = "DARK HUB",
                        enabled = true,
                        onClick = {
                            showMenuSheet = false
                            showHubSheet = true
                        }
                    )
                    ChromeQuickAction(
                        icon = Icons.Default.Refresh,
                        label = "Recarregar",
                        enabled = !isNativeComposePage,
                        onClick = {
                            activeWebView?.reload()
                            showMenuSheet = false
                        }
                    )
                }

                // Chrome Standard Navigation Rows
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceVariant)
                ) {
                    ChromeMenuRow(
                        icon = Icons.Default.AddBox,
                        label = "Nova aba",
                        onClick = {
                            tabManager.createTab(isPrivate = false)
                            showMenuSheet = false
                        }
                    )
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    ChromeMenuRow(
                        icon = Icons.Default.VisibilityOff,
                        label = "Nova aba anônima",
                        onClick = {
                            tabManager.createTab(isPrivate = true)
                            showMenuSheet = false
                        }
                    )
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    ChromeMenuRow(
                        icon = Icons.Default.Security,
                        label = "Permissões e Diagnóstico",
                        onClick = {
                            showMenuSheet = false
                            showPermissionsSheet = true
                        }
                    )
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                val nextDesktop = !activeTab.isDesktopMode
                                tabManager.updateTab(activeTab.id) { it.copy(isDesktopMode = nextDesktop) }
                                activeWebView?.let { wv ->
                                    WebViewEngine.applyUserAgent(wv, nextDesktop)
                                    wv.reload()
                                }
                                showMenuSheet = false
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                Icons.Default.DesktopWindows,
                                contentDescription = null,
                                tint = colors.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                            Text("Para computador", fontSize = 13.sp, color = colors.onSurface)
                        }
                        Checkbox(
                            checked = activeTab.isDesktopMode,
                            onCheckedChange = null
                        )
                    }
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                if (isDarkTheme) Icons.Default.DarkMode else Icons.Default.LightMode,
                                contentDescription = null,
                                tint = colors.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                            Text("Tema", fontSize = 13.sp, color = colors.onSurface)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = isDarkTheme,
                                onClick = { onToggleTheme(true) },
                                label = { Text("Dark", fontSize = 11.sp) }
                            )
                            FilterChip(
                                selected = !isDarkTheme,
                                onClick = { onToggleTheme(false) },
                                label = { Text("White", fontSize = 11.sp) }
                            )
                        }
                    }
                    HorizontalDivider(color = colors.outline.copy(alpha = 0.4f), thickness = 0.5.dp)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                Icons.Default.Search,
                                contentDescription = null,
                                tint = colors.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                            Text("Navegação padrão (Mecanismo de pesquisa)", fontSize = 13.sp, color = colors.onSurface)
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            SearchEngine.entries.forEach { engine ->
                                val selected = defaultSearchEngine == engine
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        defaultSearchEngine = engine
                                        browserPrefs.edit().putString("default_search_engine", engine.name).apply()
                                    },
                                    label = { Text(engine.label, fontSize = 11.sp) }
                                )
                            }
                        }
                    }
                }

                // Conexão & Câmera Virtual (Perfil Setado 60fps)
                val selectedSource = hubSources.find { it.id == selectedTxSourceId } ?: hubSources.firstOrNull()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(colors.surfaceVariant)
                        .border(1.dp, colors.outline, RoundedCornerShape(12.dp))
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(CircleShape)
                                    .background(bridgeDotColor)
                            )
                            Text(
                                "Conexão & Mídia Transmitida",
                                fontWeight = FontWeight.SemiBold,
                                fontSize = 13.sp,
                                color = colors.onSurface
                            )
                        }
                        Text(
                            text = if (isHubConnected) "CONECTADO" else bridgeState.name,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                            color = if (isHubConnected) Color(0xFF10B981) else Color(0xFFF59E0B)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = activeHubSession?.let {
                                "Ativo: ${it.sourceName}"
                            } ?: "Pronto (${hubSources.size} fontes no Hub)",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (isHubConnected) {
                                OutlinedButton(
                                    onClick = { mediaIntegration.requestSync() },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text("Sincronizar", fontSize = 10.sp)
                                }
                            }
                            if (!isHubConnected) {
                                Button(
                                    enabled = !pairingBusy,
                                    onClick = {
                                        if (hubTokenInput.isNotBlank()) {
                                            mediaIntegration.connectToHub(hubUrlInput, hubTokenInput)
                                        } else {
                                            scope.launch { pairAndSaveHub() }
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text(
                                        if (pairingBusy) "Pareando..." else "Conectar Agora",
                                        fontSize = 10.sp
                                    )
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { mediaIntegration.disconnect() },
                                    border = BorderStroke(1.dp, Color(0x66EF4444)),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                                    modifier = Modifier.height(28.dp)
                                ) {
                                    Text("Desconectar", color = Color(0xFFF87171), fontSize = 10.sp)
                                }
                            }
                        }
                    }

                    Text(
                        text = "Perfil Automático: HTTP_STREAM · 720×1280 Mobile · 60fps · Loop ON",
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xFF10B981),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0x1410B981))
                            .border(1.dp, Color(0x3310B981), RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                    )

                    Text("Fonte de Mídia", fontSize = 11.sp, color = colors.onSurfaceVariant)
                    if (hubSources.isEmpty()) {
                        Text(
                            text = if (isHubConnected) {
                                "Nenhuma fonte publicada no DARK HUB. Publique no Media Studio ou via API."
                            } else {
                                "Conecte para sincronizar fontes do DARK HUB."
                            },
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariant
                        )
                    } else {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            hubSources.forEach { src ->
                                val isSel = selectedSource?.id == src.id
                                if (isSel) {
                                    Button(
                                        onClick = { selectedTxSourceId = src.id },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text("${src.name} (${src.fps}fps)", fontSize = 10.sp, maxLines = 1)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { selectedTxSourceId = src.id },
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        modifier = Modifier.height(30.dp)
                                    ) {
                                        Text(src.name, fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Forçar câmera virtual como primária", fontSize = 12.sp, color = colors.onSurface)
                            Text(
                                text = when {
                                    !virtualCamEnabled -> "Câmera virtual desativada (nativa ativa)"
                                    forceVirtualCamPrimary && activeHubSession != null -> "Forçada: ${activeHubSession!!.sourceName} ao vivo"
                                    forceVirtualCamPrimary -> "Forçada em Standby (nativa em 2º plano)"
                                    else -> "Câmera nativa pode ser selecionada"
                                },
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace,
                                color = if (virtualCamEnabled && forceVirtualCamPrimary) Color(0xFFA78BFA) else colors.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = virtualCamEnabled && forceVirtualCamPrimary,
                            onCheckedChange = { checked ->
                                if (checked) {
                                    mediaIntegration.setVirtualCameraEnabled(true)
                                    mediaIntegration.setForceVirtualCameraPrimary(true)
                                } else {
                                    mediaIntegration.setForceVirtualCameraPrimary(false)
                                }
                            }
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (activeHubSession == null) {
                            Button(
                                enabled = isHubConnected && selectedSource != null,
                                onClick = {
                                    selectedSource?.let { src ->
                                        scope.launch {
                                            mediaIntegration.selectAndStartSession(
                                                source = src,
                                                protocol = selectedTxProtocol,
                                                loop = txLoopEnabled,
                                                resolutionPreset = selectedTxResolution,
                                                fps = selectedTxFps
                                            )
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Ativar na Câmera Virtual", fontSize = 11.sp)
                            }
                        } else {
                            if (!activeHubSession!!.mediaType.equals("IMAGE", ignoreCase = true)) {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            if (activeHubSession?.state == "PAUSED") {
                                                mediaIntegration.resumeActiveSession()
                                            } else {
                                                mediaIntegration.pauseActiveSession()
                                            }
                                        }
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        if (activeHubSession?.state == "PAUSED") "Retomar" else "Pausar",
                                        fontSize = 11.sp
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = { scope.launch { mediaIntegration.endActiveSession() } },
                                border = BorderStroke(1.dp, Color(0x66EF4444)),
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Encerrar", color = Color(0xFFF87171), fontSize = 11.sp)
                            }
                        }
                    }

                    TextButton(
                        onClick = { showAdvancedTxConfig = !showAdvancedTxConfig },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier = Modifier.height(28.dp)
                    ) {
                        Text(
                            if (showAdvancedTxConfig) "Ocultar ajustes avançados" else "Ajustes avançados (Protocolo / Resolução / FPS)",
                            fontSize = 10.sp
                        )
                    }

                    if (showAdvancedTxConfig) {
                        Text("Protocolo", fontSize = 11.sp, color = colors.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf("HTTP_STREAM", "WEBRTC", "MEDIA_STREAM").forEach { proto ->
                                val isSel = selectedTxProtocol == proto
                                if (isSel) {
                                    Button(
                                        onClick = { selectedTxProtocol = proto },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text(proto.substringBefore("_"), fontSize = 10.sp, maxLines = 1)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { selectedTxProtocol = proto },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text(proto.substringBefore("_"), fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                        }

                        Text("Resolução", fontSize = 11.sp, color = colors.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(
                                "ORIGINAL" to "Orig.",
                                "1920x1080" to "1080p",
                                "1280x720" to "720p",
                                "854x480" to "480p"
                            ).forEach { (preset, label) ->
                                val isSel = selectedTxResolution == preset
                                if (isSel) {
                                    Button(
                                        onClick = { selectedTxResolution = preset },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text(label, fontSize = 10.sp, maxLines = 1)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { selectedTxResolution = preset },
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text(label, fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                        }

                        Text("Taxa de Quadros (FPS)", fontSize = 11.sp, color = colors.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            listOf(30, 60, 120).forEach { fpsOpt ->
                                val isSel = selectedTxFps == fpsOpt
                                if (isSel) {
                                    Button(
                                        onClick = { selectedTxFps = fpsOpt },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text("$fpsOpt fps", fontSize = 10.sp, maxLines = 1)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { selectedTxFps = fpsOpt },
                                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                        modifier = Modifier.weight(1f).height(30.dp)
                                    ) {
                                        Text("$fpsOpt fps", fontSize = 10.sp, maxLines = 1)
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("Loop contínuo na transmissão", fontSize = 12.sp, color = colors.onSurface)
                            Switch(checked = txLoopEnabled, onCheckedChange = { txLoopEnabled = it })
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            WebViewEngine.clearBrowserData(activeWebView)
                            scope.launch { dao.clearHistory() }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Limpar Dados", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            showMenuSheet = false
                            navigateBrowserUrl(hubUrlInput)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("DARK HUB Web", fontSize = 11.sp)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !updateCheckBusy,
                        onClick = {
                            scope.launch {
                                updateCheckBusy = true
                                val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(hubUrlInput)
                                mediaIntegration.checkForAppUpdate(cleanUrl, BuildConfig.VERSION_CODE)
                                    .onSuccess { rel ->
                                        updateStatusText = if (rel != null) {
                                            "Atualização disponível: v${rel.versionName}"
                                        } else {
                                            "App v${BuildConfig.VERSION_NAME} atualizado."
                                        }
                                    }
                                    .onFailure { err ->
                                        updateStatusText = err.message
                                    }
                                updateCheckBusy = false
                            }
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            if (updateCheckBusy) "Verificando..." else "Atualizar App (v${BuildConfig.VERSION_NAME})",
                            fontSize = 11.sp
                        )
                    }
                    availableRelease?.let { rel ->
                        Button(
                            onClick = { startNetworkApkUpdate(rel.apkUrl, rel.versionName) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Baixar v${rel.versionName}", fontSize = 11.sp)
                        }
                    }
                }

                Text(
                    "Favoritos (${bookmarks.size}) · Histórico (${history.size}) · Downloads (${downloads.size})",
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariant
                )

                bookmarks.take(6).forEach { bm ->
                    Text(
                        text = "${bm.title} — ${bm.url}",
                        fontSize = 11.sp,
                        color = colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .border(1.dp, colors.outline, RoundedCornerShape(6.dp))
                            .clickable {
                                showMenuSheet = false
                                navigateBrowserUrl(bm.url)
                            }
                            .padding(horizontal = 10.dp, vertical = 8.dp)
                    )
                }

                history.take(4).forEach { h ->
                    Text(
                        text = "${h.title} — ${h.url}",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .border(1.dp, colors.outline, RoundedCornerShape(6.dp))
                            .clickable {
                                showMenuSheet = false
                                navigateBrowserUrl(h.url)
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }

    // Runtime Permissions & Isolated CameraX Engine Diagnostics Sheet
    if (showPermissionsSheet) {
        val snap = remember(activeWebView, bridgeState) {
            val provider = activeWebView?.let { WebViewEngine.getWebViewProviderVersion(it) } ?: "System WebView"
            diagnostics.collectSnapshot(provider)
        }
        ModalBottomSheet(
            onDismissRequest = {
                cameraEngine.stopPreview()
                cameraPreviewActive = false
                showPermissionsSheet = false
            },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = colors.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "Permissões, Câmera Física (CameraX) e Diagnóstico",
                    color = colors.onSurface,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Engine: ${snap.webViewProvider}",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
                val hasLocPerm = remember(permRefreshTick, showPermissionsSheet) {
                    permissionManager.hasLocationPermission()
                }
                val gpsActive = remember(permRefreshTick, showPermissionsSheet) {
                    permissionManager.isSystemLocationEnabled()
                }
                val hasCamPerm = remember(permRefreshTick, showPermissionsSheet) {
                    permissionManager.hasAndroidPermission(Manifest.permission.CAMERA)
                }
                val hasMicPerm = remember(permRefreshTick, showPermissionsSheet) {
                    permissionManager.hasAndroidPermission(Manifest.permission.RECORD_AUDIO)
                }
                Text(
                    "Câmera: $hasCamPerm · Áudio: $hasMicPerm",
                    fontSize = 12.sp,
                    color = colors.onSurface
                )
                Text(
                    "Localização (App): ${if (hasLocPerm) "CONCEDIDA" else "PENDENTE"} · GPS (Sistema): ${if (gpsActive) "ATIVO" else "DESLIGADO"}",
                    fontSize = 12.sp,
                    color = if (hasLocPerm && gpsActive) Color(0xFF10B981) else Color(0xFFF59E0B)
                )
                Text(
                    "Cookies primários, cookies de terceiros e localStorage: ATIVOS",
                    fontSize = 11.sp,
                    color = Color(0xFF10B981)
                )
                Text(
                    "Câmeras físicas detectadas: ${snap.physicalCameras.size} (${snap.physicalCameras.joinToString { "${it.cameraId}:${it.lensFacing}" }})",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
                Text(
                    "Uploads usam o Seletor Nativo do Android (sem permissão ampla de galeria).",
                    fontSize = 11.sp,
                    color = Color(0xFF10B981)
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { requestCorePermissions() }, modifier = Modifier.weight(1f)) {
                        Text("Solicitar Permissões", fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = {
                            cameraPreviewActive = !cameraPreviewActive
                            if (!cameraPreviewActive) cameraEngine.stopPreview()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(if (cameraPreviewActive) "Parar Câmera" else "Testar CameraX", fontSize = 11.sp)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { openLocationSettings() }, modifier = Modifier.weight(1f)) {
                        Text("Abrir GPS / Localização", fontSize = 11.sp)
                    }
                    OutlinedButton(onClick = { openAppSettings() }, modifier = Modifier.weight(1f)) {
                        Text("Configurações do App", fontSize = 11.sp)
                    }
                }

                if (cameraPreviewActive) {
                    AndroidView(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        factory = { ctx ->
                            PreviewView(ctx).also { pv ->
                                cameraEngine.startPreview(lifecycleOwner, pv)
                            }
                        }
                    )
                }

                if (sitePermissions.isNotEmpty()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "Permissões salvas por site (${sitePermissions.size})",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = colors.onSurface
                        )
                        TextButton(
                            onClick = {
                                scope.launch { permissionManager.clearAllSitePermissions() }
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            modifier = Modifier.height(26.dp)
                        ) {
                            Text("Resetar todas", fontSize = 11.sp, color = Color(0xFFF87171))
                        }
                    }
                }

                sitePermissions.forEach { sp ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .border(1.dp, colors.outline, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = sp.origin,
                                fontSize = 11.sp,
                                color = colors.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${PermissionManager.formatPermissionLabel(sp.permission)}: ${if (sp.granted) "CONCEDIDA" else "BLOQUEADA"}",
                                fontSize = 10.sp,
                                color = if (sp.granted) Color(0xFF10B981) else Color(0xFFF87171)
                            )
                        }
                        IconButton(
                            onClick = {
                                scope.launch {
                                    permissionManager.removeSitePermission(sp.origin, sp.permission)
                                }
                            },
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "Remover regra do site",
                                tint = colors.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun ChromeQuickAction(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.4f),
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            fontSize = 10.sp,
            color = if (enabled) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.4f),
            maxLines = 1
        )
    }
}

@Composable
private fun ChromeMenuRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = colors.onSurface,
            modifier = Modifier.size(18.dp)
        )
        Text(text = label, fontSize = 13.sp, color = colors.onSurface)
    }
}
