package com.operax.browser.integration

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.min

enum class BridgeConnectionState {
    DISCONNECTED,
    CONNECTING,
    AUTHENTICATING,
    CONNECTED,
    UNAUTHORIZED,
    ERROR
}

enum class BridgeEventKind(val wireName: String) {
    BROWSER_CONNECTED("browser:connected"),
    BROWSER_DISCONNECTED("browser:disconnected"),
    SOURCE_AVAILABLE("source:available"),
    SOURCE_SELECTED("source:selected"),
    SOURCE_CLOSED("source:closed"),
    SESSION_STARTED("session:started"),
    SESSION_ENDED("session:ended"),
    BRIDGE_ERROR("bridge:error"),
    PROFILE_UPDATED("profile:updated"),
    CONFIG_UPDATED("config:updated"),
    WEBRTC_OFFER("webrtc:offer"),
    WEBRTC_ANSWER("webrtc:answer"),
    WEBRTC_ICE("webrtc:ice"),
    HEARTBEAT_PING("heartbeat:ping"),
    HEARTBEAT_PONG("heartbeat:pong"),
    STATE_SYNC("state:sync");

    companion object {
        fun fromWire(value: String): BridgeEventKind? = entries.find { it.wireName == value }
    }
}

data class BridgePacket(
    val id: String,
    val protocolVersion: String,
    val type: String,
    val timestamp: String,
    val sourceId: String?,
    val sessionId: String?,
    val clientId: String?,
    val payload: JSONObject
) {
    val eventKind: BridgeEventKind? get() = BridgeEventKind.fromWire(type)
}

/**
 * Cliente WebSocket e REST do Dark Bridge usando OkHttp no módulo de integração do OPeRaX.
 * Gerencia autenticação via Bearer token, ciclo de vida WebSocket em tempo real,
 * heartbeat bidirecional, reconexão com backoff exponencial e loop sequencial de
 * processamento de mensagens via Coroutine Channel.
 */
class DarkBridgeClient(
    private val scope: CoroutineScope,
    private val autoReconnect: Boolean = true
) {
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(HEARTBEAT_INTERVAL_SEC, TimeUnit.SECONDS)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val _connectionState = MutableStateFlow(BridgeConnectionState.DISCONNECTED)
    val connectionState: StateFlow<BridgeConnectionState> = _connectionState.asStateFlow()

    private val _events = MutableSharedFlow<BridgePacket>(extraBufferCapacity = 64)
    val events: SharedFlow<BridgePacket> = _events.asSharedFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _lastHeartbeatEpochMs = MutableStateFlow<Long?>(null)
    val lastHeartbeatEpochMs: StateFlow<Long?> = _lastHeartbeatEpochMs.asStateFlow()

    private val _lastStateSyncEpochMs = MutableStateFlow<Long?>(null)
    val lastStateSyncEpochMs: StateFlow<Long?> = _lastStateSyncEpochMs.asStateFlow()

    // Fila FIFO alimentada pelo listener OkHttp e consumida sequencialmente pelo loop de mensagens.
    private val incomingMessageChannel = Channel<String>(capacity = 256)

    @Volatile
    private var webSocket: WebSocket? = null
    private var heartbeatJob: Job? = null
    private var reconnectJob: Job? = null
    private var messageLoopJob: Job? = null

    @Volatile
    private var currentBaseUrl: String = ""

    @Volatile
    private var currentToken: String = ""

    @Volatile
    private var manualDisconnect: Boolean = false

    @Volatile
    private var reconnectAttempt: Int = 0

    fun connect(hubBaseUrl: String, token: String, forceReconnect: Boolean = false) {
        val normalizedUrl = normalizeHubBaseUrl(hubBaseUrl)
        val normalizedToken = token.trim()

        if (!isValidEndpointUrl(normalizedUrl)) {
            _connectionState.value = BridgeConnectionState.ERROR
            _lastError.value = "URL do DARK HUB inválida (use http:// ou https://)"
            return
        }

        if (!isValidPairingToken(normalizedToken)) {
            _connectionState.value = BridgeConnectionState.UNAUTHORIZED
            _lastError.value = "Token de pareamento inválido ou ausente"
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null

        val activeState = _connectionState.value
        if (!forceReconnect &&
            currentBaseUrl == normalizedUrl &&
            currentToken == normalizedToken &&
            webSocket != null &&
            (activeState == BridgeConnectionState.CONNECTED ||
                activeState == BridgeConnectionState.CONNECTING ||
                activeState == BridgeConnectionState.AUTHENTICATING)
        ) {
            if (activeState == BridgeConnectionState.CONNECTED) {
                requestStateSync()
            }
            return
        }

        closeSocketOnly()
        manualDisconnect = false
        reconnectAttempt = 0
        currentBaseUrl = normalizedUrl
        currentToken = normalizedToken

        ensureMessageProcessingLoop()
        openAuthenticatedWebSocket()
    }

    fun getCurrentBaseUrl(): String = currentBaseUrl

    fun hasValidCredentials(): Boolean {
        return isValidEndpointUrl(currentBaseUrl) && isValidPairingToken(currentToken)
    }

    fun updatePairingToken(token: String) {
        val normalizedToken = token.trim()
        if (!isValidPairingToken(normalizedToken)) {
            _connectionState.value = BridgeConnectionState.UNAUTHORIZED
            _lastError.value = "Token de pareamento inválido ou ausente"
            return
        }
        reconnectJob?.cancel()
        reconnectJob = null
        currentToken = normalizedToken
        if (currentBaseUrl.isNotBlank() && !manualDisconnect) {
            closeSocketOnly()
            reconnectAttempt = 0
            ensureMessageProcessingLoop()
            openAuthenticatedWebSocket()
        }
    }

    private fun openAuthenticatedWebSocket() {
        closeSocketOnly()
        val wsUrl = buildWebSocketUri(currentBaseUrl)
        _connectionState.value = BridgeConnectionState.CONNECTING
        _lastError.value = null

        val request = buildAuthenticatedRequest(wsUrl)
            .addHeader("X-OPeRaX-Protocol", PROTOCOL_VERSION)
            .build()

        webSocket = httpClient.newWebSocket(request, BridgeWebSocketListener())
    }

    private fun buildAuthenticatedRequest(url: String): Request.Builder {
        return Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $currentToken")
    }

    private inner class BridgeWebSocketListener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== this@DarkBridgeClient.webSocket) return
            reconnectJob?.cancel()
            reconnectJob = null
            reconnectAttempt = 0
            _connectionState.value = BridgeConnectionState.CONNECTED
            _lastError.value = null
            ensureMessageProcessingLoop()
            startHeartbeat()
            sendEvent(BridgeEventKind.HEARTBEAT_PING.wireName)
            requestStateSync()
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== this@DarkBridgeClient.webSocket) return
            enqueueIncomingMessage(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@DarkBridgeClient.webSocket) return
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@DarkBridgeClient.webSocket) return
            handleSocketTermination(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== this@DarkBridgeClient.webSocket) return
            heartbeatJob?.cancel()
            this@DarkBridgeClient.webSocket = null

            val code = response?.code
            if (code == 401 || code == 403) {
                _connectionState.value = BridgeConnectionState.UNAUTHORIZED
                _lastError.value = "Autenticação rejeitada (HTTP $code)"
                return
            }

            _connectionState.value = BridgeConnectionState.ERROR
            _lastError.value = if (code != null) {
                describeHttpFailure(
                    url = currentBaseUrl,
                    code = code,
                    location = response.header("Location"),
                    contentType = response.header("Content-Type"),
                    body = ""
                )
            } else {
                describeTransportFailure(t)
            }
            scheduleReconnectIfAllowed()
        }
    }

    private fun handleSocketTermination(code: Int, reason: String) {
        heartbeatJob?.cancel()
        webSocket = null
        if (code == 4001 || code == 4003) {
            _connectionState.value = BridgeConnectionState.UNAUTHORIZED
            _lastError.value = "Sessão rejeitada ou revogada ($code): $reason"
            return
        }
        _connectionState.value = BridgeConnectionState.DISCONNECTED
        if (!manualDisconnect) {
            scheduleReconnectIfAllowed(minDelaySec = if (code == 4000) 6L else 2L)
        }
    }

    private fun scheduleReconnectIfAllowed(minDelaySec: Long = 2L) {
        if (!autoReconnect || manualDisconnect || !hasValidCredentials()) {
            return
        }
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            val expSec = min(30L, 2L shl min(4, reconnectAttempt))
            val backoffSec = maxOf(minDelaySec, expSec)
            reconnectAttempt += 1
            delay(backoffSec * 1000L)
            if (!manualDisconnect && isActive && _connectionState.value != BridgeConnectionState.CONNECTED) {
                openAuthenticatedWebSocket()
            }
        }
    }

    internal fun enqueueIncomingMessage(rawText: String): Boolean {
        return incomingMessageChannel.trySend(rawText).isSuccess
    }

    private fun ensureMessageProcessingLoop() {
        if (messageLoopJob?.isActive == true) return
        messageLoopJob = scope.launch(Dispatchers.Default) {
            for (rawMessage in incomingMessageChannel) {
                if (!isActive) break
                val packet = processIncomingMessage(rawMessage) ?: continue
                _events.emit(packet)
            }
        }
    }

    internal fun processIncomingMessage(rawText: String): BridgePacket? {
        val packet = parseBridgePacket(rawText) ?: return null
        when (packet.eventKind) {
            BridgeEventKind.HEARTBEAT_PING -> {
                val echoPayload = JSONObject().apply {
                    if (packet.id.isNotBlank()) put("echoId", packet.id)
                }
                sendEvent(BridgeEventKind.HEARTBEAT_PONG.wireName, payload = echoPayload)
            }
            BridgeEventKind.HEARTBEAT_PONG -> {
                _lastHeartbeatEpochMs.value = System.currentTimeMillis()
            }
            BridgeEventKind.STATE_SYNC -> {
                _lastStateSyncEpochMs.value = System.currentTimeMillis()
            }
            BridgeEventKind.BRIDGE_ERROR -> {
                val errMsg = packet.payload.optString("error").ifBlank { "Erro reportado pelo Dark Bridge" }
                _lastError.value = errMsg
            }
            else -> Unit
        }
        return packet
    }

    private fun startHeartbeat() {
        heartbeatJob?.cancel()
        heartbeatJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_INTERVAL_SEC * 1000L)
                if (_connectionState.value == BridgeConnectionState.CONNECTED) {
                    sendEvent(BridgeEventKind.HEARTBEAT_PING.wireName)
                }
            }
        }
    }

    fun requestStateSync(): Boolean {
        return sendEvent(BridgeEventKind.STATE_SYNC.wireName)
    }

    fun sendEvent(
        type: String,
        sourceId: String? = null,
        sessionId: String? = null,
        payload: JSONObject = JSONObject()
    ): Boolean {
        val msg = JSONObject().apply {
            put("id", "opx_${UUID.randomUUID().toString().take(8)}")
            put("protocolVersion", PROTOCOL_VERSION)
            put("type", type)
            put("timestamp", Instant.now().toString())
            if (!sourceId.isNullOrBlank()) put("sourceId", sourceId)
            if (!sessionId.isNullOrBlank()) put("sessionId", sessionId)
            put("payload", payload)
        }
        return webSocket?.send(msg.toString()) == true
    }

    suspend fun checkHealth(hubBaseUrl: String): Result<String> = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeHubBaseUrl(hubBaseUrl)
        if (!isValidEndpointUrl(normalizedUrl)) {
            return@withContext Result.failure(IllegalStateException("URL do DARK HUB inválida (use http:// ou https://)"))
        }
        runCatching {
            val noRedirectClient = httpClient.newBuilder().followRedirects(false).build()
            val req = Request.Builder()
                .url("$normalizedUrl/api/health")
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val contentType = res.header("Content-Type")
                val location = res.header("Location")
                if (!res.isSuccessful || !isJsonPayload(contentType, body)) {
                    throw IllegalStateException(
                        describeHttpFailure(normalizedUrl, res.code, location, contentType, body)
                    )
                }
                val json = JSONObject(body)
                if (json.optString("status") != "ok") {
                    throw IllegalStateException("Resposta inesperada de /api/health: $body")
                }
                "DARK HUB API online em $normalizedUrl"
            }
        }.recoverCatching { err ->
            throw IllegalStateException(describeTransportFailure(err))
        }
    }

    suspend fun fetchLatestAppRelease(hubBaseUrl: String): Result<String> = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeHubBaseUrl(hubBaseUrl)
        if (!isValidEndpointUrl(normalizedUrl)) {
            return@withContext Result.failure(IllegalStateException("URL do DARK HUB inválida (use http:// ou https://)"))
        }
        runCatching {
            val noRedirectClient = httpClient.newBuilder().followRedirects(false).build()
            val req = Request.Builder()
                .url("$normalizedUrl/api/v1/operax/release")
                .get()
                .build()
            noRedirectClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val contentType = res.header("Content-Type")
                val location = res.header("Location")
                if (!res.isSuccessful || !isJsonPayload(contentType, body)) {
                    throw IllegalStateException(
                        describeHttpFailure(normalizedUrl, res.code, location, contentType, body)
                    )
                }
                body
            }
        }.recoverCatching { err ->
            throw IllegalStateException(describeTransportFailure(err))
        }
    }

    fun openProxyStream(streamUrl: String, rangeHeader: String?): Response? {
        if (!isValidEndpointUrl(streamUrl)) return null
        return runCatching {
            val builder = Request.Builder().url(streamUrl).get()
            if (isValidPairingToken(currentToken)) {
                builder.addHeader("Authorization", "Bearer $currentToken")
            }
            if (!rangeHeader.isNullOrBlank()) {
                builder.addHeader("Range", rangeHeader)
            }
            httpClient.newCall(builder.build()).execute()
        }.getOrNull()
    }

    suspend fun pairClient(
        hubBaseUrl: String,
        clientName: String = "OPeRaX Android"
    ): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val normalizedUrl = normalizeHubBaseUrl(hubBaseUrl)
        if (!isValidEndpointUrl(normalizedUrl)) {
            return@withContext Result.failure(IllegalStateException("URL do DARK HUB inválida (use http:// ou https://)"))
        }
        runCatching {
            val noRedirectClient = httpClient.newBuilder().followRedirects(false).build()
            val payload = JSONObject().apply {
                put("clientName", clientName)
                put("platform", "ANDROID_OPERAX")
                put(
                    "permissions",
                    org.json.JSONArray(
                        listOf("sources:read", "sessions:manage", "streams:consume", "diagnostics:write")
                    )
                )
            }.toString()
            val req = Request.Builder()
                .url("$normalizedUrl/api/v1/bridge/pair")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .build()
            noRedirectClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                val contentType = res.header("Content-Type")
                val location = res.header("Location")
                if (!res.isSuccessful || !isJsonPayload(contentType, body)) {
                    throw IllegalStateException(
                        describeHttpFailure(normalizedUrl, res.code, location, contentType, body)
                    )
                }
                val json = JSONObject(body)
                val token = json.getString("token")
                val clientId = json.optString("clientId")
                token to clientId
            }
        }.recoverCatching { err ->
            throw IllegalStateException(describeTransportFailure(err))
        }
    }

    suspend fun patchSourceConfig(
        sourceId: String,
        resolutionWidth: Int? = null,
        resolutionHeight: Int? = null,
        fps: Int? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!hasValidCredentials()) {
            return@withContext Result.failure(IllegalStateException("Cliente não autenticado"))
        }
        runCatching {
            val jsonBody = JSONObject().apply {
                if (resolutionWidth != null && resolutionWidth > 0) put("resolutionWidth", resolutionWidth)
                if (resolutionHeight != null && resolutionHeight > 0) put("resolutionHeight", resolutionHeight)
                if (fps != null && fps > 0) put("fps", fps)
            }.toString()
            val req = buildAuthenticatedRequest("$currentBaseUrl/api/v1/sources/$sourceId")
                .patch(jsonBody.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                body
            }
        }
    }

    suspend fun fetchSources(): Result<String> = withContext(Dispatchers.IO) {
        if (!isValidEndpointUrl(currentBaseUrl)) {
            return@withContext Result.failure(IllegalStateException("URL do DARK HUB não configurada"))
        }
        runCatching {
            val builder = Request.Builder().url("$currentBaseUrl/api/v1/sources").get()
            if (isValidPairingToken(currentToken)) {
                builder.addHeader("Authorization", "Bearer $currentToken")
            }
            httpClient.newCall(builder.build()).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                body
            }
        }
    }

    suspend fun fetchSessions(): Result<String> = withContext(Dispatchers.IO) {
        if (!isValidEndpointUrl(currentBaseUrl)) {
            return@withContext Result.failure(IllegalStateException("URL do DARK HUB não configurada"))
        }
        runCatching {
            val builder = Request.Builder().url("$currentBaseUrl/api/v1/sessions").get()
            if (isValidPairingToken(currentToken)) {
                builder.addHeader("Authorization", "Bearer $currentToken")
            }
            httpClient.newCall(builder.build()).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                body
            }
        }
    }

    suspend fun fetchBinaryBytes(streamUrl: String, maxBytes: Int = 8 * 1024 * 1024): Pair<ByteArray, String>? =
        withContext(Dispatchers.IO) {
            if (!isValidEndpointUrl(streamUrl)) return@withContext null
            runCatching {
                val builder = Request.Builder().url(streamUrl).get()
                if (isValidPairingToken(currentToken)) {
                    builder.addHeader("Authorization", "Bearer $currentToken")
                }
                httpClient.newCall(builder.build()).execute().use { res ->
                    if (!res.isSuccessful) return@use null
                    val body = res.body ?: return@use null
                    val len = body.contentLength()
                    if (len > maxBytes) return@use null
                    val bytes = body.bytes()
                    if (bytes.isEmpty() || bytes.size > maxBytes) return@use null
                    val mime = (res.header("Content-Type") ?: "image/jpeg")
                        .substringBefore(";")
                        .trim()
                        .ifBlank { "image/jpeg" }
                    bytes to mime
                }
            }.getOrNull()
        }

    suspend fun downloadToFile(
        streamUrl: String,
        targetFile: java.io.File,
        maxBytes: Long = 64L * 1024L * 1024L
    ): String? = withContext(Dispatchers.IO) {
        if (!isValidEndpointUrl(streamUrl)) return@withContext null
        val tmpFile = java.io.File(targetFile.parentFile, "${targetFile.name}.part")
        runCatching {
            targetFile.parentFile?.mkdirs()
            val builder = Request.Builder().url(streamUrl).get()
            if (isValidPairingToken(currentToken)) {
                builder.addHeader("Authorization", "Bearer $currentToken")
            }
            httpClient.newCall(builder.build()).execute().use { res ->
                if (!res.isSuccessful) return@use null
                val body = res.body ?: return@use null
                val contentLength = body.contentLength()
                if (contentLength > maxBytes) return@use null
                val mime = (res.header("Content-Type") ?: "application/octet-stream")
                    .substringBefore(";")
                    .trim()
                    .ifBlank { "application/octet-stream" }

                var total = 0L
                body.byteStream().use { input ->
                    tmpFile.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > maxBytes) {
                                tmpFile.delete()
                                return@use null
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                if (total <= 0L) {
                    tmpFile.delete()
                    return@use null
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                mime
            }
        }.onFailure {
            tmpFile.delete()
        }.getOrNull()
    }

    suspend fun startSession(
        sourceId: String,
        clientName: String = "OPeRaX Android",
        protocol: String = "HTTP_STREAM",
        loop: Boolean = true,
        clientId: String? = null
    ): Result<String> = withContext(Dispatchers.IO) {
        if (!hasValidCredentials()) {
            return@withContext Result.failure(IllegalStateException("Cliente não autenticado"))
        }
        runCatching {
            val jsonBody = JSONObject().apply {
                put("sourceId", sourceId)
                put("clientName", clientName)
                put("protocol", protocol)
                put("loop", loop)
                if (!clientId.isNullOrBlank()) put("clientId", clientId)
            }.toString()
            val req = buildAuthenticatedRequest("$currentBaseUrl/api/v1/sessions")
                .post(jsonBody.toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                body
            }
        }
    }

    suspend fun endSession(sessionId: String, reason: String = "Encerrada pelo OPeRaX"): Result<String> =
        withContext(Dispatchers.IO) {
            if (!hasValidCredentials()) {
                return@withContext Result.failure(IllegalStateException("Cliente não autenticado"))
            }
            runCatching {
                val jsonBody = JSONObject().apply {
                    put("reason", reason)
                }.toString()
                val req = buildAuthenticatedRequest("$currentBaseUrl/api/v1/sessions/$sessionId/end")
                    .post(jsonBody.toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    val body = res.body?.string().orEmpty()
                    if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                    body
                }
            }
        }

    suspend fun pauseSession(sessionId: String): Result<String> = postSessionAction(sessionId, "pause")

    suspend fun resumeSession(sessionId: String): Result<String> = postSessionAction(sessionId, "resume")

    private suspend fun postSessionAction(sessionId: String, action: String): Result<String> =
        withContext(Dispatchers.IO) {
            if (!hasValidCredentials()) {
                return@withContext Result.failure(IllegalStateException("Cliente não autenticado"))
            }
            runCatching {
                val req = buildAuthenticatedRequest("$currentBaseUrl/api/v1/sessions/$sessionId/$action")
                    .post("{}".toRequestBody("application/json".toMediaType()))
                    .build()
                httpClient.newCall(req).execute().use { res ->
                    val body = res.body?.string().orEmpty()
                    if (!res.isSuccessful) throw IllegalStateException("HTTP ${res.code}: $body")
                    body
                }
            }
        }

    fun disconnect() {
        manualDisconnect = true
        reconnectJob?.cancel()
        closeSocketOnly()
        _connectionState.value = BridgeConnectionState.DISCONNECTED
    }

    private fun closeSocketOnly() {
        heartbeatJob?.cancel()
        val existing = webSocket
        webSocket = null
        existing?.close(1000, "Client disconnected")
    }

    fun shutdown() {
        disconnect()
        messageLoopJob?.cancel()
        incomingMessageChannel.close()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    companion object {
        const val PROTOCOL_VERSION = "1.0"
        const val HEARTBEAT_INTERVAL_SEC = 15L

        fun normalizeHubBaseUrl(rawUrl: String): String {
            var clean = rawUrl.trim().trimEnd('/')
            if (clean.isBlank()) return ""
            if (!clean.startsWith("http://") && !clean.startsWith("https://")) {
                clean = "https://$clean"
            }
            return clean
                .removeSuffix("/ws/bridge")
                .removeSuffix("/api/v1")
                .trimEnd('/')
        }

        fun isJsonPayload(contentType: String?, body: String): Boolean {
            val trimmed = body.trimStart()
            if (trimmed.startsWith("<")) return false
            return contentType?.contains("application/json", ignoreCase = true) == true ||
                trimmed.startsWith("{") ||
                trimmed.startsWith("[")
        }

        fun describeHttpFailure(
            url: String,
            code: Int,
            location: String?,
            contentType: String?,
            body: String
        ): String {
            val loc = location.orEmpty()
            if (code in 300..399 && (loc.contains("__cookie_check") || loc.contains("accounts.google") || url.contains("ais-dev-"))) {
                return "O endereço $url redirecionou para login do AI Studio (HTTP $code). Use uma URL pública publicada/deploy, túnel HTTPS (Cloudflare/ngrok) ou adb reverse (http://127.0.0.1:3000)."
            }
            if (code == 404 && url.contains("ais-pre-")) {
                return "URL Shared App (ais-pre) retornou HTTP 404 (app não publicado). Publique o DARK HUB ou informe a URL pública/túnel ativa."
            }
            if (contentType?.contains("text/html", ignoreCase = true) == true || body.trimStart().startsWith("<")) {
                return "O servidor em $url respondeu HTML em vez da API JSON (HTTP $code). Verifique se o DARK HUB está acessível externamente."
            }
            return "HTTP $code: ${body.take(180)}"
        }

        fun describeTransportFailure(t: Throwable): String {
            val msg = t.message.orEmpty()
            return when {
                msg.contains("CLEARTEXT", ignoreCase = true) ->
                    "HTTP sem criptografia bloqueado pelo Android. Use HTTPS (deploy/túnel) ou http://127.0.0.1:3000 via adb reverse."
                msg.contains("Unable to resolve host", ignoreCase = true) ->
                    "Não foi possível resolver o endereço do servidor. Verifique internet/DNS e a URL informada."
                msg.isNotBlank() -> msg
                else -> "Falha de conexão com o DARK HUB"
            }
        }

        fun isValidEndpointUrl(url: String): Boolean {
            return url.startsWith("https://") || url.startsWith("http://")
        }

        fun isValidPairingToken(token: String): Boolean {
            return token.startsWith("dkb_") && token.length >= 16 && token.none { it.isWhitespace() }
        }

        fun buildWebSocketUri(baseUrl: String): String {
            val clean = baseUrl.trim().trimEnd('/')
            return when {
                clean.startsWith("https://") -> "wss://${clean.removePrefix("https://")}/ws/bridge"
                clean.startsWith("http://") -> "ws://${clean.removePrefix("http://")}/ws/bridge"
                else -> "wss://$clean/ws/bridge"
            }
        }

        fun parseBridgePacket(rawText: String): BridgePacket? {
            return try {
                val json = JSONObject(rawText)
                val type = json.optString("type")
                if (type.isBlank()) return null
                BridgePacket(
                    id = json.optString("id"),
                    protocolVersion = json.optString("protocolVersion", PROTOCOL_VERSION),
                    type = type,
                    timestamp = json.optString("timestamp"),
                    sourceId = json.optString("sourceId").ifBlank { null },
                    sessionId = json.optString("sessionId").ifBlank { null },
                    clientId = json.optString("clientId").ifBlank { null },
                    payload = json.optJSONObject("payload") ?: JSONObject()
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
