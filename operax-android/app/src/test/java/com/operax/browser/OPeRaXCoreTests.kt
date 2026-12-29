package com.operax.browser

import com.operax.browser.integration.BridgeEventKind
import com.operax.browser.integration.DarkBridgeClient
import com.operax.browser.integration.MediaIntegrationManager
import com.operax.browser.core.TabManager
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OPeRaXCoreTests {
    @Test
    fun tabManager_creates_selects_and_closes_tabs_safely() {
        val manager = TabManager()
        assertEquals(1, manager.tabs.value.size)
        assertEquals("operax://home", manager.activeTab()?.url)

        val priv = manager.createTab("https://example.org", isPrivate = true)
        assertEquals(2, manager.tabs.value.size)
        assertEquals(priv.id, manager.activeTabId.value)
        assertTrue(manager.activeTab()?.isPrivate == true)

        manager.closeTab(priv.id)
        assertEquals(1, manager.tabs.value.size)
    }

    @Test
    fun normalizeUrl_formats_domains_and_queries() {
        assertEquals("operax://home", TabManager.normalizeUrl(""))
        assertEquals("operax://lab", TabManager.normalizeUrl("operax://lab"))
        assertEquals("https://darkhub.local", TabManager.normalizeUrl("darkhub.local"))
        assertEquals("http://10.0.2.2:3000", TabManager.normalizeUrl("http://10.0.2.2:3000"))
        assertTrue(TabManager.normalizeUrl("operax media test").startsWith("https://www.google.com/search?q="))
    }

    @Test
    fun darkBridgeClient_validates_tokens_and_urls() {
        assertTrue(DarkBridgeClient.isValidPairingToken("dkb_1234567890abcdef"))
        assertFalse(DarkBridgeClient.isValidPairingToken("invalid_token"))
        assertFalse(DarkBridgeClient.isValidPairingToken("dkb_short"))
        assertFalse(DarkBridgeClient.isValidPairingToken("dkb_123456 7890abcdef"))

        assertTrue(DarkBridgeClient.isValidEndpointUrl("https://hub.example.com"))
        assertTrue(DarkBridgeClient.isValidEndpointUrl("http://10.0.2.2:3000"))
        assertFalse(DarkBridgeClient.isValidEndpointUrl("ftp://hub.example.com"))

        assertEquals(
            "wss://hub.example.com/ws/bridge",
            DarkBridgeClient.buildWebSocketUri("https://hub.example.com/")
        )
        assertEquals(
            "ws://10.0.2.2:3000/ws/bridge",
            DarkBridgeClient.buildWebSocketUri("http://10.0.2.2:3000")
        )
        assertEquals(
            "https://hub.example.com",
            DarkBridgeClient.normalizeHubBaseUrl("hub.example.com/api/v1/")
        )
        assertTrue(
            DarkBridgeClient.describeHttpFailure(
                "https://ais-pre-test.us-east5.run.app",
                404,
                null,
                "text/html",
                "<html>404</html>"
            ).contains("404")
        )
    }

    @Test
    fun darkBridgeClient_parses_valid_json_packets_and_rejects_malformed() {
        val raw = """
            {
              "id": "evt_01",
              "protocolVersion": "1.0",
              "type": "source:available",
              "timestamp": "2026-11-28T05:00:00Z",
              "sourceId": "src_abc",
              "payload": { "ready": true }
            }
        """.trimIndent()

        val parsed = DarkBridgeClient.parseBridgePacket(raw)
        assertNotNull(parsed)
        assertEquals("source:available", parsed?.type)
        assertEquals(BridgeEventKind.SOURCE_AVAILABLE, parsed?.eventKind)
        assertEquals("src_abc", parsed?.sourceId)
        assertTrue(parsed?.payload?.optBoolean("ready") == true)

        assertNull(DarkBridgeClient.parseBridgePacket("{invalid-json"))
        assertNull(DarkBridgeClient.parseBridgePacket("""{"id":"1"}"""))
    }

    @Test
    fun darkBridgeClient_processes_heartbeat_sync_and_error_packets() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = DarkBridgeClient(scope = scope, autoReconnect = false)

        val pong = client.processIncomingMessage("""{"id":"p1","type":"heartbeat:pong","payload":{}}""")
        assertNotNull(pong)
        assertNotNull(client.lastHeartbeatEpochMs.value)

        val sync = client.processIncomingMessage("""{"id":"s1","type":"state:sync","payload":{"sources":[]}}""")
        assertNotNull(sync)
        assertNotNull(client.lastStateSyncEpochMs.value)

        val err = client.processIncomingMessage("""{"id":"e1","type":"bridge:error","payload":{"error":"Token expired"}}""")
        assertNotNull(err)
        assertEquals("Token expired", client.lastError.value)

        client.shutdown()
    }

    @Test
    fun mediaIntegration_parses_app_release_manifest_correctly() {
        val validJson = JSONObject(
            """
            {
              "versionCode": 2,
              "versionName": "1.1.0",
              "apkUrl": "https://github.com/user/operax-android/releases/latest/download/operax-android-release.apk",
              "notes": "Correção de rede",
              "updatedAt": "2026-11-30T12:00:00Z"
            }
            """.trimIndent()
        )
        val parsed = MediaIntegrationManager.parseAppRelease(validJson)
        assertNotNull(parsed)
        assertEquals(2, parsed?.versionCode)
        assertEquals("1.1.0", parsed?.versionName)
        assertTrue(parsed?.apkUrl?.endsWith(".apk") == true)

        assertNull(MediaIntegrationManager.parseAppRelease(JSONObject("""{"versionCode":0,"versionName":""}""")))
    }

    @Test
    fun virtualCamera_defaults_and_shim_contract_are_valid() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = DarkBridgeClient(scope = scope, autoReconnect = false)
        val manager = MediaIntegrationManager(client, scope)

        assertTrue(manager.virtualCameraEnabled.value)
        assertTrue(manager.forceVirtualCameraPrimary.value)
        assertFalse(manager.hideNativeCameras.value)

        manager.setVirtualCameraEnabled(false)
        manager.setForceVirtualCameraPrimary(false)
        manager.setHideNativeCameras(true)
        assertFalse(manager.virtualCameraEnabled.value)
        assertFalse(manager.forceVirtualCameraPrimary.value)
        assertTrue(manager.hideNativeCameras.value)

        assertEquals("/__operax_virtual_cam__/stream", com.operax.browser.core.VirtualCameraShim.STREAM_PATH_SUFFIX)
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("8f4c2a91e0b73d5519c46a82f0e3b71d4c9a2e6f1805b3d7a92c4e61f0b83d25"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("camera2 1, facing front"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("mobileRealism"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("forcePrimary"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("enumerateDevices"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("getUserMedia"))
        assertTrue(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("getActiveImageDataUrl"))
        assertFalse(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("DARK HUB VIRTUAL CAMERA"))
        assertFalse(com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT.contains("data-operax-vcam"))

        com.operax.browser.service.MediaProjectionService.recordInjectedFrame()
        assertTrue(com.operax.browser.service.MediaProjectionService.serviceState.value.framesInjected >= 0L)

        client.shutdown()
    }

    @Test
    fun mediaIntegration_picks_up_api_started_session_and_session_started_packet() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = DarkBridgeClient(scope = scope, autoReconnect = false)
        val manager = MediaIntegrationManager(client, scope)
        manager.connectToHub("https://dark-hub-bridge.onrender.com", "dkb_1234567890abcdef")

        client.processIncomingMessage(
            """
            {
              "id": "sync_1",
              "protocolVersion": "1.0",
              "type": "state:sync",
              "payload": {
                "sources": [
                  {
                    "id": "src_api_1",
                    "name": "Foto Studio",
                    "mediaType": "IMAGE",
                    "resolutionWidth": 720,
                    "resolutionHeight": 1280,
                    "fps": 30,
                    "state": "ACTIVE",
                    "outputUrl": "/api/v1/output/src_api_1/stream"
                  }
                ],
                "sessions": [
                  {
                    "id": "sess_api_1",
                    "sourceId": "src_api_1",
                    "clientName": "API External Caller",
                    "protocol": "HTTP_STREAM",
                    "loop": true,
                    "state": "ACTIVE"
                  }
                ]
              }
            }
            """.trimIndent()
        )
        // Allow shared flow emission
        Thread.sleep(50)

        assertEquals(1, manager.sources.value.size)
        assertNotNull(manager.activeSession.value)
        assertEquals("sess_api_1", manager.activeSession.value?.sessionId)
        assertEquals("src_api_1", manager.activeSession.value?.sourceId)

        client.shutdown()
    }

    @Test
    fun webViewEngine_builds_clean_chrome_mobile_ua_and_tab_supports_desktop_mode() {
        val rawWebViewUa =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36 OPeRaX/1.1"
        val clean = com.operax.browser.core.WebViewEngine.buildCleanChromeMobileUa(rawWebViewUa)
        assertFalse(clean.contains("; wv)"))
        assertFalse(clean.contains("Version/4.0"))
        assertFalse(clean.contains("OPeRaX/"))
        assertTrue(clean.contains("Chrome/131.0.6778.135 Mobile Safari/537.36"))

        val manager = TabManager()
        val tabId = manager.activeTab()?.id!!
        assertFalse(manager.activeTab()?.isDesktopMode == true)
        manager.updateTab(tabId) { it.copy(isDesktopMode = true) }
        assertTrue(manager.activeTab()?.isDesktopMode == true)
    }

    @Test
    fun virtualCamera_supports_30fps_raf_and_banking_kyc_pipeline() {
        val script = com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT
        assertTrue(script.contains("requestAnimationFrame"))
        assertTrue(script.contains("requestVideoFrameCallback"))
        assertFalse(script.contains("desynchronized: true"))
        assertFalse(script.contains("contain:strict"))
        assertTrue(script.contains("applyConstraints"))
        assertTrue(script.contains("getVideoFrameDataUrl"))
        assertTrue(script.contains("getCachedStreamMetaJson"))
        assertTrue(script.contains("attachShadow({ mode: 'closed' })"))
        assertTrue(script.contains("z-index:2147483646"))
        assertTrue(script.contains("__operax_vcam_studio"))
        assertTrue(script.contains("broadcastStudioToChildFrames"))
        assertTrue(script.contains("ensureConfigReady(false)"))

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val client = DarkBridgeClient(scope = scope, autoReconnect = false)
        val manager = MediaIntegrationManager(client, scope)
        val bridge = com.operax.browser.integration.OPeRaXMediaJsBridge(manager)
        val cfgJson = JSONObject(bridge.getVirtualCameraConfigJson())
        assertEquals(30, cfgJson.optInt("fps"))
        client.shutdown()
    }

    @Test
    fun permissionManager_normalizes_origins_and_formats_geolocation_labels() {
        assertEquals(
            "https://ecode.daycoval.com.br",
            com.operax.browser.permissions.PermissionManager.normalizeOrigin("https://ecode.daycoval.com.br/")
        )
        assertEquals(
            "https://operax.local",
            com.operax.browser.permissions.PermissionManager.normalizeOrigin("   ")
        )
        assertEquals(
            "Localização",
            com.operax.browser.permissions.PermissionManager.formatPermissionLabel(
                com.operax.browser.permissions.PermissionManager.GEOLOCATION_PERMISSION
            )
        )
    }

    @Test
    fun webViewEngine_normalizes_file_chooser_mime_types() {
        assertEquals(
            "*/*",
            com.operax.browser.core.WebViewEngine.resolveFileChooserMimeType(arrayOf(""))
        )
        assertEquals(
            "image/*",
            com.operax.browser.core.WebViewEngine.resolveFileChooserMimeType(arrayOf(".jpg,.png"))
        )
        assertEquals(
            "application/pdf",
            com.operax.browser.core.WebViewEngine.resolveFileChooserMimeType(arrayOf(".pdf"))
        )
        assertEquals(
            "*/*",
            com.operax.browser.core.WebViewEngine.resolveFileChooserMimeType(arrayOf("image/jpeg,application/pdf"))
        )
        assertEquals(
            "image/*",
            com.operax.browser.core.WebViewEngine.resolveFileChooserMimeType(arrayOf("image/jpeg", "image/webp"))
        )
    }

    @Test
    fun virtualCamera_supports_kyc_borderless_liveness_permission_and_live_transport() {
        val script = com.operax.browser.core.VirtualCameraShim.DOCUMENT_START_SCRIPT
        assertTrue(script.contains("isStrictKycHost"))
        assertTrue(script.contains("detectContentCropRect"))
        assertTrue(script.contains("enforceConsumerVideoCover"))
        assertTrue(script.contains("requestNativeCameraPermission"))
        assertTrue(script.contains("__operaxNotifyCameraPermission"))
        assertTrue(script.contains("playbackPaused"))
        assertTrue(script.contains("playbackLoop"))
        assertTrue(script.contains("seekSeq"))
        assertTrue(script.contains("frameRate: { min: 1, max: 60 }"))
        assertFalse(script.contains("if (st.freezeFrame && hasPaintedRealContent) return;"))
    }
}
