package com.operax.browser.service

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.operax.browser.MainActivity
import com.operax.browser.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong

enum class ProjectionMode {
    IDLE,
    DARK_HUB_FRAME_INJECTION,
    OS_MEDIA_PROJECTION
}

data class ProjectionServiceState(
    val isRunning: Boolean = false,
    val mode: ProjectionMode = ProjectionMode.IDLE,
    val sourceName: String = "Standby",
    val width: Int = 720,
    val height: Int = 1280,
    val fps: Int = 30,
    val framesInjected: Long = 0L,
    val lastFrameEpochMs: Long = 0L
)

/**
 * Foreground MediaProjectionService for OPeRaX Virtual Camera.
 * Maintains the primary DARK HUB processed frame pipeline active as the primary
 * media source for WebView navigator.mediaDevices.getUserMedia(), and optionally
 * binds an OS MediaProjection VirtualDisplay when explicitly authorized by the user.
 */
class MediaProjectionService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopProjectionResources()
                _serviceState.value = ProjectionServiceState(isRunning = false, mode = ProjectionMode.IDLE)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_OS_PROJECTION -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                @Suppress("DEPRECATION")
                val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: "DARK HUB Mobile"
                val width = intent.getIntExtra(EXTRA_WIDTH, 720).coerceIn(160, 3840)
                val height = intent.getIntExtra(EXTRA_HEIGHT, 1280).coerceIn(120, 2160)
                val fps = intent.getIntExtra(EXTRA_FPS, 30).coerceIn(5, 60)

                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    promoteForeground(
                        title = "OPeRaX MediaProjection Ativo",
                        body = "Injetando frames mobile ($width×$height @ ${fps}fps)",
                        useMediaProjectionType = true
                    )
                    bindOsMediaProjection(resultCode, resultData, sourceName, width, height, fps)
                } else {
                    startDarkHubMode(sourceName, width, height, fps)
                }
                return START_STICKY
            }
            ACTION_START_DARKHUB, null -> {
                val sourceName = intent?.getStringExtra(EXTRA_SOURCE_NAME) ?: "DARK HUB Mobile"
                val width = intent?.getIntExtra(EXTRA_WIDTH, 720)?.coerceIn(160, 3840) ?: 720
                val height = intent?.getIntExtra(EXTRA_HEIGHT, 1280)?.coerceIn(120, 2160) ?: 1280
                val fps = intent?.getIntExtra(EXTRA_FPS, 30)?.coerceIn(5, 60) ?: 30
                startDarkHubMode(sourceName, width, height, fps)
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    private fun startDarkHubMode(sourceName: String, width: Int, height: Int, fps: Int) {
        stopProjectionResources()
        promoteForeground(
            title = "OPeRaX Câmera Virtual Primária",
            body = "Fonte: $sourceName · ${width}×${height} @ ${fps}fps",
            useMediaProjectionType = false
        )
        _serviceState.value = ProjectionServiceState(
            isRunning = true,
            mode = ProjectionMode.DARK_HUB_FRAME_INJECTION,
            sourceName = sourceName,
            width = width,
            height = height,
            fps = fps,
            framesInjected = frameCounter.get(),
            lastFrameEpochMs = System.currentTimeMillis()
        )
    }

    private fun bindOsMediaProjection(
        resultCode: Int,
        resultData: Intent,
        sourceName: String,
        width: Int,
        height: Int,
        fps: Int
    ) {
        stopProjectionResources()
        runCatching {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = mgr.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                startDarkHubMode(sourceName, width, height, fps)
                return
            }
            mediaProjection = projection
            projection.registerCallback(
                object : MediaProjection.Callback() {
                    override fun onStop() {
                        stopProjectionResources()
                        startDarkHubMode(sourceName, width, height, fps)
                    }
                },
                mainHandler
            )

            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            wm.defaultDisplay?.getRealMetrics(metrics)
            val density = metrics.densityDpi.takeIf { it > 0 } ?: DisplayMetrics.DENSITY_HIGH

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                runCatching {
                    r.acquireLatestImage()?.use {
                        recordInjectedFrame()
                    }
                }
            }, mainHandler)
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                "OPeRaXVirtualCamProjection",
                width,
                height,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                mainHandler
            )

            _serviceState.value = ProjectionServiceState(
                isRunning = true,
                mode = ProjectionMode.OS_MEDIA_PROJECTION,
                sourceName = sourceName,
                width = width,
                height = height,
                fps = fps,
                framesInjected = frameCounter.get(),
                lastFrameEpochMs = System.currentTimeMillis()
            )
        }.onFailure {
            startDarkHubMode(sourceName, width, height, fps)
        }
    }

    private fun promoteForeground(title: String, body: String, useMediaProjectionType: Boolean) {
        ensureNotificationChannel()
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(this, 101, launchIntent, pendingFlags)

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(R.drawable.ic_operax_logo)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (useMediaProjectionType) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
        } else {
            0
        }

        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
        }.onFailure {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    ServiceCompat.startForeground(
                        this,
                        NOTIFICATION_ID,
                        notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    )
                }
            }
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "OPeRaX Câmera Virtual",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "Mantém a injeção de mídia DARK HUB ativa como câmera primária do navegador"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(channel)
            }
        }
    }

    private fun stopProjectionResources() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
    }

    override fun onDestroy() {
        stopProjectionResources()
        _serviceState.value = ProjectionServiceState(isRunning = false, mode = ProjectionMode.IDLE)
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "operax_vcam_projection"
        const val NOTIFICATION_ID = 4102

        const val ACTION_START_DARKHUB = "com.operax.browser.action.START_DARKHUB_PROJECTION"
        const val ACTION_START_OS_PROJECTION = "com.operax.browser.action.START_OS_PROJECTION"
        const val ACTION_STOP = "com.operax.browser.action.STOP_PROJECTION"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_SOURCE_NAME = "source_name"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_FPS = "fps"

        private val frameCounter = AtomicLong(0L)
        private val _serviceState = MutableStateFlow(ProjectionServiceState())
        val serviceState: StateFlow<ProjectionServiceState> = _serviceState.asStateFlow()

        fun recordInjectedFrame() {
            val nextCount = frameCounter.incrementAndGet()
            val cur = _serviceState.value
            if (cur.isRunning) {
                _serviceState.value = cur.copy(
                    framesInjected = nextCount,
                    lastFrameEpochMs = System.currentTimeMillis()
                )
            }
        }

        fun startDarkHubInjection(
            context: Context,
            sourceName: String = "DARK HUB Mobile",
            width: Int = 720,
            height: Int = 1280,
            fps: Int = 30
        ) {
            val intent = Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_START_DARKHUB
                putExtra(EXTRA_SOURCE_NAME, sourceName)
                putExtra(EXTRA_WIDTH, width)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_FPS, fps)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun startWithMediaProjection(
            context: Context,
            resultCode: Int,
            data: Intent,
            sourceName: String = "DARK HUB Mobile",
            width: Int = 720,
            height: Int = 1280,
            fps: Int = 30
        ) {
            val intent = Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_START_OS_PROJECTION
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_SOURCE_NAME, sourceName)
                putExtra(EXTRA_WIDTH, width)
                putExtra(EXTRA_HEIGHT, height)
                putExtra(EXTRA_FPS, fps)
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MediaProjectionService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching {
                context.stopService(intent)
            }
        }
    }
}
