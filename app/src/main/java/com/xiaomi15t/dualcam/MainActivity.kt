package com.xiaomi15t.dualcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.OrientationEventListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.xiaomi15t.dualcam.ui.CameraScreen
import com.xiaomi15t.dualcam.ui.CameraViewModel
import com.xiaomi15t.dualcam.ui.PermissionScreen
import com.xiaomi15t.dualcam.ui.theme.XiaomiDualCamTheme

/**
 * Edge-to-edge OLED dark camera activity locked to Portrait UI ergonomics so users can hold
 * the **Xiaomi 15T** comfortably in one hand while shooting **Dual Camera** or **Forced Landscape 16:9** selfies.
 *
 * Device physical orientation is still tracked via [OrientationEventListener] so Split Screen
 * switches seamlessly between Top/Bottom (Portrait) and Left/Right (Landscape) and MP4/EXIF tags stay accurate.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: CameraViewModel by viewModels()
    private var permanentlyDenied by mutableStateOf(false)
    private var orientationListener: OrientationEventListener? = null

    private val requiredPermissions: Array<String>
        get() = buildList {
            add(Manifest.permission.CAMERA)
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }.toTypedArray()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val cameraGranted = results[Manifest.permission.CAMERA] == true ||
            hasPermission(Manifest.permission.CAMERA)
        val audioGranted = results[Manifest.permission.RECORD_AUDIO] == true ||
            hasPermission(Manifest.permission.RECORD_AUDIO)

        permanentlyDenied = !cameraGranted &&
            !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)

        // Allow camera launch even if mic was declined (video falls back cleanly to video-only)
        if (cameraGranted && !audioGranted) {
            viewModel.toggleAudio()
        }
        viewModel.onPermissionsUpdated(cameraGranted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        // Keep screen awake during camera framing & recording
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val initialGranted = hasPermission(Manifest.permission.CAMERA)
        viewModel.onPermissionsUpdated(initialGranted)
        viewModel.bindLifecycle(this)

        setupOrientationListener()

        if (!initialGranted) {
            permissionLauncher.launch(requiredPermissions)
        }

        setContent {
            XiaomiDualCamTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                if (uiState.hasPermissions) {
                    CameraScreen(
                        uiState = uiState,
                        compositor = viewModel.compositor,
                        onCycleFlash = viewModel::cycleFlash,
                        onCycleAspectRatio = viewModel::cycleAspectRatio,
                        onToggleLayout = viewModel::toggleLayoutMode,
                        onToggleFrontLandscapeLock = viewModel::toggleFrontLandscapeLock,
                        onCyclePhotoFormat = viewModel::cyclePhotoFormat,
                        onToggleAudio = viewModel::toggleAudio,
                        onSelectLens = viewModel::selectLensPreset,
                        onSelectMode = viewModel::selectMode,
                        onSelectDualCaptureType = viewModel::selectDualCaptureType,
                        onShutterClick = viewModel::onShutterPressed,
                        onFlipOrSwapClick = viewModel::flipOrSwapCamera,
                        onOpenGalleryClick = viewModel::openLatestMedia,
                        onPipTransformChange = viewModel::updatePipTransform,
                        onScaleZoom = viewModel::scaleZoom,
                        onTapToFocus = viewModel::onTapToFocus,
                        onExposureChange = viewModel::setExposureIndex,
                        onDismissBanner = viewModel::dismissBanner
                    )
                } else {
                    PermissionScreen(
                        permanentlyDenied = permanentlyDenied,
                        onRequestPermissions = { permissionLauncher.launch(requiredPermissions) },
                        onOpenSettings = ::openAppSettings
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        val granted = hasPermission(Manifest.permission.CAMERA)
        viewModel.onPermissionsUpdated(granted)
        if (granted) {
            viewModel.onResume()
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        viewModel.onPause()
        super.onPause()
    }

    private fun setupOrientationListener() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when (orientation) {
                    in 45..134 -> 90
                    in 135..224 -> 180
                    in 225..314 -> 270
                    else -> 0
                }
                viewModel.onDeviceRotationChanged(snapped)
            }
        }
    }

    private fun hasPermission(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun openAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }
}
