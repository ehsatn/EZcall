package app.ezcall.receiver

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.ezcall.android.ModalSheetBuilder
import app.ezcall.android.RecordingMeta
import app.ezcall.android.RecordingStore
import com.google.android.material.R as M
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.CircularProgressIndicator
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Lists recordings recorded on the paired Sending phone. Downloads only happen over a direct
 * authenticated Wi-Fi connection and are stored in this phone's encrypted RecordingStore.
 */
internal class ReceiverRecordingsActivity : AppCompatActivity() {
    private val store by lazy { RecordingStore.get(applicationContext) }
    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ezcall-receiver-recordings-ui").apply { isDaemon = true }
    }
    private val state get() = ReceiverState
    private var content: LinearLayout? = null
    private var toolbar: MaterialToolbar? = null
    private var player: MediaPlayer? = null
    private var source: MediaDataSource? = null
    private var playingId: String? = null
    private var loadingPlayerId: String? = null
    private var localRecordings: List<RecordingMeta> = emptyList()
    private var localLoaded = false
    private var localReloadGeneration = 0L
    private var playbackGeneration = 0L
    private val stateListener = { render() }
    private val storeListener = { runOnUiThread { if (!isDestroyed) reloadLocal() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = column().apply { setBackgroundColor(tone(M.attr.colorSurface)) }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val side = dp(((resources.configuration.screenWidthDp - 600) / 2).coerceAtLeast(0))
            view.setPadding(bars.left + side, bars.top, bars.right + side, bars.bottom)
            insets
        }
        val bar = MaterialToolbar(this).apply {
            setTitle(R.string.r_recordings)
            navigationIcon = androidx.appcompat.content.res.AppCompatResources.getDrawable(this@ReceiverRecordingsActivity, R.drawable.receiver_back)
            navigationContentDescription = getString(androidx.appcompat.R.string.abc_action_bar_up_description)
            setNavigationOnClickListener { finish() }
        }
        toolbar = bar
        root.addView(bar, LinearLayout.LayoutParams(-1, dp(56)))
        val body = column().apply { setPaddingRelative(dp(16), dp(8), dp(16), dp(24)) }
        content = body
        root.addView(ScrollView(this).apply {
            addView(body)
            isFillViewport = true
        }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onStart() {
        super.onStart()
        state.listeners.add(stateListener)
        RecordingStore.addListener(storeListener)
        if (state.connected && state.recordingSupported && !state.recordingsLoading) {
            ReceiverService.current?.refreshRecordings()
        }
        reloadLocal()
        render()
    }

    override fun onStop() {
        stopPlayback()
        RecordingStore.removeListener(storeListener)
        state.listeners.remove(stateListener)
        super.onStop()
    }

    override fun onDestroy() {
        stopPlayback()
        worker.shutdown()
        super.onDestroy()
    }

    private fun reloadLocal() {
        val generation = ++localReloadGeneration
        runCatching {
            worker.execute {
                val loaded = runCatching { store.list() }.getOrDefault(emptyList())
                runOnUiThread {
                    if (isDestroyed || generation != localReloadGeneration) return@runOnUiThread
                    localRecordings = loaded
                    localLoaded = true
                    render()
                }
            }
        }
    }

    private fun render() {
        val view = content ?: return
        view.removeAllViews()
        val local = localRecordings
        if (playingId != null && local.none { it.id == playingId }) stopPlayback()
        val connected = state.connected
        view.addView(label(getString(R.string.r_recordings_detail), M.attr.colorOnSurfaceVariant, 14), fullWidth(bottom = 12))

        val refresh = MaterialButton(this, null, M.attr.materialButtonOutlinedStyle).apply {
            text = getString(R.string.r_recordings_refresh)
            minHeight = dp(48)
            isEnabled = connected && state.recordingSupported && !state.recordingsLoading
            setOnClickListener { ReceiverService.current?.refreshRecordings() }
        }
        view.addView(refresh, fullWidth(bottom = 10))

        (state.recordingsError ?: state.recordingDownloadError)?.takeIf { it.isNotBlank() }?.let { error ->
            view.addView(label(error, androidx.appcompat.R.attr.colorError, 14), fullWidth(bottom = 10))
        }
        if (state.recordingsLoading || !localLoaded) {
            view.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(CircularProgressIndicator(this@ReceiverRecordingsActivity).apply {
                    isIndeterminate = true
                    indicatorSize = dp(20)
                    trackThickness = dp(2)
                }, LinearLayout.LayoutParams(dp(24), dp(24)).apply { marginEnd = dp(10) })
                addView(label(getString(R.string.r_recordings_loading), M.attr.colorOnSurfaceVariant, 14))
            }, fullWidth(bottom = 10))
        }
        if (!connected) {
            view.addView(label(getString(R.string.r_recordings_connect), M.attr.colorOnSurfaceVariant, 14), fullWidth(bottom = 10))
        }

        val merged = linkedMapOf<String, Pair<RecordingMeta, Boolean>>()
        local.forEach { merged[it.id] = it to true }
        state.recordings.orEmpty().forEach { meta ->
            if (meta.id !in merged) merged[meta.id] = meta to false
        }
        if (merged.isEmpty()) {
            if (localLoaded) {
                view.addView(label(getString(R.string.r_recordings_empty), M.attr.colorOnSurfaceVariant, 14), fullWidth(top = 8))
            }
            return
        }
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
        merged.values.sortedByDescending { it.first.startedAt }.forEach { (meta, downloaded) ->
            val downloading = state.recordingDownloadId == meta.id
            val playing = playingId == meta.id
            val card = MaterialCardView(this).apply {
                radius = dp(20).toFloat()
                strokeWidth = 0
                cardElevation = 0f
                setCardBackgroundColor(tone(M.attr.colorSurfaceContainerLow))
                addView(column().apply {
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    addView(label(meta.label(), M.attr.colorOnSurface, 18))
                    val detail = "${dateFormat.format(Date(meta.startedAt))} · ${duration(meta.durationMs)} · ${size(meta.bytes)}"
                    addView(label(detail, M.attr.colorOnSurfaceVariant, 13), fullWidth(top = 2))
                    val status = when {
                        downloading -> getString(R.string.r_recordings_downloading)
                        downloaded -> getString(R.string.r_recordings_downloaded)
                        else -> getString(R.string.r_recordings_on_sender)
                    }
                    addView(label(status, if (downloaded) androidx.appcompat.R.attr.colorPrimary else M.attr.colorOnSurfaceVariant, 13), fullWidth(top = 4))
                    addView(LinearLayout(this@ReceiverRecordingsActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        if (downloaded) {
                            addView(MaterialButton(this@ReceiverRecordingsActivity, null, M.attr.materialButtonTonalStyle).apply {
                                text = getString(if (playing) R.string.r_recording_stop else R.string.r_recording_play)
                                minHeight = dp(44)
                                setOnClickListener { togglePlayback(meta) }
                            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(6) })
                            addView(MaterialButton(this@ReceiverRecordingsActivity, null, M.attr.materialButtonOutlinedStyle).apply {
                                text = getString(R.string.r_recording_delete)
                                minHeight = dp(44)
                                setOnClickListener { confirmDelete(meta) }
                            }, LinearLayout.LayoutParams(-2, -2))
                        } else {
                            addView(MaterialButton(this@ReceiverRecordingsActivity, null, M.attr.materialButtonTonalStyle).apply {
                                text = getString(R.string.r_recordings_download)
                                minHeight = dp(44)
                                isEnabled = connected && state.recordingSupported && state.recordingDownloadId == null
                                setOnClickListener {
                                    ReceiverService.current?.downloadRecording(meta)
                                }
                            }, LinearLayout.LayoutParams(-2, -2))
                        }
                    }, fullWidth(top = 8))
                })
            }
            view.addView(card, fullWidth(bottom = 12))
        }
    }

    private fun togglePlayback(meta: RecordingMeta) {
        if (playingId == meta.id) {
            stopPlayback()
            render()
            return
        }
        stopPlayback()
        val generation = ++playbackGeneration
        loadingPlayerId = meta.id
        render()
        val queued = runCatching {
            worker.execute {
                val opened = runCatching { store.dataSource(meta.id) }
                runOnUiThread {
                    if (isDestroyed || generation != playbackGeneration || loadingPlayerId != meta.id) {
                        runCatching { opened.getOrNull()?.close() }
                        return@runOnUiThread
                    }
                    val data = opened.getOrNull()
                    if (data == null) {
                        loadingPlayerId = null
                        Toast.makeText(this, R.string.r_recordings_play_failed, Toast.LENGTH_SHORT).show()
                        render()
                        return@runOnUiThread
                    }
                    startPlayer(meta, data)
                }
            }
        }
        if (queued.isFailure && generation == playbackGeneration) {
            loadingPlayerId = null
            Toast.makeText(this, R.string.r_recordings_play_failed, Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun startPlayer(meta: RecordingMeta, data: MediaDataSource) {
        val player = MediaPlayer()
        this.player = player
        this.source = data
        try {
            player.setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build())
            player.setDataSource(data)
            player.setOnPreparedListener {
                if (this.player === player) {
                    loadingPlayerId = null
                    playingId = meta.id
                    runCatching { player.start() }
                    if (!isDestroyed) render()
                }
            }
            player.setOnCompletionListener {
                if (this.player === player) {
                    stopPlayback()
                    if (!isDestroyed) render()
                }
            }
            player.setOnErrorListener { _, _, _ ->
                if (this.player === player) {
                    stopPlayback()
                    if (!isDestroyed) {
                        Toast.makeText(this, R.string.r_recordings_play_failed, Toast.LENGTH_SHORT).show()
                        render()
                    }
                }
                true
            }
            player.prepareAsync()
            render()
        } catch (_: Throwable) {
            stopPlayback()
            Toast.makeText(this, R.string.r_recordings_play_failed, Toast.LENGTH_SHORT).show()
            render()
        }
    }

    private fun stopPlayback() {
        playbackGeneration++
        playingId = null
        loadingPlayerId = null
        val active = player
        player = null
        if (active != null) {
            runCatching { active.stop() }
            runCatching { active.reset() }
            runCatching { active.release() }
        }
        val activeSource = source
        source = null
        runCatching { activeSource?.close() }
    }

    private fun confirmDelete(meta: RecordingMeta) {
        ModalSheetBuilder(this).setTitle(R.string.r_recording_delete_title)
            .setMessage(R.string.r_recording_delete_detail)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.r_recording_delete) { _, _ ->
                if (playingId == meta.id || loadingPlayerId == meta.id) stopPlayback()
                deleteLocal(meta)
            }.show()
    }

    private fun deleteLocal(meta: RecordingMeta) {
        runCatching {
            worker.execute {
                runCatching { store.delete(meta.id) }
                runOnUiThread {
                    if (!isDestroyed) {
                        reloadLocal()
                        render()
                    }
                }
            }
        }
    }

    private fun label(value: String, attribute: Int, sizeSp: Int) = TextView(this).apply {
        text = value
        textSize = sizeSp.toFloat()
        setTextColor(MaterialColors.getColor(this, attribute))
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun fullWidth(top: Int = 0, bottom: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply {
        topMargin = dp(top)
        bottomMargin = dp(bottom)
    }
    private fun tone(attribute: Int) = MaterialColors.getColor(window.decorView, attribute)
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()

    private fun duration(ms: Long): String {
        val seconds = (ms / 1000).coerceAtLeast(1)
        val hours = seconds / 3600
        val minutes = seconds % 3600 / 60
        val rest = seconds % 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, rest)
        else String.format(Locale.ROOT, "%d:%02d", minutes, rest)
    }

    private fun size(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(this, bytes)
}
