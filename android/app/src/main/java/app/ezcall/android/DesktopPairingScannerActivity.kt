package app.ezcall.android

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
import java.util.concurrent.atomic.AtomicBoolean

internal class DesktopScanResultGate {
    private val claimed = AtomicBoolean(false)

    fun isClaimed(): Boolean = claimed.get()
    fun tryClaim(): Boolean = claimed.compareAndSet(false, true)
    fun release() {
        claimed.set(false)
    }
    fun close() {
        claimed.set(true)
    }
}

internal class DesktopPairingScannerActivity : AppCompatActivity() {
    private val frames = Executors.newSingleThreadExecutor()
    private val resultGate = DesktopScanResultGate()
    private val analysis = ImageAnalysis.Builder()
        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_SECURE)

        val preview = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
            setBackgroundColor(Color.BLACK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val status = TextView(this).apply {
            setText(R.string.desktop_scan_camera_hint)
            gravity = Gravity.CENTER
            setTextAppearance(R.style.TextAppearance_ezcall_BodyMedium)
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(MaterialToolbar(context).apply {
                setTitle(R.string.desktop_scan_qr)
                setNavigationIcon(R.drawable.ic_sender_back)
                setNavigationContentDescription(R.string.s_ui_back)
                setNavigationOnClickListener { finish() }
            })
            addView(preview, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(status, LinearLayout.LayoutParams(-1, -2))
            addView(MaterialButton(context).apply {
                setText(R.string.desktop_choose_qr_image)
                setOnClickListener {
                    setResult(CHOOSE_PHOTO)
                    finish()
                }
            }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.CENTER_HORIZONTAL })
        }
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPaddingRelative(safe.left, safe.top, safe.right, maxOf(safe.bottom, ime.bottom))
            WindowInsetsCompat.CONSUMED
        }

        analysis.setAnalyzer(frames) { image ->
            var secret: ByteArray? = null
            try {
                if (!resultGate.isClaimed()) {
                    val luma = image.planes[0]
                    secret = decodeDesktopQrLuma(luma.buffer, image.width, image.height, luma.rowStride)
                }
            } catch (_: Throwable) {
                secret?.fill(0)
                secret = null
            } finally {
                runCatching { image.close() }
            }
            val candidate = secret ?: return@setAnalyzer
            if (!resultGate.tryClaim()) {
                candidate.fill(0)
                return@setAnalyzer
            }
            runOnUiThread {
                if (isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    candidate.fill(0)
                    if (isDestroyed) resultGate.close() else resultGate.release()
                } else if (isFinishing) {
                    candidate.fill(0)
                    resultGate.release()
                } else {
                    val delivered = runCatching {
                        analysis.clearAnalyzer()
                        setResult(RESULT_OK, Intent().putExtra(EXTRA_SECRET, candidate))
                        finish()
                        true
                    }.getOrDefault(false)
                    if (!delivered) {
                        candidate.fill(0)
                        if (isDestroyed) resultGate.close() else resultGate.release()
                    }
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
                } else {
                    CameraSelector.DEFAULT_FRONT_CAMERA
                }
                val cameraPreview = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
                cameraProvider.bindToLifecycle(this, selector, cameraPreview, analysis).cameraInfo.cameraState.observe(this) { state ->
                    status.setText(
                        when {
                            state.error?.type == CameraState.ErrorType.CRITICAL -> R.string.desktop_camera_unavailable
                            state.error != null || state.type == CameraState.Type.PENDING_OPEN -> R.string.desktop_scan_camera_waiting
                            else -> R.string.desktop_scan_camera_hint
                        }
                    )
                }
            }.onFailure { status.setText(R.string.desktop_camera_unavailable) }
        }, ContextCompat.getMainExecutor(this))
    }

    override fun onDestroy() {
        resultGate.close()
        analysis.clearAnalyzer()
        super.onDestroy()
        frames.shutdownNow()
    }

    companion object {
        const val EXTRA_SECRET = "desktopPairingSecret"
        const val CHOOSE_PHOTO = RESULT_FIRST_USER
    }
}
