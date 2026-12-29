package com.operax.browser.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PhysicalCameraInfo(
    val cameraId: String,
    val lensFacing: String,
    val supportedResolutions: List<String>
)

enum class CameraEngineState {
    IDLE,
    PREVIEWING,
    ERROR,
    CLOSED
}

/**
 * Isolated CameraX controller strictly dedicated to physical device cameras.
 * Kept intentionally separate from MediaIntegrationManager (DARK HUB sources).
 */
class CameraEngine(private val context: Context) {
    private val _state = MutableStateFlow(CameraEngineState.IDLE)
    val state: StateFlow<CameraEngineState> = _state.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null

    fun enumeratePhysicalCameras(): List<PhysicalCameraInfo> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        return manager.cameraIdList.map { id ->
            val chars = manager.getCameraCharacteristics(id)
            val facing = when (chars.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                else -> "EXTERNAL"
            }
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(android.graphics.SurfaceTexture::class.java)
                ?.take(8)
                ?.map { "${it.width}x${it.height}" }
                ?: emptyList()
            PhysicalCameraInfo(id, facing, sizes)
        }
    }

    fun startPreview(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        lensFacing: Int = CameraSelector.LENS_FACING_BACK
    ) {
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
                cameraProvider = provider
                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val selector = CameraSelector.Builder().requireLensFacing(lensFacing).build()
                provider.unbindAll()
                activeCamera = provider.bindToLifecycle(lifecycleOwner, selector, preview)
                _state.value = CameraEngineState.PREVIEWING
                _lastError.value = null
            } catch (e: Exception) {
                _state.value = CameraEngineState.ERROR
                _lastError.value = e.message ?: "CameraX bind failure"
            }
        }, ContextCompat.getMainExecutor(context))
    }

    fun stopPreview() {
        cameraProvider?.unbindAll()
        activeCamera = null
        _state.value = CameraEngineState.CLOSED
    }
}
