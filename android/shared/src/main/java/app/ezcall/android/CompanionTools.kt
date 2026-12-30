package app.ezcall.android

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textview.MaterialTextView
import org.json.JSONObject
import kotlin.concurrent.thread

internal abstract class CompanionTools : AppCompatActivity() {
    protected abstract val hosting: Boolean
    protected abstract fun peers(): Map<String, String>
    protected abstract fun transmit(peer: String, packet: JSONObject): Boolean
    protected abstract fun options(panel: LinearLayout)
    protected val fa get() = resources.configuration.locales[0].language == "fa"
    protected fun label(en: String, persian: String) = if (fa) persian else en
    protected fun note(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    protected fun LinearLayout.heading(value: String) = addView(MaterialTextView(context).apply {
        text = value
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        ViewCompat.setAccessibilityHeading(this, true)
        setPadding(0, dp(20), 0, 0)
    })
    protected fun LinearLayout.caption(value: String) = addView(MaterialTextView(context).apply {
        text = value
        accessibilityLiveRegion = android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, dp(12), 0, dp(8))
    })
    protected fun LinearLayout.button(title: String, clicked: () -> Unit) = addView(MaterialButton(context).apply {
        text = title
        isAllCaps = false
        minHeight = dp(48)
        setOnClickListener { clicked() }
    })
    protected fun LinearLayout.toggle(title: String, enabled: Boolean, change: (Boolean) -> Unit) =
        MaterialSwitch(context).also { control ->
            control.text = title
            control.switchPadding = dp(12)
            control.isChecked = enabled
            control.minHeight = dp(52)
            control.setOnClickListener { change(control.isChecked) }
            addView(control)
        }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private val files by lazy { NearbyFiles(this, hosting, ::transmit, ::render) }
    private lateinit var panel: LinearLayout
    private var target: String? = null
    private var working = false
    private val photo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        val id = target
        target = null
        if (uri != null && id != null) load(uri, id)
    }
    private val pick = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val id = target
        target = null
        if (uri != null && id != null) load(uri, id)
    }
    private val save = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val data = files.received
        if (uri != null && data != null && !working) {
            working = true
            render()
            thread(name = "ezcall-file-save") {
                val ok = runCatching { checkNotNull(contentResolver.openOutputStream(uri)).use { out -> data.inputStream().use { it.copyTo(out) } } }.isSuccess
                runOnUiThread {
                    working = false
                    if (ok) files.saved() else {
                        note(label("Could not save this file.", "ذخیرهٔ فایل انجام نشد."))
                        render()
                    }
                }
            }
        }
    }

    private fun load(uri: Uri, id: String) {
        working = true
        render()
        thread(name = "ezcall-file-read") {
            val result = runCatching {
                val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                    ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "file"
                val data = checkNotNull(contentResolver.openInputStream(uri)).use { source ->
                    FileParts.stage(cacheDir, source)
                }
                name to data
            }.getOrNull()
            runOnUiThread {
                working = false
                if (result != null && !isDestroyed && !isFinishing && NearbyFiles.open === files &&
                    files.current == null && id in peers()) {
                    files.offer(id, result.first, result.second.first, result.second.second)
                } else {
                    result?.second?.first?.delete()
                    if (!isDestroyed && !isFinishing) note(label("Check the connection and choose a nonempty file up to 256 MB.",
                        "اتصال را بررسی و فایلی غیرخالی تا ۲۵۶ مگابایت انتخاب کنید."))
                }
                render()
            }
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val toolbar = MaterialToolbar(this).apply {
            setTitleCentered(false)
            title = label("Sharing tools", "ابزارهای اشتراک‌گذاری")
            setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material)
            navigationContentDescription = label("Back", "بازگشت")
            setNavigationOnClickListener { finish() }
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(24))
        }
        root.addView(toolbar)
        root.addView(ScrollView(this).apply { addView(panel) }, LinearLayout.LayoutParams(-1, 0, 1f))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        NearbyFiles.open = files
        render()
    }

    override fun onStop() {
        if (NearbyFiles.open === files) NearbyFiles.open = null
        if (files.received == null) files.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        files.cancel(notify = false)
        super.onDestroy()
    }

    protected fun render() {
        if (!::panel.isInitialized || isDestroyed) return
        panel.removeAllViews()
        with(panel) {
            heading(label("Photos and files", "عکس و فایل"))
            caption(label("Keep Sharing tools open on both phones on the same Wi-Fi. Approved transfers up to 256 MB resume after brief interruptions with updated apps.",
                "این صفحه را روی هر دو گوشی در یک وای‌فای باز نگه دارید. با به‌روزرسانی هر دو برنامه، انتقال فایل تا ۲۵۶ مگابایت پس از تأیید و در صورت قطعی کوتاه ادامه می‌یابد."))
            val item = files.current
            val devices = peers()
            if (working) caption(label("Working…", "در حال پردازش…"))
            else if (item != null) {
                val peer = devices[item.peer] ?: label("Paired phone", "گوشی جفت‌شده")
                caption("$peer · ${item.name} · ${android.text.format.Formatter.formatShortFileSize(context, item.bytes.toLong())}")
                when {
                    files.received != null -> button(label("Save file", "ذخیرهٔ فایل")) { save.launch(item.name) }
                    item.accepted -> {
                        val percent = (100L * item.offset / item.bytes).toInt()
                        caption(if (files.retrying) label("Waiting to resume · $percent%", "منتظر ادامهٔ انتقال · $percent٪")
                            else label("Transferring · $percent%", "در حال انتقال · $percent٪"))
                        addView(com.google.android.material.progressindicator.LinearProgressIndicator(context).apply {
                            progress = percent
                        }, LinearLayout.LayoutParams(-1, -2))
                    }
                    item.upload == null -> button(label("Accept file", "پذیرش فایل")) { files.accept() }
                    else -> caption(label("Waiting for approval…", "منتظر تأیید…"))
                }
                button(label("Cancel", "لغو")) { files.cancel() }
            } else {
                if (files.result == false) caption(label("Transfer stopped. Check both phones and Wi-Fi.", "انتقال متوقف شد. هر دو گوشی و وای‌فای را بررسی کنید."))
                if (files.result == true) caption(label("Transfer complete", "انتقال کامل شد"))
                if (devices.isEmpty()) button(label("Check for paired phones", "بررسی اتصال گوشی‌ها")) {
                    if (peers().isEmpty()) note(label("Connect both phones and update both apps.", "هر دو گوشی را وصل و برنامه‌ها را به‌روز کنید."))
                    render()
                }
                devices.forEach { (id, name) ->
                    button(label("Send photo to $name", "ارسال عکس به $name")) {
                        target = id
                        photo.launch(androidx.activity.result.PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                    button(label("Send file to $name", "ارسال فایل به $name")) {
                        target = id
                        pick.launch(arrayOf("*/*"))
                    }
                }
            }
        }
        panel.heading(label("App notifications", "اعلان برنامه‌ها"))
        options(panel)
    }
}
