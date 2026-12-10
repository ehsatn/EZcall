package app.ezcall.android

import android.app.KeyguardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.view.ViewCompat
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import kotlin.math.abs
import kotlin.math.roundToInt

internal class CallAudioBubble(
    private val context: Context,
    private val handler: Handler,
    private val usePhone: (String) -> Boolean
) {
    private val session = CallAudioBubbleSession()
    private var window: BubbleWindow? = null
    private val timeout = Runnable { window?.dock() }

    fun update(callId: String?, ringing: Boolean) {
        if (window?.callId != callId) hide()
        if (callId == null || window != null ||
            !Settings.canDrawOverlays(context) ||
            !context.getSystemService(PowerManager::class.java).isInteractive ||
            context.getSystemService(KeyguardManager::class.java).isKeyguardLocked) return
        val showPrompt = session.shouldPrompt(callId, ringing)
        val bubble = runCatching { BubbleWindow(callId).apply { attach(docked = !showPrompt) } }
            .onFailure { Log.w("EzcallRelay", "Could not show floating call controls", it) }
            .getOrNull() ?: return
        session.shown(callId)
        window = bubble
        if (showPrompt) resetTimeout()
    }

    fun hide() {
        handler.removeCallbacks(timeout)
        window?.detach()
        window = null
    }

    private fun resetTimeout() {
        handler.removeCallbacks(timeout)
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val delay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            accessibility.getRecommendedTimeoutMillis(HIDE_MS, AccessibilityManager.FLAG_CONTENT_CONTROLS or
                AccessibilityManager.FLAG_CONTENT_ICONS or AccessibilityManager.FLAG_CONTENT_TEXT)
        } else HIDE_MS
        handler.postDelayed(timeout, delay.toLong())
    }

    private inner class BubbleWindow(val callId: String) {
        private val windowContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
            context.createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } else context
        private val manager = windowContext.getSystemService(WindowManager::class.java)
        private val theme = ContextThemeWrapper(windowContext.ezcallContext(), R.style.Theme_ezcall_Sender)
        private val slop = ViewConfiguration.get(theme).scaledTouchSlop
        private var dockRight = true
        private var expanded = false
        private var docked = false
        private var safeBounds = Rect()
        private var screenWidth = 0
        private var screenHeight = 0
        private val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            title = context.getString(R.string.s_floating_call_controls)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setFitInsetsTypes(0)
        }
        private val action = MaterialButton(theme).apply {
            setText(R.string.s_use_handset_audio)
            minHeight = dp(48)
            isSingleLine = false
            setOnClickListener {
                if (usePhone(callId)) hide()
                else {
                    Toast.makeText(theme, R.string.s_floating_call_failed, Toast.LENGTH_SHORT).show()
                    resetTimeout()
                }
            }
        }
        private val grip = MaterialButton(theme, null, MaterialR.attr.materialIconButtonFilledTonalStyle).apply {
            setIconResource(R.drawable.ic_headset)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            contentDescription = theme.getString(R.string.s_relay_open_call_audio)
            tooltipText = contentDescription
            setOnClickListener {
                docked = false
                setExpanded(!expanded)
                resetTimeout()
            }
            setOnTouchListener(Gesture())
        }
        private val root = LinearLayout(theme).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            gravity = Gravity.CENTER_VERTICAL
            addView(grip, gripLayout())
            addView(action, LinearLayout.LayoutParams(-2, -2))
            action.visibility = View.GONE
            setOnApplyWindowInsetsListener { _, insets ->
                val oldBounds = safeBounds
                updateBounds()
                if (safeBounds != oldBounds) placeAtEdge()
                insets
            }
        }

        fun attach(docked: Boolean) {
            this.docked = docked
            updateBounds()
            params.y = safeBounds.top + safeBounds.height() / 4
            setExpanded(false)
            manager.addView(root, params)
        }

        fun dock() {
            docked = true
            setExpanded(false)
        }

        fun detach() {
            runCatching { manager.removeViewImmediate(root) }
        }

        private fun setExpanded(show: Boolean) {
            if (dockRight == (root.indexOfChild(grip) == 0)) {
                root.removeView(grip)
                root.addView(grip, if (dockRight) 1 else 0, gripLayout())
            } else grip.layoutParams = gripLayout()
            expanded = show
            grip.alpha = if (docked) 0.86f else 1f
            action.visibility = if (show) View.VISIBLE else View.GONE
            ViewCompat.setStateDescription(grip, theme.getString(
                if (show) R.string.s_floating_call_expanded else R.string.s_floating_call_collapsed))
            placeAtEdge()
        }

        private fun gripLayout(): LinearLayout.LayoutParams {
            val size = dp(if (docked) 48 else 56)
            return LinearLayout.LayoutParams(size, size)
        }

        @Suppress("DEPRECATION")
        private fun updateBounds() {
            val bounds = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val metrics = manager.currentWindowMetrics
                val bars = metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                Rect(bars.left, bars.top, metrics.bounds.width() - bars.right, metrics.bounds.height() - bars.bottom)
            } else {
                val size = Point()
                manager.defaultDisplay.getSize(size)
                Rect(0, 0, size.x, size.y)
            }
            safeBounds = bounds.apply { inset(dp(12), dp(10)) }
            action.maxWidth = (safeBounds.width() - dp(56)).coerceAtLeast(dp(48))
        }

        private fun measure() {
            root.measure(View.MeasureSpec.makeMeasureSpec(safeBounds.width().coerceAtLeast(0), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(safeBounds.height().coerceAtLeast(0), View.MeasureSpec.AT_MOST))
            screenWidth = root.measuredWidth
            screenHeight = root.measuredHeight
        }

        private fun placeAtEdge() {
            measure()
            move(if (dockRight) safeBounds.right - screenWidth else safeBounds.left, params.y)
        }

        private fun move(x: Int, y: Int) {
            params.x = x.coerceIn(safeBounds.left, maxOf(safeBounds.left, safeBounds.right - screenWidth))
            params.y = y.coerceIn(safeBounds.top, maxOf(safeBounds.top, safeBounds.bottom - screenHeight))
            if (root.isAttachedToWindow) runCatching { manager.updateViewLayout(root, params) }
        }

        private fun dp(value: Int) = (value * theme.resources.displayMetrics.density).roundToInt()

        private inner class Gesture : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startX = 0
            private var startY = 0
            private var dragging = false

            override fun onTouch(view: View, event: MotionEvent): Boolean {
                val dx = event.rawX - downX
                val dy = event.rawY - downY
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        startX = params.x
                        startY = params.y
                        dragging = false
                        view.isPressed = true
                        handler.removeCallbacks(timeout)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (abs(dx) > slop || abs(dy) > slop) dragging = true
                        if (dragging) {
                            view.isPressed = false
                            move(startX + dx.roundToInt(), startY + dy.roundToInt())
                        }
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.isPressed = false
                        if (dragging) {
                            val inward = (if (dockRight) -dx else dx) > dp(56) && abs(dx) > abs(dy)
                            dockRight = params.x + screenWidth / 2 >= safeBounds.centerX()
                            val open = inward && event.actionMasked == MotionEvent.ACTION_UP
                            if (open) docked = false
                            setExpanded(expanded || open)
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            view.performClick()
                        }
                        resetTimeout()
                    }
                    else -> return false
                }
                return true
            }
        }
    }

    private companion object {
        const val HIDE_MS = 8_000
    }
}

internal class CallAudioBubbleSession {
    private var lastShown: String? = null
    fun shouldPrompt(id: String, ringing: Boolean) = ringing && lastShown != id
    fun shown(id: String) { lastShown = id }
}
