package app.ezcall.receiver

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import java.util.concurrent.Executors
import app.ezcall.shared.R as SharedR

internal class PairingScannerActivity : AppCompatActivity() {
    private val frames = Executors.newSingleThreadExecutor()
    private val analysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val status = TextView(this).apply {
            setText(R.string.r_scan_camera_hint)
            gravity = Gravity.CENTER
            setTextAppearance(SharedR.style.TextAppearance_ezcall_BodyMedium)
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(MaterialToolbar(context).apply {
                setTitle(R.string.r_scan_qr)
                setNavigationIcon(R.drawable.receiver_back)
                setNavigationContentDescription(androidx.appcompat.R.string.abc_action_bar_up_description)
                setNavigationOnClickListener { finish() }
            })
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(MaterialButton(context).apply {
                setText(R.string.r_choose_qr)
                setOnClickListener {
                    setResult(CHOOSE_PHOTO)
                    finish()
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
            ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
                val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
                WindowInsetsCompat.CONSUMED
            }
        })

        analysis.setAnalyzer(frames) { image ->
            val credential = try {
                val luma = image.planes[0]
                decodeCameraQr(luma.buffer, image.width, image.height, luma.rowStride)
            } finally {
                image.close()
            }
            if (credential != null) runOnUiThread {
                if (isFinishing || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    credential.fill(0)
                } else {
                    analysis.clearAnalyzer()
                    setResult(RESULT_OK, Intent().putExtra(CREDENTIAL, credential))
                    finish()
                }
            }
        }

        val provider = ProcessCameraProvider.getInstance(this)
        provider.addListener({
            if (isFinishing || isDestroyed) return@addListener
            runCatching {
                val cameraProvider = provider.get()
                val selector = if (cameraProvider.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA)) {
                    CameraSelector.DEFAULT_BACK_CAMERA
                } else CameraSelector.DEFAULT_FRONT_CAMERA
                val cameraPreview = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                cameraProvider.bindToLifecycle(this, selector, cameraPreview, analysis).cameraInfo.cameraState.observe(this) { state ->
                    status.setText(when {
                        state.error?.type == CameraState.ErrorType.CRITICAL -> R.string.r_camera_unavailable
                        state.error != null || state.type == CameraState.Type.PENDING_OPEN -> R.string.r_scan_camera_waiting
                        else -> R.string.r_scan_camera_hint
                    })
                }
            }.onFailure { status.setText(R.string.r_camera_unavailable) }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        analysis.clearAnalyzer()
        super.onDestroy()
        frames.shutdown()
    }

    companion object {
        const val CREDENTIAL = "pairingCredential"
        const val CHOOSE_PHOTO = RESULT_FIRST_USER
    }
}
