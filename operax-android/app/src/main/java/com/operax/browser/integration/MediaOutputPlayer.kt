package com.operax.browser.integration

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

private val sharedPreviewHttpClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
}

private data class ParsedStudioState(
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val rotationDeg: Float = 0f,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val brightness: Float = 0f,
    val contrast: Float = 1f,
    val saturation: Float = 1f,
    val temperature: Float = 0f,
    val vignette: Float = 0f,
    val motionMode: String = "none",
    val motionSpeed: Float = 1f,
    val motionIntensity: Float = 0.6f,
    val freezeFrame: Boolean = false,
    val blackout: Boolean = false,
    val fitMode: String = "cover",
    val mobileRealism: Boolean = true
)

private fun parseStudioJson(raw: String): ParsedStudioState {
    if (raw.isBlank() || raw == "{}") return ParsedStudioState()
    return runCatching {
        val obj = JSONObject(raw)
        ParsedStudioState(
            zoom = obj.optDouble("zoom", 1.0).toFloat().coerceIn(0.4f, 4f),
            panX = obj.optDouble("panX", 0.0).toFloat().coerceIn(-100f, 100f),
            panY = obj.optDouble("panY", 0.0).toFloat().coerceIn(-100f, 100f),
            rotationDeg = obj.optDouble("rotationDeg", 0.0).toFloat().coerceIn(-180f, 180f),
            flipH = obj.optBoolean("flipH", false),
            flipV = obj.optBoolean("flipV", false),
            brightness = obj.optDouble("brightness", 0.0).toFloat().coerceIn(-0.6f, 0.6f),
            contrast = obj.optDouble("contrast", 1.0).toFloat().coerceIn(0.3f, 2.5f),
            saturation = obj.optDouble("saturation", 1.0).toFloat().coerceIn(0f, 2.5f),
            temperature = obj.optDouble("temperature", 0.0).toFloat().coerceIn(-100f, 100f),
            vignette = obj.optDouble("vignette", 0.0).toFloat().coerceIn(0f, 1f),
            motionMode = obj.optString("motionMode", "none").ifBlank { "none" },
            motionSpeed = obj.optDouble("motionSpeed", 1.0).toFloat().coerceIn(0.2f, 2.5f),
            motionIntensity = obj.optDouble("motionIntensity", 0.6).toFloat().coerceIn(0.1f, 1f),
            freezeFrame = obj.optBoolean("freezeFrame", false),
            blackout = obj.optBoolean("blackout", false),
            fitMode = if (obj.optString("fitMode") == "contain") "contain" else "cover",
            mobileRealism = if (obj.has("mobileRealism")) obj.optBoolean("mobileRealism", true) else true
        )
    }.getOrDefault(ParsedStudioState())
}

private fun buildStudioColorMatrix(st: ParsedStudioState): ColorMatrix {
    val c = st.contrast
    val b = st.brightness * 255f
    val tShift = (1f - c) * 128f + b
    val s = st.saturation

    val lumR = 0.213f
    val lumG = 0.715f
    val lumB = 0.072f
    val sr = (1f - s) * lumR
    val sg = (1f - s) * lumG
    val sb = (1f - s) * lumB

    val warmR = 1f + (st.temperature / 400f).coerceIn(-0.25f, 0.25f)
    val warmB = 1f - (st.temperature / 400f).coerceIn(-0.25f, 0.25f)

    return ColorMatrix(
        floatArrayOf(
            c * warmR * (sr + s), c * warmR * sg, c * warmR * sb, 0f, tShift,
            c * sr, c * (sg + s), c * sb, 0f, tShift,
            c * warmB * sr, c * warmB * sg, c * warmB * (sb + s), 0f, tShift,
            0f, 0f, 0f, 1f, 0f
        )
    )
}

private fun decodeSampledBitmap(bytes: ByteArray, maxDim: Int = 1440): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while ((bounds.outWidth / sample) > maxDim || (bounds.outHeight / sample) > maxDim) {
        sample *= 2
    }
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}

@OptIn(UnstableApi::class)
@Composable
fun MediaOutputPlayer(
    streamUrl: String,
    mediaType: String = "VIDEO",
    isPaused: Boolean = false,
    loop: Boolean = true,
    studioConfigJson: String = "{}",
    cachedLocalFile: File? = null,
    height: Dp = 180.dp,
    useController: Boolean = true,
    modifier: Modifier = Modifier.fillMaxWidth()
) {
    val studio = remember(studioConfigJson) { parseStudioJson(studioConfigJson) }

    if (mediaType.equals("IMAGE", ignoreCase = true)) {
        val cacheKey = cachedLocalFile?.absolutePath ?: streamUrl
        var bitmap by remember(cacheKey) { mutableStateOf<ImageBitmap?>(null) }

        LaunchedEffect(cacheKey, streamUrl) {
            bitmap = withContext(Dispatchers.IO) {
                runCatching {
                    val file = cachedLocalFile
                    if (file != null && file.exists() && file.length() > 0L) {
                        return@runCatching decodeSampledBitmap(file.readBytes())
                    }
                    val req = Request.Builder().url(streamUrl).get().build()
                    sharedPreviewHttpClient.newCall(req).execute().use { res ->
                        if (!res.isSuccessful) return@use null
                        val bytes = res.body?.bytes() ?: return@use null
                        decodeSampledBitmap(bytes)
                    }
                }.getOrNull()
            }
        }

        var elapsedSec by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(studio.motionMode, studio.mobileRealism, studio.freezeFrame, isPaused) {
            if (isPaused || studio.freezeFrame) return@LaunchedEffect
            val startNanos = withFrameNanos { it }
            while (true) {
                withFrameNanos { nowNanos ->
                    elapsedSec = ((nowNanos - startNanos) / 1_000_000_000.0).toFloat()
                }
            }
        }

        var dynZoom = 1f
        var dynPanX = 0f
        var dynPanY = 0f
        var dynRot = 0f
        if (studio.motionMode != "none" && !studio.freezeFrame) {
            val t = elapsedSec * studio.motionSpeed
            val inten = studio.motionIntensity
            when (studio.motionMode) {
                "ken_burns" -> {
                    dynZoom = 1f + (0.14f * inten) * (0.5f - 0.5f * cos(t * 0.9f))
                    dynPanX = sin(t * 0.45f) * 6f * inten
                    dynPanY = cos(t * 0.35f) * 4f * inten
                }
                "pan_sweep" -> {
                    dynZoom = max(1.12f, if (studio.zoom < 1.12f) 1.15f else 1f)
                    dynPanX = sin(t * 0.8f) * 18f * inten
                }
                "breathe" -> {
                    dynZoom = 1f + (0.045f * inten) * sin(t * 1.5f)
                    dynPanY = sin(t * 1.1f) * 3.5f * inten
                }
                "handheld" -> {
                    dynZoom = 1.03f
                    dynPanX = (sin(t * 2.3f) * 1.6f + cos(t * 3.7f) * 0.9f) * inten
                    dynPanY = (cos(t * 2.1f) * 1.4f + sin(t * 4.1f) * 0.8f) * inten
                    dynRot = sin(t * 1.7f) * 0.9f * inten
                }
            }
        }
        if (studio.mobileRealism) {
            if (studio.motionMode == "none") {
                dynZoom = max(dynZoom, 1.028f) * (1f + 0.003f * sin(elapsedSec * 1.25f))
                dynPanX += sin(elapsedSec * 0.92f) * 0.42f
                dynPanY += cos(elapsedSec * 0.84f) * 0.38f
                dynRot += sin(elapsedSec * 0.72f) * 0.2f
            } else {
                dynZoom = max(dynZoom, 1.025f)
            }
        }

        val totalZoom = studio.zoom * dynZoom
        val colorFilter = remember(studio.brightness, studio.contrast, studio.saturation, studio.temperature) {
            ColorFilter.colorMatrix(buildStudioColorMatrix(studio))
        }

        Box(
            modifier = modifier
                .height(height)
                .clipToBounds()
                .background(Color.Black),
            contentAlignment = Alignment.Center
        ) {
            val loaded = bitmap
            if (studio.blackout) {
                Box(modifier = Modifier.fillMaxSize().background(Color.Black))
            } else if (loaded != null) {
                Image(
                    bitmap = loaded,
                    contentDescription = "DARK HUB Media Stream",
                    contentScale = if (studio.fitMode == "contain") ContentScale.Fit else ContentScale.Crop,
                    colorFilter = colorFilter,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = (if (studio.flipH) -1f else 1f) * totalZoom
                            scaleY = (if (studio.flipV) -1f else 1f) * totalZoom
                            rotationZ = studio.rotationDeg + dynRot
                            translationX = ((studio.panX + dynPanX) / 100f) * (size.width * 0.45f)
                            translationY = ((studio.panY + dynPanY) / 100f) * (size.height * 0.45f)
                        }
                )
                if (studio.vignette > 0.02f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        Color.Black.copy(alpha = min(0.85f, studio.vignette * 0.85f))
                                    )
                                )
                            )
                    )
                }
            } else {
                CircularProgressIndicator(color = Color(0xFF3B82F6))
            }
        }
        return
    }

    val context = LocalContext.current
    val effectiveUri = remember(streamUrl, cachedLocalFile?.absolutePath) {
        val file = cachedLocalFile
        if (file != null && file.exists() && file.length() > 0L) {
            Uri.fromFile(file).toString()
        } else {
            streamUrl
        }
    }
    val player = remember(effectiveUri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(effectiveUri))
            prepare()
        }
    }

    LaunchedEffect(player, isPaused, loop) {
        player.repeatMode = if (loop) Player.REPEAT_MODE_ALL else Player.REPEAT_MODE_OFF
        player.playWhenReady = !isPaused
    }

    DisposableEffect(player) {
        onDispose {
            player.release()
        }
    }

    Box(
        modifier = modifier
            .height(height)
            .clipToBounds()
            .background(Color.Black)
    ) {
        AndroidView(
            modifier = Modifier.fillMaxSize(),
            factory = { ctx ->
                PlayerView(ctx).apply {
                    this.player = player
                    this.useController = useController
                }
            }
        )
        if (studio.blackout) {
            Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        }
    }
}
