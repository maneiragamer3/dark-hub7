package com.operax.browser.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.webkit.GeolocationPermissions
import android.webkit.PermissionRequest
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.operax.browser.storage.OPeRaXDao
import com.operax.browser.storage.SitePermissionEntity
import kotlinx.coroutines.flow.Flow

import java.util.concurrent.ConcurrentHashMap

enum class WebMediaPermission(val resourceKey: String, val androidManifestPermission: String?) {
    CAMERA(PermissionRequest.RESOURCE_VIDEO_CAPTURE, Manifest.permission.CAMERA),
    MICROPHONE(PermissionRequest.RESOURCE_AUDIO_CAPTURE, Manifest.permission.RECORD_AUDIO),
    PROTECTED_MEDIA(PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID, null)
}

class PermissionManager(
    private val context: Context,
    private val dao: OPeRaXDao
) {
    private val decisionCache = ConcurrentHashMap<String, Boolean>()

    fun observeSitePermissions(): Flow<List<SitePermissionEntity>> = dao.observeSitePermissions()

    fun hasAndroidPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    fun hasLocationPermission(): Boolean {
        return hasAndroidPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasAndroidPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    }

    fun isSystemLocationEnabled(): Boolean {
        return runCatching {
            val mgr = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            mgr != null && LocationManagerCompat.isLocationEnabled(mgr)
        }.getOrDefault(false)
    }

    fun hasCachedSitePermission(origin: String, permission: String): Boolean {
        val normOrigin = normalizeOrigin(origin)
        return decisionCache["$normOrigin::$permission"] == true
    }

    suspend fun preloadSitePermissions() {
        runCatching {
            val saved = dao.getAllSitePermissions()
            for (entity in saved) {
                decisionCache[entity.originAndPermission] = entity.granted
            }
        }
    }

    fun getCameraPermissionState(origin: String): String {
        val normOrigin = normalizeOrigin(origin)
        val hasOsCamera = hasAndroidPermission(Manifest.permission.CAMERA)
        val siteDecision = decisionCache["$normOrigin::${PermissionRequest.RESOURCE_VIDEO_CAPTURE}"]
        return when {
            siteDecision == false -> "denied"
            hasOsCamera && siteDecision == true -> "granted"
            else -> "prompt"
        }
    }

    fun hasCameraPermissionForOrigin(origin: String): Boolean {
        return getCameraPermissionState(origin) == "granted"
    }

    suspend fun evaluateWebRequest(origin: String, resources: Array<String>): Map<String, Boolean> {
        val normOrigin = normalizeOrigin(origin)
        val result = mutableMapOf<String, Boolean>()
        for (res in resources) {
            val mapped = WebMediaPermission.entries.find { it.resourceKey == res }
            val androidOk = mapped?.androidManifestPermission?.let { hasAndroidPermission(it) } ?: true
            val siteRule = dao.getSitePermission(normOrigin, res)
            if (siteRule != null) {
                decisionCache["$normOrigin::$res"] = siteRule.granted
            }
            result[res] = androidOk && (siteRule?.granted ?: false)
        }
        return result
    }

    suspend fun getSitePermissionDecision(origin: String, permission: String): Boolean? {
        val normOrigin = normalizeOrigin(origin)
        val key = "$normOrigin::$permission"
        val entity = dao.getSitePermission(normOrigin, permission)
        if (entity != null) {
            decisionCache[key] = entity.granted
        }
        return entity?.granted
    }

    suspend fun setSitePermission(origin: String, permission: String, granted: Boolean) {
        val normOrigin = normalizeOrigin(origin)
        val key = "$normOrigin::$permission"
        decisionCache[key] = granted
        dao.upsertSitePermission(
            SitePermissionEntity(
                originAndPermission = key,
                origin = normOrigin,
                permission = permission,
                granted = granted,
                updatedAt = System.currentTimeMillis()
            )
        )
        if (permission == GEOLOCATION_PERMISSION) {
            runCatching {
                if (granted) {
                    GeolocationPermissions.getInstance().allow(normOrigin)
                } else {
                    GeolocationPermissions.getInstance().clear(normOrigin)
                }
            }
        }
    }

    suspend fun removeSitePermission(origin: String, permission: String) {
        val normOrigin = normalizeOrigin(origin)
        val key = "$normOrigin::$permission"
        decisionCache.remove(key)
        dao.deleteSitePermission(key)
        if (permission == GEOLOCATION_PERMISSION) {
            runCatching {
                GeolocationPermissions.getInstance().clear(normOrigin)
            }
        }
    }

    suspend fun clearAllSitePermissions() {
        decisionCache.clear()
        dao.clearSitePermissions()
        runCatching {
            GeolocationPermissions.getInstance().clearAll()
        }
    }

    companion object {
        const val GEOLOCATION_PERMISSION = "GEOLOCATION"

        fun normalizeOrigin(rawOrigin: String): String {
            val trimmed = rawOrigin.trim().trimEnd('/')
            return if (trimmed.isBlank()) "https://operax.local" else trimmed
        }

        fun formatPermissionLabel(permission: String): String {
            return when (permission) {
                GEOLOCATION_PERMISSION -> "Localização"
                PermissionRequest.RESOURCE_VIDEO_CAPTURE -> "Câmera"
                PermissionRequest.RESOURCE_AUDIO_CAPTURE -> "Microfone"
                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID -> "Mídia protegida"
                PermissionRequest.RESOURCE_MIDI_SYSEX -> "Dispositivos MIDI"
                else -> permission
            }
        }
    }
}
