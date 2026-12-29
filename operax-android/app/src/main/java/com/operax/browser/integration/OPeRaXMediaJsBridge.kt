package com.operax.browser.integration

import android.Manifest
import android.webkit.JavascriptInterface
import com.operax.browser.permissions.PermissionManager
import com.operax.browser.service.MediaProjectionService
import org.json.JSONArray
import org.json.JSONObject

/**
 * Exposes user-authorized DARK HUB virtual camera, MediaProjectionService state,
 * and integration state to WebView pages via @JavascriptInterface so third-party
 * websites inside OPeRaX consume the processed DARK HUB stream via getUserMedia().
 */
class OPeRaXMediaJsBridge(
    private val mediaIntegration: MediaIntegrationManager,
    private val permissionManager: PermissionManager? = null,
    private val onRequestNativeCameraPermission: ((origin: String) -> Unit)? = null
) {
    @JavascriptInterface
    fun getBridgeState(): String {
        return mediaIntegration.connectionState.value.name
    }

    @JavascriptInterface
    fun hasAndroidCameraPermission(): Boolean {
        return permissionManager?.hasAndroidPermission(Manifest.permission.CAMERA) ?: false
    }

    @JavascriptInterface
    fun hasNativeCameraPermission(origin: String): Boolean {
        val pm = permissionManager ?: return false
        return pm.hasCameraPermissionForOrigin(origin)
    }

    @JavascriptInterface
    fun getNativeCameraPermissionState(origin: String): String {
        val pm = permissionManager ?: return "prompt"
        return pm.getCameraPermissionState(origin)
    }

    @JavascriptInterface
    fun requestNativeCameraPermission(origin: String) {
        onRequestNativeCameraPermission?.invoke(PermissionManager.normalizeOrigin(origin))
    }

    @JavascriptInterface
    fun notifyProjectionFrameRendered() {
        MediaProjectionService.recordInjectedFrame()
    }

    @JavascriptInterface
    fun getAuthorizedSourcesJson(): String {
        val arr = JSONArray()
        for (src in mediaIntegration.sources.value) {
            arr.put(
                JSONObject().apply {
                    put("id", src.id)
                    put("name", src.name)
                    put("mediaType", src.mediaType)
                    put("resolution", src.resolution)
                    put("fps", src.fps)
                    put("state", src.state)
                    put("outputUrl", src.outputUrl)
                }
            )
        }
        return arr.toString()
    }

    @JavascriptInterface
    fun getActiveSessionJson(): String {
        val session = mediaIntegration.activeSession.value ?: return "{}"
        return JSONObject().apply {
            put("sessionId", session.sessionId)
            put("sourceId", session.sourceId)
            put("sourceName", session.sourceName)
            put("mediaType", session.mediaType)
            put("resolution", session.resolution)
            put("fps", session.fps)
            put("streamUrl", session.streamUrl)
            put("state", session.state)
        }.toString()
    }

    @JavascriptInterface
    fun getActiveImageDataUrl(): String {
        return mediaIntegration.getActiveImageDataUrl()
    }

    @JavascriptInterface
    fun getVideoFrameDataUrl(elapsedMs: Long): String {
        return mediaIntegration.getVideoFrameDataUrl(elapsedMs)
    }

    @JavascriptInterface
    fun getCachedStreamMetaJson(): String {
        return mediaIntegration.getCachedStreamMetaJson()
    }

    @JavascriptInterface
    fun getCachedStreamChunkBase64(offset: Long, length: Int): String {
        return mediaIntegration.getCachedStreamChunkBase64(offset, length)
    }

    @JavascriptInterface
    fun getVirtualCameraConfigJson(): String {
        val enabled = mediaIntegration.virtualCameraEnabled.value
        val forcePrimary = mediaIntegration.forceVirtualCameraPrimary.value
        val hideNative = mediaIntegration.hideNativeCameras.value
        val session = mediaIntegration.activeSession.value
        val projState = MediaProjectionService.serviceState.value

        val parts = session?.resolution?.split("x")
        val rawW = parts?.getOrNull(0)?.toIntOrNull()?.takeIf { it > 0 } ?: 720
        val rawH = parts?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1280
        val studioObj = runCatching {
            JSONObject(session?.studioConfigJson?.ifBlank { "{}" } ?: "{}")
        }.getOrElse { JSONObject() }

        return JSONObject().apply {
            put("enabled", enabled)
            put("forcePrimary", forcePrimary)
            put("asDefault", forcePrimary)
            put("hideNativeCameras", hideNative)
            put("hasSession", session != null)
            put("sessionId", session?.sessionId ?: "")
            put("sourceId", session?.sourceId ?: "")
            put("sourceName", session?.sourceName ?: "")
            put("mediaType", session?.mediaType ?: "IMAGE")
            put("hasCachedImage", mediaIntegration.getActiveImageDataUrl().isNotBlank())
            put("width", rawW)
            put("height", rawH)
            put("fps", (session?.fps ?: 30).coerceIn(24, 60))
            put("loop", session?.loop ?: true)
            put("isPaused", session?.state == "PAUSED")
            put("streamUrl", session?.streamUrl ?: "")
            put("projectionServiceRunning", projState.isRunning)
            put("projectionMode", projState.mode.name)
            put("projectionFramesInjected", projState.framesInjected)
            put("studio", studioObj)
        }.toString()
    }
}
