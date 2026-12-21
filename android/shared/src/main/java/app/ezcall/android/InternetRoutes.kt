package app.ezcall.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.widget.LinearLayout
import androidx.core.view.isVisible
import androidx.core.view.ViewCompat
import com.google.android.material.R as MaterialR
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.textview.MaterialTextView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

enum class LinkPreference(val delayMs: Long) {
    AUTO(8000), BLUETOOTH(16000), INTERNET(100);
    companion object {
        fun read(context: Context) = entries.getOrNull(context.getSharedPreferences("internetRoute", 0)
            .getInt("priority", 0)) ?: AUTO
    }
}

enum class RouteState(val label: Int) {
    ONLINE(4), LOCAL(5), WAITING(6), CONNECTING(7), LIMITED(8), UNREACHABLE(9),
    ICE_FAILED(10), IDLE(11), INACTIVE(17), BUSY(18), MIXED(22), WIFI(25)
}

// Never persist room identifiers or carry a relay preference to a different
// Android network. A fresh direct path immediately retires the hint.
class RelayHints {
    private data class Hint(val network: Long, val until: Long)
    private val hints = mutableMapOf<String, Hint>()

    @Synchronized fun remember(room: String, network: Long, now: Long, route: String) {
        hints.entries.removeAll { it.value.until <= now }
        if (route == "direct") { hints.remove(room); return }
        if (network == 0L || route !in setOf("turn", "failed")) return
        hints[room] = Hint(network, now + if (route == "turn") 600_000L else 120_000L)
    }

    @Synchronized fun prefer(room: String, network: Long, now: Long): Boolean =
        hints[room]?.let { it.network == network && it.until > now } == true
}

object InternetRoutes {
    fun waitForNetwork(sdp: String, deadline: Boolean) =
        !deadline && sdp.lineSequence().none { it.startsWith("a=candidate:") }
    fun preferVpn(retry: Boolean, available: Boolean) = retry && available
    fun vpnAvailable(context: Context): Boolean = runCatching {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        manager.getNetworkCapabilities(manager.activeNetwork)
            ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
    }.getOrDefault(false)

    // Each group identifies one rendezvous room namespace. Aliases never create a second room.
    val hosts = listOf(
        listOf("signal.nian.trade"),
        listOf("connect.nian.trade", "ezcall-connect.ehsatnb.workers.dev"),
        listOf("connect-backup.nian.trade", "ezcall-connect-backup.e1gszq85ysqhuo635nweegodhk-wo.workers.dev")
    )
    private val probe = OkHttpClient.Builder().followRedirects(false).callTimeout(5, TimeUnit.SECONDS).build()
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    var checking = false
        private set
    private var checkedAt = -300_000L
    private val latency = LongArray(hosts.size) { Long.MAX_VALUE }
    private val aliases = IntArray(hosts.size)
    val blockedUntil = LongArray(hosts.size)
    private val observed = LongArray(hosts.size)
    private val openedAt = LongArray(hosts.size) { -300_000L }
    fun opened(index: Int, elapsed: Long, now: Long = SystemClock.elapsedRealtime()) {
        observed[index] = elapsed
        openedAt[index] = now
    }
    fun preferred(now: Long = SystemClock.elapsedRealtime()): Int {
        val available = hosts.indices.filter { blockedUntil[it] <= now }
        if (now - checkedAt < 300_000) return available.minByOrNull { latency[it] } ?: 0
        return available.minByOrNull { if (now - openedAt[it] < 300_000) observed[it] else Long.MAX_VALUE } ?: 0
    }
    fun host(index: Int) = hosts[index][aliases[index]]
    fun rotate(index: Int, failed: String) {
        if (host(index) == failed) aliases[index] = (aliases[index]+1) % hosts[index].size
    }
    fun retryAfterMs() = (blockedUntil.min() - SystemClock.elapsedRealtime()).coerceAtLeast(0)
    private var lastAttempt = -8000L
    fun cooldown() = (8000L - (SystemClock.elapsedRealtime() - lastAttempt)).coerceAtLeast(0)
    fun checkCooldown() = (5000L - (SystemClock.elapsedRealtime() - checkedAt)).coerceAtLeast(0)
    fun allowAttempt(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (cooldown() > 0 || retryAfterMs() > 0) return false
        lastAttempt = now
        return true
    }
    private var verification = VerificationStatus.UNKNOWN
    fun check(context: Context) {
        if (checking || checkCooldown() > 0) return
        checking = true
        var left = hosts.size + 1
        val app = context.applicationContext
        Thread({
            val status = VerificationStatus.check {
                val role = if (app.packageName == "app.ezcall.android") "s" else "r"
                val room = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(java.util.UUID.randomUUID().toString().toByteArray()).joinToString("") { "%02x".format(it) }
                RelayProof.issue(app, "EZ $role $room").getString("ticket")
            }
            handler.post {
                verification = status
                if (--left == 0) {
                    checkedAt = SystemClock.elapsedRealtime()
                    checking = false
                }
            }
        }, "RelayVerification").start()
        hosts.forEachIndexed { index, names ->
            Thread({
                var selected = 0
                var elapsed = Long.MAX_VALUE
                for ((alias, host) in names.withIndex()) {
                    val start = SystemClock.elapsedRealtime()
                    val ok = runCatching {
                        probe.newCall(Request.Builder().url("https://$host/health").build()).execute().use {
                            it.isSuccessful && JSONObject(it.peekBody(1024).string()).optBoolean("direct")
                        }
                    }.getOrDefault(false)
                    if (ok) {
                        selected = alias
                        elapsed = SystemClock.elapsedRealtime() - start
                        break
                    }
                }
                handler.post {
                    latency[index] = elapsed
                    if (elapsed != Long.MAX_VALUE) aliases[index] = selected
                    if (--left == 0) {
                        checkedAt = SystemClock.elapsedRealtime()
                        checking = false
                    }
                }
            }, "RelayCheck-$index").start()
        }
    }

    fun report(labels: Array<String>): String {
        if (checking) return labels[14]
        if (SystemClock.elapsedRealtime() - checkedAt >= 60_000) return ""
        return hosts.indices.joinToString("\n") { i ->
            val value = when {
                blockedUntil[i] > SystemClock.elapsedRealtime() -> labels[8]
                latency[i] == Long.MAX_VALUE -> labels[9]
                else -> "${latency[i]} ${labels[37]}"
            }
            "${labels[if (i == 0) 19 else 20]}${if (i > 0) " $i" else ""} · $value"
        } + "\n" + labels[verification.label] + "\n" + labels[21]
    }
}

fun View.watchRoute(refresh: () -> Unit) {
    val update = object : Runnable {
        override fun run() {
            if (!isAttachedToWindow) return
            if (isShown && windowVisibility == View.VISIBLE) refresh()
            postDelayed(this, 2000)
        }
    }
    addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) { v.post(update) }
        override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(update) }
    })
    if (isAttachedToWindow) post(update)
}

fun AppCompatActivity.internetOptions(
    strings: Int, state: () -> RouteState, retry: () -> RouteState, path: () -> CallPath.Info?
) {
    val labels = resources.getStringArray(strings)
    val modes = labels.copyOfRange(1, 4)
    fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    fun row(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }
    fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun label(style: Int) = MaterialTextView(this).apply {
        setTextAppearance(style)
        setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurfaceVariant))
    }
    fun MaterialTextView.showValue(value: String) {
        if (text.toString() != value) text = value
        isVisible = value.isNotEmpty()
    }
    fun action(title: String, style: Int) = MaterialButton(this, null, style).apply {
        text = title
        minimumHeight = dp(48)
        setAllCaps(false)
        setSingleLine(false)
    }
    val status = label(MaterialR.style.TextAppearance_Material3_TitleMedium).apply {
        setTextColor(MaterialColors.getColor(this, MaterialR.attr.colorOnSurface))
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        ViewCompat.setAccessibilityHeading(this, true)
    }
    val route = label(MaterialR.style.TextAppearance_Material3_BodyMedium)
    val vpn = label(MaterialR.style.TextAppearance_Material3_BodyMedium)
    val wait = label(MaterialR.style.TextAppearance_Material3_BodyMedium)
    val details = column().apply {
        setPadding(dp(16), dp(14), dp(16), dp(14))
        addView(status, row())
        addView(route, row(6))
        addView(vpn, row(6))
        addView(wait, row(6))
    }
    val card = MaterialCardView(this).apply {
        radius = dp(20).toFloat()
        cardElevation = 0f
        strokeWidth = 0
        setCardBackgroundColor(MaterialColors.getColor(this, MaterialR.attr.colorSurfaceContainerHigh))
        addView(details)
    }
    val attempt = action(labels[12], MaterialR.attr.materialButtonStyle)
    val preference = action("", MaterialR.attr.materialButtonOutlinedStyle)
    val check = action(labels[13], MaterialR.attr.materialButtonOutlinedStyle)
    val result = label(MaterialR.style.TextAppearance_Material3_BodyMedium).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setLineSpacing(dp(4).toFloat(), 1f)
    }
    val content = column().apply {
        addView(card, row())
        addView(attempt, row(10))
        addView(preference, row(8))
        addView(label(MaterialR.style.TextAppearance_Material3_BodySmall).apply { text = labels[16] }, row(4))
        addView(check, row(12))
        addView(result, row(6))
        addView(label(MaterialR.style.TextAppearance_Material3_BodySmall).apply { text = labels[35] }, row(10))
    }
    val dialog = ModalSheetBuilder(this).setTitle(labels[0]).setView(content)
        .setNegativeButton(labels[36], null).create()
    fun update() {
        val current = state()
        val info = if (current == RouteState.ONLINE || current == RouteState.MIXED) path() else null
        status.showValue(labels[current.label])
        route.showValue(if (info == null) "" else buildString {
            append(labels[38]).append(" · ")
            append(labels[when (info.route) { "direct" -> 28; "turn" -> 29; else -> 30 }])
            info.rttMs?.let { append("\n${labels[31]} · $it ${labels[37]}") }
        })
        vpn.showValue(when {
            info?.vpn == true -> labels[32]
            InternetRoutes.vpnAvailable(this) -> labels[34]
            else -> "${labels[40]} · ${labels[33]}"
        })
        val delay = maxOf(InternetRoutes.retryAfterMs(), InternetRoutes.cooldown())
        attempt.isVisible = current in setOf(RouteState.WAITING, RouteState.IDLE, RouteState.UNREACHABLE,
            RouteState.ICE_FAILED, RouteState.LIMITED)
        attempt.isEnabled = delay == 0L
        wait.showValue(if (attempt.isVisible && delay > 0) "${labels[23]} ${(delay+999)/1000} ${labels[24]}" else "")
        val title = "${labels[15]} · ${modes[LinkPreference.read(this).ordinal]}"
        if (preference.text.toString() != title) preference.text = title
        val cooldown = InternetRoutes.checkCooldown()
        check.isEnabled = !InternetRoutes.checking && cooldown == 0L
        val checkTitle = when {
            InternetRoutes.checking -> labels[14]
            cooldown > 0 -> "${labels[39]} · ${(cooldown+999)/1000} ${labels[24]}"
            else -> labels[13]
        }
        if (check.text.toString() != checkTitle) check.text = checkTitle
        result.showValue(if (InternetRoutes.checking) "" else InternetRoutes.report(labels).ifBlank { labels[21] })
    }
    attempt.setOnClickListener {
        val next = retry()
        if (next == RouteState.BUSY || next == RouteState.INACTIVE)
            Toast.makeText(this, labels[next.label], Toast.LENGTH_SHORT).show()
        update()
    }
    check.setOnClickListener { InternetRoutes.check(this); update() }
    preference.setOnClickListener {
        ModalSheetBuilder(this).setTitle(labels[15]).setMessage(labels[16])
            .setSingleChoiceItems(modes, LinkPreference.read(this).ordinal) { sheet, choice ->
                getSharedPreferences("internetRoute", 0).edit { putInt("priority", choice) }
                sheet.dismiss()
                update()
            }.setNegativeButton(android.R.string.cancel, null).show()
    }
    update()
    dialog.show()
    val tick = object : Runnable {
        override fun run() {
            if (!dialog.isShowing || isFinishing || isDestroyed) return
            update()
            content.postDelayed(this, 1000)
        }
    }
    dialog.setOnDismissListener { content.removeCallbacks(tick) }
    content.postDelayed(tick, 1000)
}
