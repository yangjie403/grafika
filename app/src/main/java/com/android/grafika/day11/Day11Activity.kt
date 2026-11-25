package com.android.grafika.day11

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.android.grafika.databinding.ActivityDay11CameraBinding
import java.text.SimpleDateFormat
import java.util.Locale

class Day11Activity : AppCompatActivity() {

    private lateinit var binding: ActivityDay11CameraBinding
    private lateinit var cameraController: LifecycleCameraController
    private lateinit var glSurfaceProcessor: GlSurfaceProcessor

    private var cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    private var cameraReady = false
    private var filterPopupWindow: PopupWindow? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDay11CameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.imageCaptureButton.isEnabled = false
        binding.switchCamera.isEnabled = false

        binding.filterButton.setOnClickListener {
            showFilterMenu()
        }
        binding.switchCamera.setOnClickListener {
            switchCamera()
        }
        binding.imageCaptureButton.setOnClickListener {
            takePicture()
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(
                this,
                REQUIRED_PERMISSIONS,
                REQUEST_CODE_PERMISSIONS
            )
        }
    }

    /** 显示滤镜选择菜单。滤镜类型会投递到 OpenGL 线程并应用到后续帧。 */
    private fun showFilterMenu() {
        filterPopupWindow?.let {
            if (it.isShowing) {
                it.dismiss()
                return
            }
        }

        val menuContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(Color.WHITE)
        }

        listOf(
            "原图" to GlSurfaceProcessor.FILTER_ORIGINAL,
            "灰度" to GlSurfaceProcessor.FILTER_GRAYSCALE,
            "复古" to GlSurfaceProcessor.FILTER_SEPIA,
            "暖色调" to GlSurfaceProcessor.FILTER_WARM,
            "冷色调" to GlSurfaceProcessor.FILTER_COOL,
            "反色" to GlSurfaceProcessor.FILTER_INVERT,
            "黑白" to GlSurfaceProcessor.FILTER_BLACK_WHITE
        ).forEach { (filterName, filterType) ->
            val menuItem = TextView(this).apply {
                text = filterName
                textSize = 16f
                setTextColor(Color.BLACK)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(20), 0, dp(20), 0)
                isClickable = true
                setOnClickListener {
                    if (::glSurfaceProcessor.isInitialized) {
                        glSurfaceProcessor.setFilterType(filterType)
                    }
                    filterPopupWindow?.dismiss()
                }
            }
            menuContainer.addView(
                menuItem,
                LinearLayout.LayoutParams(dp(160), dp(48))
            )
        }

        val popupWindow = PopupWindow(
            menuContainer,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            isOutsideTouchable = true
            elevation = dp(8).toFloat()
            setBackgroundDrawable(ColorDrawable(Color.WHITE))
            setOnDismissListener {
                if (filterPopupWindow === this) {
                    filterPopupWindow = null
                }
            }
        }
        filterPopupWindow = popupWindow

        // 菜单显示在底部“滤镜”按钮上方，避免被屏幕底部裁剪。
        menuContainer.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        popupWindow.showAsDropDown(
            binding.filterButton,
            0,
            -binding.filterButton.height - menuContainer.measuredHeight
        )
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density + 0.5f).toInt()
    }

    private fun startCamera() {
        glSurfaceProcessor = GlSurfaceProcessor()
        val cameraEffect = CameraFilterEffect(
            executor = glSurfaceProcessor.executor,
            processor = glSurfaceProcessor
        )
        cameraController = LifecycleCameraController(this).apply {
            setEnabledUseCases(
                CameraController.IMAGE_CAPTURE
            )
            cameraSelector = this@Day11Activity.cameraSelector
            setEffects(setOf<CameraEffect>(cameraEffect))
        }
        binding.viewFinder.controller = cameraController
        cameraController.bindToLifecycle(this)
        cameraController.initializationFuture.addListener({
            try {
                cameraReady = true
                binding.imageCaptureButton.isEnabled = true
                binding.switchCamera.isEnabled = true
            } catch (_: Exception) {
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun switchCamera() {
        if (!cameraReady) {
            return
        }
        cameraSelector = if (cameraSelector == CameraSelector.DEFAULT_BACK_CAMERA) {
            CameraSelector.DEFAULT_FRONT_CAMERA
        } else {
            CameraSelector.DEFAULT_BACK_CAMERA
        }
        cameraController.cameraSelector = cameraSelector
    }

    private fun takePicture() {
        if (!cameraReady) return

        val name = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.getDefault())
            .format(System.currentTimeMillis())
        val contentValues = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Grafika")
            }
        }
        val outputOptions = ImageCapture.OutputFileOptions.Builder(
            contentResolver,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            contentValues
        ).build()

        try {
            cameraController.takePicture(
                outputOptions,
                ContextCompat.getMainExecutor(this),
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputResults: ImageCapture.OutputFileResults) {
                        val message = "Photo capture succeeded: ${outputResults.savedUri}"
                        Toast.makeText(this@Day11Activity, message, Toast.LENGTH_SHORT).show()
                    }

                    override fun onError(p0: ImageCaptureException) {
                    }
                }
            )
        } catch (_: Exception) {
        }
    }

    private fun allPermissionsGranted(): Boolean {
        return REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String?>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE_PERMISSIONS) {
            return
        }

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            Toast.makeText(
                this,
                "未授予相机权限",
                Toast.LENGTH_SHORT
            ).show()

            finish()
        }
    }

    override fun onDestroy() {
        cameraReady = false
        filterPopupWindow?.dismiss()
        filterPopupWindow = null

        if (::cameraController.isInitialized) {
            cameraController.unbind()
        }

        if (::glSurfaceProcessor.isInitialized) {
            glSurfaceProcessor.shutdown()
        }

        super.onDestroy()
    }

    companion object {

        private const val REQUEST_CODE_PERMISSIONS = 10

        private val REQUIRED_PERMISSIONS =
            mutableListOf(Manifest.permission.CAMERA).apply {
                if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
                    add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }.toTypedArray()
    }
}
