package com.operax.browser.integration

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class HubMediaSource(
    val id: String,
    val name: String,
    val mediaType: String,
    val resolution: String,
    val fps: Int,
    val state: String,
    val outputUrl: String,
    val studioConfigJson: String = "{}",
    val activeSessionId: String? = null
)

data class HubSessionInfo(
    val sessionId: String,
    val sourceId: String,
    val sourceName: String,
    val mediaType: String,
    val resolution: String,
    val fps: Int,
    val streamUrl: String,
    val protocol: String = "HTTP_STREAM",
    val loop: Boolean = true,
    val state: String = "ACTIVE",
    val studioConfigJson: String = "{}"
)

data class AppReleaseInfo(
    val versionCode: Int,
    val versionName: String,
    val apkUrl: String,
    val notes: String,
    val updatedAt: String
)

data class CachedLocalStream(
    val sourceId: String,
    val file: File,
    val mimeType: String,
    val sizeBytes: Long
)

data class LocalStreamSlice(
    val mimeType: String,
    val statusCode: Int,
    val totalLength: Long,
    val rangeStart: Long,
    val rangeEnd: Long,
    val stream: InputStream
)

private class BoundedRafInputStream(
    file: File,
    startOffset: Long,
    private var remaining: Long
) : InputStream() {
    private val raf = RandomAccessFile(file, "r").apply {
        seek(startOffset)
    }

    override fun read(): Int {
        if (remaining <= 0L) return -1
        val b = raf.read()
        if (b >= 0) remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        val toRead = minOf(len.toLong(), remaining).toInt()
        val n = raf.read(b, off, toRead)
        if (n > 0) remaining -= n
        return n
    }

    override fun close() {
        runCatching { raf.close() }
    }
}

/**
 * Coordinates authorized DARK HUB media sources and sessions via DarkBridgeClient.
 * Completely independent from CameraEngine.
 */
class MediaIntegrationManager(
    private val bridgeClient: DarkBridgeClient,
    private val scope: CoroutineScope,
    private val prefs: SharedPreferences? = null,
    private val cacheDir: File? = null
) {
    val connectionState: StateFlow<BridgeConnectionState> = bridgeClient.connectionState
    val lastHeartbeatEpochMs: StateFlow<Long?> = bridgeClient.lastHeartbeatEpochMs

    private val _sources = MutableStateFlow<List<HubMediaSource>>(emptyList())
    val sources: StateFlow<List<HubMediaSource>> = _sources.asStateFlow()

    private val _activeSession = MutableStateFlow<HubSessionInfo?>(null)
    val activeSession: StateFlow<HubSessionInfo?> = _activeSession.asStateFlow()

    private val _studioConfigUpdates = MutableSharedFlow<String>(
        replay = 1,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val studioConfigUpdates: SharedFlow<String> = _studioConfigUpdates.asSharedFlow()

    private val _integrationError = MutableStateFlow<String?>(null)
    val integrationError: StateFlow<String?> = _integrationError.asStateFlow()

    private val _clientId = MutableStateFlow<String?>(null)
    val clientId: StateFlow<String?> = _clientId.asStateFlow()

    private val _availableRelease = MutableStateFlow<AppReleaseInfo?>(null)
    val availableRelease: StateFlow<AppReleaseInfo?> = _availableRelease.asStateFlow()

    private val _latestCredentials = MutableStateFlow<Pair<String, String>?>(null)
    val latestCredentials: StateFlow<Pair<String, String>?> = _latestCredentials.asStateFlow()

    private val _virtualCameraEnabled = MutableStateFlow(
        prefs?.getBoolean(KEY_VCAM_ENABLED, true) ?: true
    )
    val virtualCameraEnabled: StateFlow<Boolean> = _virtualCameraEnabled.asStateFlow()

    private val _forceVirtualCameraPrimary = MutableStateFlow(
        prefs?.getBoolean(KEY_VCAM_FORCE_PRIMARY, true) ?: true
    )
    val forceVirtualCameraPrimary: StateFlow<Boolean> = _forceVirtualCameraPrimary.asStateFlow()
    val virtualCameraAsDefault: StateFlow<Boolean> = _forceVirtualCameraPrimary.asStateFlow()

    private val _hideNativeCameras = MutableStateFlow(
        prefs?.getBoolean(KEY_VCAM_HIDE_NATIVE, false) ?: false
    )
    val hideNativeCameras: StateFlow<Boolean> = _hideNativeCameras.asStateFlow()

    private var hubBaseUrl: String = ""
    @Volatile
    private var installedVersionCode: Int = 1

    @Volatile
    private var manualDisconnect: Boolean = false

    @Volatile
    private var lastAutoRePairEpochMs: Long = 0L

    @Volatile
    private var cachedImageDataUrl: Pair<String, String>? = null

    @Volatile
    private var cachedLocalStream: CachedLocalStream? = null

    @Volatile
    private var latestVideoFrame: Pair<String, String>? = null

    @Volatile
    private var requestedVideoPositionMs: Long = 0L

    @Volatile
    private var lastVideoFrameRequestEpochMs: Long = 0L

    private val decodedVideoFrameCache = ConcurrentHashMap<Int, String>()
    @Volatile
    private var decodedVideoCacheSourceId: String = ""
    @Volatile
    private var cachedVideoDurationMs: Long = 10_000L
    @Volatile
    private var cachedVideoFps: Double = 30.0
    @Volatile
    private var cachedVideoLoop: Boolean = true

    private var syncJob: Job? = null
    private var prefetchJob: Job? = null
    private var videoDecodeJob: Job? = null
    private val videoDecodeStarting = AtomicBoolean(false)

    init {
        scope.launch {
            bridgeClient.lastError.collect { err ->
                if (!err.isNullOrBlank()) {
                    _integrationError.value = err
                }
            }
        }
        scope.launch {
            bridgeClient.connectionState.collect { state ->
                when (state) {
                    BridgeConnectionState.CONNECTED -> {
                        refreshHubStateNow()
                    }
                    BridgeConnectionState.UNAUTHORIZED -> {
                        val now = System.currentTimeMillis()
                        if (!manualDisconnect &&
                            hubBaseUrl.isNotBlank() &&
                            now - lastAutoRePairEpochMs > 15_000L
                        ) {
                            lastAutoRePairEpochMs = now
                            scope.launch {
                                val paired = pairAndConnect(hubBaseUrl, "OPeRaX Android")
                                paired.onSuccess { newToken ->
                                    _latestCredentials.value = hubBaseUrl to newToken
                                }
                            }
                        }
                    }
                    else -> Unit
                }
            }
        }
        scope.launch {
            bridgeClient.events.collect { packet ->
                if (!packet.clientId.isNullOrBlank()) {
                    _clientId.value = packet.clientId
                }
                when (packet.type) {
                    "state:sync" -> {
                        val arr = packet.payload.optJSONArray("sources")
                        if (arr != null) {
                            _sources.value = parseSources(arr)
                        }
                        val sessArr = packet.payload.optJSONArray("sessions")
                        if (sessArr != null) {
                            syncSessionFromArray(sessArr)
                        }
                    }
                    "source:available", "config:updated" -> {
                        val srcObj = packet.payload.optJSONObject("source")
                        if (srcObj != null) {
                            val parsed = parseSource(srcObj)
                            upsertSource(parsed)
                            val active = _activeSession.value
                            val isStudioLive = packet.payload.optBoolean("studioLive", false)
                            if (active != null && active.sourceId == parsed.id) {
                                val nextState = when (parsed.state) {
                                    "PAUSED" -> "PAUSED"
                                    "ACTIVE" -> "ACTIVE"
                                    else -> active.state
                                }
                                val nextStreamUrl = if (parsed.outputUrl.isNotBlank()) {
                                    resolveStreamUrl(parsed.outputUrl)
                                } else {
                                    active.streamUrl
                                }
                                val updated = active.copy(
                                    sourceName = parsed.name,
                                    mediaType = parsed.mediaType,
                                    resolution = parsed.resolution,
                                    fps = parsed.fps,
                                    streamUrl = nextStreamUrl,
                                    state = nextState,
                                    studioConfigJson = parsed.studioConfigJson
                                )
                                _activeSession.value = updated
                                if (isStudioLive || updated.studioConfigJson != active.studioConfigJson) {
                                    _studioConfigUpdates.tryEmit(updated.studioConfigJson)
                                }
                                if (!isStudioLive) {
                                    val isImg = updated.mediaType.equals("IMAGE", ignoreCase = true)
                                    val needsMedia = active.sourceId != updated.sourceId ||
                                        active.streamUrl != updated.streamUrl ||
                                        (isImg && cachedImageDataUrl?.first != updated.sourceId) ||
                                        (!isImg && cachedLocalStream?.sourceId != updated.sourceId)
                                    if (needsMedia) {
                                        prefetchActiveImageIfNeeded(updated)
                                    }
                                }
                            } else if (active == null && !parsed.activeSessionId.isNullOrBlank() &&
                                (parsed.state == "ACTIVE" || parsed.state == "PAUSED")
                            ) {
                                val rawOutput = parsed.outputUrl.ifBlank { "/api/v1/output/${parsed.id}/stream" }
                                val bound = HubSessionInfo(
                                    sessionId = parsed.activeSessionId,
                                    sourceId = parsed.id,
                                    sourceName = parsed.name,
                                    mediaType = parsed.mediaType,
                                    resolution = parsed.resolution,
                                    fps = parsed.fps,
                                    streamUrl = resolveStreamUrl(rawOutput),
                                    state = parsed.state,
                                    studioConfigJson = parsed.studioConfigJson
                                )
                                _activeSession.value = bound
                                _studioConfigUpdates.tryEmit(bound.studioConfigJson)
                                prefetchActiveImageIfNeeded(bound)
                            }
                        }
                        val releaseObj = packet.payload.optJSONObject("release")
                        if (packet.type == "config:updated" && releaseObj != null) {
                            val parsedRelease = parseAppRelease(releaseObj)
                            if (parsedRelease != null &&
                                parsedRelease.versionCode > installedVersionCode &&
                                parsedRelease.apkUrl.isNotBlank()
                            ) {
                                _availableRelease.value = parsedRelease
                            } else {
                                _availableRelease.value = null
                            }
                        }
                    }
                    "session:started" -> {
                        val srcObj = packet.payload.optJSONObject("source")
                        val parsedSource = if (srcObj != null) {
                            parseSource(srcObj).also { upsertSource(it) }
                        } else {
                            null
                        }
                        val sessObj = packet.payload.optJSONObject("session")
                        val sid = sessObj?.optString("id")?.ifBlank { null } ?: packet.sessionId
                        val srcId = sessObj?.optString("sourceId")?.ifBlank { null }
                            ?: parsedSource?.id
                            ?: packet.sourceId

                        if (!sid.isNullOrBlank() && !srcId.isNullOrBlank()) {
                            val src = parsedSource ?: _sources.value.find { it.id == srcId }
                            val rawOutputUrl = src?.outputUrl?.ifBlank { null }
                                ?: packet.payload.optString("outputUrl").ifBlank { null }
                                ?: "/api/v1/output/$srcId/stream"
                            val inferredType = src?.mediaType
                                ?: sessObj?.optString("mediaType")?.ifBlank { null }
                                ?: packet.payload.optString("mediaType").ifBlank { null }
                                ?: "IMAGE"
                            val nextSession = HubSessionInfo(
                                sessionId = sid,
                                sourceId = srcId,
                                sourceName = src?.name ?: "DARK HUB Media",
                                mediaType = inferredType,
                                resolution = src?.resolution ?: "720x1280",
                                fps = src?.fps ?: 30,
                                streamUrl = resolveStreamUrl(rawOutputUrl),
                                protocol = sessObj?.optString("protocol", "HTTP_STREAM") ?: "HTTP_STREAM",
                                loop = sessObj?.optBoolean("loop", true) ?: true,
                                state = sessObj?.optString("state", "ACTIVE") ?: "ACTIVE",
                                studioConfigJson = src?.studioConfigJson ?: "{}"
                            )
                            _activeSession.value = nextSession
                            _studioConfigUpdates.tryEmit(nextSession.studioConfigJson)
                            if (src != null) {
                                prefetchActiveImageIfNeeded(nextSession, forceRefresh = true)
                            } else {
                                refreshHubStateNow()
                            }
                        } else {
                            refreshHubStateNow()
                        }
                    }
                    "session:paused" -> {
                        val current = _activeSession.value
                        if (current != null && packet.sessionId == current.sessionId) {
                            _activeSession.value = current.copy(state = "PAUSED")
                        }
                    }
                    "session:resumed" -> {
                        val current = _activeSession.value
                        if (current != null && packet.sessionId == current.sessionId) {
                            _activeSession.value = current.copy(state = "ACTIVE")
                        }
                    }
                    "source:closed" -> {
                        val closedId = packet.sourceId
                        if (closedId != null) {
                            _sources.value = _sources.value.filterNot { it.id == closedId }
                            if (_activeSession.value?.sourceId == closedId) {
                                _activeSession.value = null
                                cachedImageDataUrl = null
                                clearVideoFrameState()
                            }
                        }
                    }
                    "session:ended" -> {
                        if (packet.sessionId == _activeSession.value?.sessionId) {
                            _activeSession.value = null
                            cachedImageDataUrl = null
                            clearVideoFrameState()
                            refreshHubStateNow()
                        }
                    }
                    "bridge:error" -> {
                        _integrationError.value = packet.payload.optString("error")
                    }
                }
            }
        }
    }

    fun connectToHub(baseUrl: String, token: String) {
        manualDisconnect = false
        hubBaseUrl = DarkBridgeClient.normalizeHubBaseUrl(baseUrl)
        _integrationError.value = null
        bridgeClient.connect(hubBaseUrl, token)
    }

    suspend fun testHubHealth(baseUrl: String): Result<String> {
        val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(baseUrl)
        return bridgeClient.checkHealth(cleanUrl).onFailure { err ->
            _integrationError.value = err.message
        }.onSuccess {
            _integrationError.value = null
        }
    }

    suspend fun checkForAppUpdate(baseUrl: String, currentVersionCode: Int): Result<AppReleaseInfo?> {
        installedVersionCode = currentVersionCode
        val cleanUrl = DarkBridgeClient.normalizeHubBaseUrl(baseUrl)
        return bridgeClient.fetchLatestAppRelease(cleanUrl).mapCatching { body ->
            val root = JSONObject(body)
            val relObj = root.optJSONObject("release") ?: return@mapCatching null
            val parsed = parseAppRelease(relObj) ?: return@mapCatching null
            if (parsed.versionCode > currentVersionCode && parsed.apkUrl.isNotBlank()) {
                _availableRelease.value = parsed
                parsed
            } else {
                _availableRelease.value = null
                null
            }
        }
    }

    suspend fun pairAndConnect(baseUrl: String, clientName: String = "OPeRaX Android"): Result<String> {
        manualDisconnect = false
        hubBaseUrl = DarkBridgeClient.normalizeHubBaseUrl(baseUrl)
        _integrationError.value = null
        val res = bridgeClient.pairClient(hubBaseUrl, clientName)
        return res.map { (token, cid) ->
            if (cid.isNotBlank()) _clientId.value = cid
            bridgeClient.connect(hubBaseUrl, token, forceReconnect = true)
            token
        }.onFailure { err ->
            _integrationError.value = err.message
        }
    }

    fun requestSync() {
        bridgeClient.requestStateSync()
        refreshHubStateNow()
    }

    fun refreshHubStateNow() {
        if (hubBaseUrl.isBlank()) return
        syncJob?.cancel()
        syncJob = scope.launch {
            bridgeClient.fetchSources().onSuccess { body ->
                val arr = runCatching { JSONObject(body).optJSONArray("sources") }.getOrNull()
                if (arr != null) {
                    val parsedList = parseSources(arr)
                    _sources.value = parsedList
                    val active = _activeSession.value
                    if (active != null) {
                        val matchingSrc = parsedList.find { it.id == active.sourceId }
                        if (matchingSrc != null) {
                            val updated = active.copy(
                                sourceName = matchingSrc.name,
                                mediaType = matchingSrc.mediaType,
                                resolution = matchingSrc.resolution,
                                fps = matchingSrc.fps,
                                streamUrl = if (matchingSrc.outputUrl.isNotBlank()) resolveStreamUrl(matchingSrc.outputUrl) else active.streamUrl,
                                studioConfigJson = matchingSrc.studioConfigJson
                            )
                            _activeSession.value = updated
                            if (updated.studioConfigJson != active.studioConfigJson) {
                                _studioConfigUpdates.tryEmit(updated.studioConfigJson)
                            }
                            prefetchActiveImageIfNeeded(updated)
                        }
                    }
                }
            }
            bridgeClient.fetchSessions().onSuccess { body ->
                val sessArr = runCatching { JSONObject(body).optJSONArray("sessions") }.getOrNull()
                if (sessArr != null) {
                    syncSessionFromArray(sessArr)
                }
            }
        }
    }

    suspend fun selectAndStartSession(
        source: HubMediaSource,
        protocol: String = "HTTP_STREAM",
        loop: Boolean = true,
        resolutionPreset: String = "ORIGINAL",
        fps: Int = source.fps
    ) {
        var effectiveSource = source
        if (resolutionPreset != "ORIGINAL" || fps != source.fps) {
            val parts = resolutionPreset.split("x")
            val reqW = parts.getOrNull(0)?.toIntOrNull()
            val reqH = parts.getOrNull(1)?.toIntOrNull()
            val patchRes = bridgeClient.patchSourceConfig(source.id, reqW, reqH, fps)
            patchRes.onSuccess { body ->
                val patchedObj = JSONObject(body).optJSONObject("source")
                if (patchedObj != null) {
                    effectiveSource = parseSource(patchedObj)
                    upsertSource(effectiveSource)
                }
            }
        }

        bridgeClient.sendEvent("source:selected", sourceId = effectiveSource.id)
        val res = bridgeClient.startSession(
            sourceId = effectiveSource.id,
            protocol = protocol,
            loop = loop,
            clientId = _clientId.value
        )
        res.onSuccess { body ->
            val sessionObj = JSONObject(body).getJSONObject("session")
            val started = HubSessionInfo(
                sessionId = sessionObj.getString("id"),
                sourceId = effectiveSource.id,
                sourceName = effectiveSource.name,
                mediaType = effectiveSource.mediaType,
                resolution = effectiveSource.resolution,
                fps = effectiveSource.fps,
                streamUrl = resolveStreamUrl(effectiveSource.outputUrl),
                protocol = protocol,
                loop = loop,
                state = sessionObj.optString("state", "ACTIVE"),
                studioConfigJson = effectiveSource.studioConfigJson
            )
            _activeSession.value = started
            _studioConfigUpdates.tryEmit(started.studioConfigJson)
            prefetchActiveImageIfNeeded(started, forceRefresh = true)
            _integrationError.value = null
        }.onFailure { err ->
            _integrationError.value = err.message
        }
    }

    suspend fun pauseActiveSession() {
        val current = _activeSession.value ?: return
        bridgeClient.pauseSession(current.sessionId)
            .onSuccess { _activeSession.value = current.copy(state = "PAUSED") }
            .onFailure { _integrationError.value = it.message }
    }

    suspend fun resumeActiveSession() {
        val current = _activeSession.value ?: return
        bridgeClient.resumeSession(current.sessionId)
            .onSuccess { _activeSession.value = current.copy(state = "ACTIVE") }
            .onFailure { _integrationError.value = it.message }
    }

    suspend fun endActiveSession() {
        val current = _activeSession.value ?: return
        bridgeClient.endSession(current.sessionId)
        _activeSession.value = null
        cachedImageDataUrl = null
        clearVideoFrameState()
    }

    fun setVirtualCameraEnabled(enabled: Boolean) {
        _virtualCameraEnabled.value = enabled
        prefs?.edit()?.putBoolean(KEY_VCAM_ENABLED, enabled)?.apply()
    }

    fun setForceVirtualCameraPrimary(forcePrimary: Boolean) {
        _forceVirtualCameraPrimary.value = forcePrimary
        prefs?.edit()?.putBoolean(KEY_VCAM_FORCE_PRIMARY, forcePrimary)?.apply()
    }

    fun setVirtualCameraAsDefault(asDefault: Boolean) {
        setForceVirtualCameraPrimary(asDefault)
    }

    fun setHideNativeCameras(hide: Boolean) {
        _hideNativeCameras.value = hide
        prefs?.edit()?.putBoolean(KEY_VCAM_HIDE_NATIVE, hide)?.apply()
    }

    fun getActiveImageDataUrl(): String {
        val session = _activeSession.value ?: return ""
        if (!session.mediaType.equals("IMAGE", ignoreCase = true)) return ""
        val cached = cachedImageDataUrl ?: return ""
        return if (cached.first == session.sourceId) cached.second else ""
    }

    fun getVideoFrameDataUrl(elapsedMs: Long): String {
        val session = _activeSession.value ?: return ""
        if (session.mediaType.equals("IMAGE", ignoreCase = true)) {
            return getActiveImageDataUrl()
        }
        val sourceId = session.sourceId
        val clampedElapsed = elapsedMs.coerceAtLeast(0L)
        requestedVideoPositionMs = clampedElapsed
        lastVideoFrameRequestEpochMs = System.currentTimeMillis()
        ensureVideoFrameDecodeLoop(sourceId, session.loop)

        if (decodedVideoCacheSourceId == sourceId && decodedVideoFrameCache.isNotEmpty()) {
            val dur = cachedVideoDurationMs.coerceAtLeast(100L)
            val posMs = if (cachedVideoLoop) (clampedElapsed % dur) else clampedElapsed.coerceAtMost(dur)
            val fps = cachedVideoFps.coerceIn(10.0, 60.0)
            val targetIdx = ((posMs / 1000.0) * fps).toInt().coerceAtLeast(0)
            val direct = decodedVideoFrameCache[targetIdx]
            if (!direct.isNullOrBlank()) {
                return direct
            }
            for (delta in 1..3) {
                val nearPrev = decodedVideoFrameCache[(targetIdx - delta).coerceAtLeast(0)]
                if (!nearPrev.isNullOrBlank()) return nearPrev
            }
        }

        val cached = latestVideoFrame ?: return ""
        return if (cached.first == sourceId) cached.second else ""
    }

    fun getCachedStreamMetaJson(): String {
        val session = _activeSession.value
        val cached = cachedLocalStream
        val targetSourceId = session?.sourceId
        val available = _virtualCameraEnabled.value &&
            cached != null &&
            targetSourceId != null &&
            cached.sourceId == targetSourceId &&
            cached.file.exists() &&
            cached.file.length() > 0L
        return JSONObject().apply {
            put("available", available)
            put("sourceId", if (available) cached!!.sourceId else "")
            put("mimeType", if (available) cached!!.mimeType else "video/mp4")
            put("sizeBytes", if (available) cached!!.file.length() else 0L)
        }.toString()
    }

    fun getCachedStreamChunkBase64(offset: Long, maxBytes: Int): String {
        if (!_virtualCameraEnabled.value) return ""
        val session = _activeSession.value ?: return ""
        val cached = cachedLocalStream ?: return ""
        if (cached.sourceId != session.sourceId || !cached.file.exists()) return ""
        val total = cached.file.length()
        if (offset < 0L || offset >= total) return ""
        val safeLen = maxBytes.coerceIn(1, 512 * 1024)
        val toRead = minOf(safeLen.toLong(), total - offset).toInt()
        if (toRead <= 0) return ""
        return runCatching {
            val buf = ByteArray(toRead)
            var totalRead = 0
            RandomAccessFile(cached.file, "r").use { raf ->
                raf.seek(offset)
                while (totalRead < toRead) {
                    val n = raf.read(buf, totalRead, toRead - totalRead)
                    if (n <= 0) break
                    totalRead += n
                }
            }
            if (totalRead <= 0) ""
            else Base64.getEncoder().encodeToString(
                if (totalRead == toRead) buf else buf.copyOf(totalRead)
            )
        }.getOrDefault("")
    }

    fun getCachedLocalStreamFile(sourceId: String): File? {
        val cached = cachedLocalStream ?: return null
        return if (cached.sourceId == sourceId && cached.file.exists() && cached.file.length() > 0L) {
            cached.file
        } else {
            null
        }
    }

    fun openCachedVirtualCamStream(
        rangeHeader: String?,
        requestedSourceId: String? = null
    ): LocalStreamSlice? {
        if (!_virtualCameraEnabled.value) return null
        val targetSourceId = requestedSourceId?.takeIf { it.isNotBlank() } ?: _activeSession.value?.sourceId
        val cached = cachedLocalStream ?: return null
        if (targetSourceId == null || cached.sourceId != targetSourceId) return null
        if (!cached.file.exists()) return null
        val total = cached.file.length()
        if (total <= 0L) return null

        var start = 0L
        var end = total - 1L
        var isPartial = false

        val cleanRange = rangeHeader?.trim().orEmpty()
        if (cleanRange.startsWith("bytes=", ignoreCase = true)) {
            val spec = cleanRange.substring(6).substringBefore(",").trim()
            val dashIdx = spec.indexOf('-')
            if (dashIdx >= 0) {
                val left = spec.substring(0, dashIdx).trim()
                val right = spec.substring(dashIdx + 1).trim()
                if (left.isEmpty() && right.isNotEmpty()) {
                    val suffix = right.toLongOrNull()?.coerceAtLeast(1L) ?: 0L
                    start = (total - suffix).coerceAtLeast(0L)
                    end = total - 1L
                    isPartial = true
                } else {
                    val parsedStart = left.toLongOrNull() ?: 0L
                    val parsedEnd = right.toLongOrNull() ?: (total - 1L)
                    start = parsedStart.coerceIn(0L, total - 1L)
                    end = parsedEnd.coerceIn(start, total - 1L)
                    isPartial = true
                }
            }
        }

        val sliceLen = (end - start + 1L).coerceAtLeast(1L)
        return LocalStreamSlice(
            mimeType = cached.mimeType,
            statusCode = if (isPartial) 206 else 200,
            totalLength = total,
            rangeStart = start,
            rangeEnd = end,
            stream = BufferedInputStream(BoundedRafInputStream(cached.file, start, sliceLen), 65536)
        )
    }

    fun executeVirtualCamStreamRequest(
        rangeHeader: String?,
        requestedSourceId: String? = null
    ): okhttp3.Response? {
        if (!_virtualCameraEnabled.value) return null
        val targetUrl = _activeSession.value?.streamUrl?.takeIf { it.isNotBlank() }
            ?: requestedSourceId?.takeIf { it.isNotBlank() }?.let { resolveStreamUrl("/api/v1/output/$it/stream") }
            ?: return null
        return bridgeClient.openProxyStream(targetUrl, rangeHeader)
    }

    fun disconnect() {
        manualDisconnect = true
        syncJob?.cancel()
        prefetchJob?.cancel()
        cachedImageDataUrl = null
        clearVideoFrameState()
        _activeSession.value = null
        _clientId.value = null
        bridgeClient.disconnect()
    }

    private fun clearVideoFrameState() {
        videoDecodeJob?.cancel()
        videoDecodeJob = null
        latestVideoFrame = null
        decodedVideoFrameCache.clear()
        decodedVideoCacheSourceId = ""
        videoDecodeStarting.set(false)
    }

    private fun encodeBitmapAsFastJpegDataUrl(bmp: Bitmap, maxDim: Int, quality: Int): String {
        val maxCurr = maxOf(bmp.width, bmp.height)
        val scaled = if (maxCurr > maxDim && maxDim > 0) {
            val scale = maxDim.toFloat() / maxCurr.toFloat()
            val nw = (bmp.width * scale).toInt().coerceAtLeast(2)
            val nh = (bmp.height * scale).toInt().coerceAtLeast(2)
            Bitmap.createScaledBitmap(bmp, nw, nh, true)
        } else {
            bmp
        }
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (scaled !== bmp) {
            scaled.recycle()
        }
        val outBytes = baos.toByteArray()
        if (outBytes.isEmpty()) return ""
        return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(outBytes)
    }

    private fun buildFastImageDataUrl(rawBytes: ByteArray, fallbackMime: String): String {
        val downscaled = runCatching {
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
            val origW = boundsOpts.outWidth
            val origH = boundsOpts.outHeight
            if (origW <= 0 || origH <= 0) return@runCatching null

            var inSample = 1
            val maxTarget = 1280
            while ((origW / inSample) > maxTarget * 2 || (origH / inSample) > maxTarget * 2) {
                inSample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = inSample }
            val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
                ?: return@runCatching null
            try {
                encodeBitmapAsFastJpegDataUrl(decoded, maxTarget, 88)
            } finally {
                decoded.recycle()
            }
        }.getOrNull()

        if (!downscaled.isNullOrBlank()) return downscaled
        if (rawBytes.size <= 512 * 1024) {
            return "data:$fallbackMime;base64," + Base64.getEncoder().encodeToString(rawBytes)
        }
        return ""
    }

    private fun ensureVideoFrameDecodeLoop(sourceId: String, loop: Boolean) {
        if (videoDecodeJob?.isActive == true && decodedVideoCacheSourceId == sourceId) return
        val cachedFile = getCachedLocalStreamFile(sourceId) ?: return
        if (!videoDecodeStarting.compareAndSet(false, true)) return

        videoDecodeJob?.cancel()
        videoDecodeJob = scope.launch(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(cachedFile.absolutePath)
                val durationMs = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceAtLeast(100L)
                    ?: 10_000L
                val totalFrameCount = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                        ?.toIntOrNull()
                        ?.takeIf { it > 1 }
                        ?: 0
                } else {
                    0
                }

                val inferredFps = if (totalFrameCount > 1) {
                    (totalFrameCount.toDouble() * 1000.0 / durationMs.toDouble()).coerceIn(10.0, 60.0)
                } else {
                    (_activeSession.value?.fps ?: 30).toDouble().coerceIn(15.0, 30.0)
                }

                if (decodedVideoCacheSourceId != sourceId) {
                    decodedVideoFrameCache.clear()
                    decodedVideoCacheSourceId = sourceId
                }
                cachedVideoDurationMs = durationMs
                cachedVideoFps = inferredFps
                cachedVideoLoop = loop

                var lastLegacyBucketMs = -1L

                while (isActive) {
                    val activeSess = _activeSession.value ?: break
                    if (activeSess.sourceId != sourceId) break
                    if (System.currentTimeMillis() - lastVideoFrameRequestEpochMs > 4000L) break

                    val rawPos = requestedVideoPositionMs
                    val posMs = if (loop && durationMs > 0L) {
                        rawPos % durationMs
                    } else {
                        rawPos.coerceAtMost(durationMs)
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && totalFrameCount > 1) {
                        val currentIdx = ((posMs / 1000.0) * inferredFps)
                            .toInt()
                            .coerceIn(0, totalFrameCount - 1)

                        // Look ahead sequentially so batch decode avoids repeated random keyframe seeks
                        var missingStartIdx = -1
                        for (offset in 0..8) {
                            val probeIdx = (currentIdx + offset) % totalFrameCount
                            if (!decodedVideoFrameCache.containsKey(probeIdx)) {
                                missingStartIdx = probeIdx
                                break
                            }
                        }

                        if (missingStartIdx >= 0) {
                            val remainingInClip = totalFrameCount - missingStartIdx
                            val batchSize = minOf(10, remainingInClip).coerceAtLeast(1)
                            val frames = runCatching {
                                retriever.getFramesAtIndex(missingStartIdx, batchSize)
                            }.getOrNull()

                            if (!frames.isNullOrEmpty()) {
                                frames.forEachIndexed { idxOffset, bmp ->
                                    runCatching {
                                        val dataUrl = encodeBitmapAsFastJpegDataUrl(bmp, 480, 76)
                                        if (dataUrl.isNotBlank()) {
                                            val fIdx = missingStartIdx + idxOffset
                                            decodedVideoFrameCache[fIdx] = dataUrl
                                            if (fIdx == currentIdx || latestVideoFrame == null) {
                                                latestVideoFrame = sourceId to dataUrl
                                            }
                                        }
                                    }
                                    runCatching { bmp.recycle() }
                                }
                                // Keep cache bounded (~60 frames around playhead)
                                if (decodedVideoFrameCache.size > 64) {
                                    val pruneKeys = decodedVideoFrameCache.keys.filter { k ->
                                        val forwardDist = if (k >= currentIdx) k - currentIdx else (totalFrameCount - currentIdx) + k
                                        forwardDist > 48
                                    }
                                    pruneKeys.forEach { decodedVideoFrameCache.remove(it) }
                                }
                            } else {
                                delay(24L)
                            }
                        } else {
                            decodedVideoFrameCache[currentIdx]?.let { latestVideoFrame = sourceId to it }
                            delay(24L)
                        }
                    } else {
                        val bucketMs = (posMs / 33L) * 33L
                        if (bucketMs != lastLegacyBucketMs) {
                            lastLegacyBucketMs = bucketMs
                            val frameBmp = runCatching {
                                retriever.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST)
                                    ?: retriever.getFrameAtTime(bucketMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                            }.getOrNull()

                            if (frameBmp != null) {
                                try {
                                    val dataUrl = encodeBitmapAsFastJpegDataUrl(frameBmp, 480, 76)
                                    if (dataUrl.isNotBlank()) {
                                        latestVideoFrame = sourceId to dataUrl
                                    }
                                } finally {
                                    frameBmp.recycle()
                                }
                            }
                        }
                        delay(28L)
                    }
                }
            } catch (_: Throwable) {
                // Keep silent fallback
            } finally {
                runCatching { retriever.release() }
                videoDecodeStarting.set(false)
            }
        }
    }

    private fun prewarmFirstVideoFrame(sourceId: String, file: File) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            val frameBmp = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST)
            if (frameBmp != null) {
                try {
                    val dataUrl = encodeBitmapAsFastJpegDataUrl(frameBmp, 640, 78)
                    if (dataUrl.isNotBlank()) {
                        latestVideoFrame = sourceId to dataUrl
                    }
                } finally {
                    frameBmp.recycle()
                }
            }
        } catch (_: Throwable) {
            // Ignored on unsupported codecs or JVM tests
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun resolveStreamUrl(outputUrl: String): String {
        return if (outputUrl.startsWith("http://") || outputUrl.startsWith("https://")) {
            outputUrl
        } else {
            "$hubBaseUrl$outputUrl"
        }
    }

    private fun upsertSource(parsed: HubMediaSource) {
        val exists = _sources.value.any { it.id == parsed.id }
        _sources.value = if (exists) {
            _sources.value.map { if (it.id == parsed.id) parsed else it }
        } else {
            listOf(parsed) + _sources.value
        }
    }

    private fun prefetchActiveImageIfNeeded(session: HubSessionInfo?, forceRefresh: Boolean = false) {
        if (session == null) return
        val streamUrl = session.streamUrl
        val sourceId = session.sourceId
        if (!DarkBridgeClient.isValidEndpointUrl(streamUrl)) return

        val isImage = session.mediaType.equals("IMAGE", ignoreCase = true)
        if (!isImage && cachedImageDataUrl?.first == sourceId) {
            cachedImageDataUrl = null
        }

        val hasImageMem = !forceRefresh &&
            cachedImageDataUrl?.first == sourceId &&
            cachedImageDataUrl?.second?.isNotBlank() == true
        val hasLocalDisk = !forceRefresh &&
            cachedLocalStream?.sourceId == sourceId &&
            cachedLocalStream?.file?.exists() == true

        if ((isImage && hasImageMem) || (!isImage && hasLocalDisk)) {
            return
        }

        prefetchJob?.cancel()
        prefetchJob = scope.launch(Dispatchers.IO) {
            if (isImage) {
                clearVideoFrameState()
                val result = bridgeClient.fetchBinaryBytes(streamUrl) ?: return@launch
                val (bytes, mime) = result
                val fastDataUrl = buildFastImageDataUrl(bytes, mime)
                if (fastDataUrl.isNotBlank()) {
                    cachedImageDataUrl = sourceId to fastDataUrl
                }
                if (cacheDir != null) {
                    val outFile = File(cacheDir, "operax_vcam/$sourceId.bin")
                    runCatching {
                        outFile.parentFile?.mkdirs()
                        outFile.writeBytes(bytes)
                        cachedLocalStream = CachedLocalStream(sourceId, outFile, mime, outFile.length())
                    }
                }
            } else if (cacheDir != null) {
                val outFile = File(cacheDir, "operax_vcam/$sourceId.bin")
                val mime = bridgeClient.downloadToFile(streamUrl, outFile)
                if (mime != null && outFile.exists() && outFile.length() > 0L) {
                    cachedLocalStream = CachedLocalStream(sourceId, outFile, mime, outFile.length())
                    prewarmFirstVideoFrame(sourceId, outFile)
                }
            }
        }
    }

    private fun syncSessionFromArray(sessArr: JSONArray) {
        val currentId = _activeSession.value?.sessionId
        val myCid = _clientId.value
        var matched: JSONObject? = null
        var firstNonEnded: JSONObject? = null
        for (i in 0 until sessArr.length()) {
            val item = sessArr.getJSONObject(i)
            val state = item.optString("state")
            if (state == "ENDED") continue
            if (firstNonEnded == null) {
                firstNonEnded = item
            }
            val sid = item.optString("id")
            val cid = item.optString("clientId")
            val cname = item.optString("clientName")
            if ((currentId != null && sid == currentId) ||
                (!myCid.isNullOrBlank() && cid == myCid) ||
                cname.startsWith("OPeRaX", ignoreCase = true)
            ) {
                matched = item
                break
            }
        }
        val chosen = matched ?: firstNonEnded
        if (chosen != null) {
            val srcId = chosen.optString("sourceId")
            val src = _sources.value.find { it.id == srcId }
            val rawOutput = src?.outputUrl?.ifBlank { null } ?: "/api/v1/output/$srcId/stream"
            val updated = HubSessionInfo(
                sessionId = chosen.getString("id"),
                sourceId = srcId,
                sourceName = src?.name ?: "DARK HUB Media",
                mediaType = src?.mediaType ?: "IMAGE",
                resolution = src?.resolution ?: "720x1280",
                fps = src?.fps ?: 30,
                streamUrl = resolveStreamUrl(rawOutput),
                protocol = chosen.optString("protocol", "HTTP_STREAM"),
                loop = chosen.optBoolean("loop", true),
                state = chosen.optString("state", "ACTIVE"),
                studioConfigJson = src?.studioConfigJson ?: "{}"
            )
            _activeSession.value = updated
            _studioConfigUpdates.tryEmit(updated.studioConfigJson)
            if (src != null) {
                prefetchActiveImageIfNeeded(updated)
            } else {
                refreshHubStateNow()
            }
        } else if (currentId != null) {
            _activeSession.value = null
            cachedImageDataUrl = null
            clearVideoFrameState()
        }
    }

    private fun parseSources(array: JSONArray): List<HubMediaSource> {
        val list = mutableListOf<HubMediaSource>()
        for (i in 0 until array.length()) {
            list.add(parseSource(array.getJSONObject(i)))
        }
        return list
    }

    private fun parseSource(obj: JSONObject): HubMediaSource {
        val w = obj.optInt("resolutionWidth", 0)
        val h = obj.optInt("resolutionHeight", 0)
        val studioObj = obj.optJSONObject("processingConfig")
        return HubMediaSource(
            id = obj.getString("id"),
            name = obj.getString("name"),
            mediaType = obj.optString("mediaType", "VIDEO"),
            resolution = "${w}x${h}",
            fps = obj.optInt("fps", 30),
            state = obj.optString("state", "AVAILABLE"),
            outputUrl = obj.optString("outputUrl", ""),
            studioConfigJson = studioObj?.toString() ?: "{}",
            activeSessionId = obj.optString("activeSessionId").ifBlank { null }
        )
    }

    companion object {
        private const val KEY_VCAM_ENABLED = "vcam_enabled"
        private const val KEY_VCAM_FORCE_PRIMARY = "vcam_force_primary"
        private const val KEY_VCAM_HIDE_NATIVE = "vcam_hide_native"

        fun parseAppRelease(obj: JSONObject): AppReleaseInfo? {
            val code = obj.optInt("versionCode", 0)
            val name = obj.optString("versionName", "").trim()
            if (code <= 0 || name.isBlank()) return null
            return AppReleaseInfo(
                versionCode = code,
                versionName = name,
                apkUrl = obj.optString("apkUrl", "").trim(),
                notes = obj.optString("notes", "").trim(),
                updatedAt = obj.optString("updatedAt", "").trim()
            )
        }
    }
}
