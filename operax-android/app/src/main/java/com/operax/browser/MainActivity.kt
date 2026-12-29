package com.operax.browser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import com.operax.browser.integration.DarkBridgeClient
import com.operax.browser.camera.CameraEngine
import com.operax.browser.core.TabManager
import com.operax.browser.diagnostics.BrowserDiagnostics
import com.operax.browser.integration.MediaIntegrationManager
import com.operax.browser.permissions.PermissionManager
import com.operax.browser.storage.OPeRaXDatabase
import com.operax.browser.ui.BrowserScreen
import com.operax.browser.ui.OPeRaXTheme
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    private lateinit var bridgeClient: DarkBridgeClient
    private lateinit var cameraEngine: CameraEngine
    private val pendingExternalUrl = MutableStateFlow<String?>(null)

    private fun extractHttpUrl(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_VIEW) return null
        val data = intent.dataString?.trim() ?: return null
        return if (data.startsWith("https://", ignoreCase = true) ||
            data.startsWith("http://", ignoreCase = true)
        ) {
            data
        } else {
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        if (BuildConfig.DEBUG) {
            runCatching { WebView.setWebContentsDebuggingEnabled(true) }
        }

        val prefs = getSharedPreferences("operax_prefs", Context.MODE_PRIVATE)
        val initialDark = prefs.getBoolean("dark_theme", true)
        val chromeDarkScrim = android.graphics.Color.rgb(0x20, 0x21, 0x24)
        val chromeLightScrim = android.graphics.Color.rgb(0xE8, 0xEA, 0xED)

        enableEdgeToEdge(
            statusBarStyle = if (initialDark) {
                SystemBarStyle.dark(chromeDarkScrim)
            } else {
                SystemBarStyle.light(android.graphics.Color.WHITE, chromeLightScrim)
            },
            navigationBarStyle = if (initialDark) {
                SystemBarStyle.dark(chromeDarkScrim)
            } else {
                SystemBarStyle.light(android.graphics.Color.WHITE, chromeLightScrim)
            }
        )

        super.onCreate(savedInstanceState)

        pendingExternalUrl.value = extractHttpUrl(intent)

        val vcamPrefs = getSharedPreferences("operax_vcam_prefs", Context.MODE_PRIVATE)

        val db = OPeRaXDatabase.getInstance(this)
        val dao = db.dao()
        val tabManager = TabManager()
        val permissionManager = PermissionManager(this, dao)
        cameraEngine = CameraEngine(this)
        bridgeClient = DarkBridgeClient(lifecycleScope)
        val mediaIntegration = MediaIntegrationManager(bridgeClient, lifecycleScope, vcamPrefs, cacheDir)
        val diagnostics = BrowserDiagnostics(cameraEngine, mediaIntegration)

        setContent {
            var isDarkTheme by remember { mutableStateOf(initialDark) }

            SideEffect {
                enableEdgeToEdge(
                    statusBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(chromeDarkScrim)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.WHITE, chromeLightScrim)
                    },
                    navigationBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(chromeDarkScrim)
                    } else {
                        SystemBarStyle.light(android.graphics.Color.WHITE, chromeLightScrim)
                    }
                )
            }

            OPeRaXTheme(darkTheme = isDarkTheme) {
                BrowserScreen(
                    tabManager = tabManager,
                    dao = dao,
                    permissionManager = permissionManager,
                    cameraEngine = cameraEngine,
                    mediaIntegration = mediaIntegration,
                    diagnostics = diagnostics,
                    defaultHubUrl = "https://dark-hub-bridge.onrender.com",
                    isDarkTheme = isDarkTheme,
                    onToggleTheme = { nextDark ->
                        isDarkTheme = nextDark
                        prefs.edit().putBoolean("dark_theme", nextDark).apply()
                    },
                    externalUrlFlow = pendingExternalUrl,
                    onExternalUrlConsumed = { pendingExternalUrl.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractHttpUrl(intent)?.let { url ->
            pendingExternalUrl.value = url
        }
    }

    override fun onPause() {
        runCatching { CookieManager.getInstance().flush() }
        super.onPause()
    }

    override fun onStop() {
        runCatching { CookieManager.getInstance().flush() }
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { CookieManager.getInstance().flush() }
        if (::cameraEngine.isInitialized) {
            cameraEngine.stopPreview()
        }
        if (::bridgeClient.isInitialized) {
            bridgeClient.shutdown()
        }
        com.operax.browser.service.MediaProjectionService.stop(this)
    }
}
