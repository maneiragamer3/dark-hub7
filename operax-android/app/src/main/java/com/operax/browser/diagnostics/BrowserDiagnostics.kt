package com.operax.browser.diagnostics

import com.operax.browser.integration.BridgeConnectionState
import com.operax.browser.camera.CameraEngine
import com.operax.browser.camera.PhysicalCameraInfo
import com.operax.browser.integration.MediaIntegrationManager

data class BrowserDiagnosticSnapshot(
    val webViewProvider: String,
    val bridgeState: BridgeConnectionState,
    val availableHubSourcesCount: Int,
    val activeHubSessionId: String?,
    val physicalCameras: List<PhysicalCameraInfo>
)

class BrowserDiagnostics(
    private val cameraEngine: CameraEngine,
    private val mediaIntegrationManager: MediaIntegrationManager
) {
    fun collectSnapshot(webViewProvider: String): BrowserDiagnosticSnapshot {
        return BrowserDiagnosticSnapshot(
            webViewProvider = webViewProvider,
            bridgeState = mediaIntegrationManager.connectionState.value,
            availableHubSourcesCount = mediaIntegrationManager.sources.value.size,
            activeHubSessionId = mediaIntegrationManager.activeSession.value?.sessionId,
            physicalCameras = runCatching { cameraEngine.enumeratePhysicalCameras() }.getOrDefault(emptyList())
        )
    }
}
