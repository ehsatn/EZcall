package app.ezcall.android

import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import androidx.core.text.BidiFormatter
import androidx.core.text.TextDirectionHeuristicsCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import app.ezcall.shared.R
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.zip.ZipFile

private fun UpdateMessage.text(activity: AppCompatActivity, vararg args: Any): String {
    val resource = when (this) {
        UpdateMessage.TITLE -> R.string.ez_update_title
        UpdateMessage.CHECKING -> R.string.ez_update_checking
        UpdateMessage.CURRENT -> R.string.ez_update_current
        UpdateMessage.AVAILABLE -> R.string.ez_update_available
        UpdateMessage.DOWNLOAD -> R.string.ez_update_download
        UpdateMessage.DOWNLOADING -> R.string.ez_update_downloading
        UpdateMessage.UNAVAILABLE -> R.string.ez_update_unavailable
        UpdateMessage.NETWORK -> R.string.ez_update_network
        UpdateMessage.INVALID -> R.string.ez_update_invalid
        UpdateMessage.SIGNATURE -> R.string.ez_update_signature
        UpdateMessage.INCOMPATIBLE -> R.string.ez_update_incompatible
        UpdateMessage.PERMISSION -> R.string.ez_update_permission
        UpdateMessage.SETTINGS -> R.string.ez_update_settings
        UpdateMessage.INSTALL -> R.string.ez_update_install
        UpdateMessage.READY -> R.string.ez_update_ready
        UpdateMessage.INSTALL_FAILED -> R.string.ez_update_install_failed
    }
    return activity.getString(resource, *args)
}

class UpdateFileProvider : FileProvider()

class UpdatePrompt(
    private val activity: AppCompatActivity,
    private val role: UpdateRole,
    private val latest: (UpdateRole, String) -> ReleaseUpdate? = UpdateReleases::latest
) : DefaultLifecycleObserver {
    private val packages = activity.packageManager
    private var dialog: ModalSheetDialog? = null
    private var worker: Thread? = null
    private var stagedApk: File? = null
    private var waitingForInstallPermission: ReleaseUpdate? = null
    private var selectedRelease: ReleaseUpdate? = null
    private var checking = false
    private var rotationState: Bundle? = null
    private var afterRestore: (() -> Unit)? = null

    init {
        activity.lifecycle.addObserver(this)
    }

    fun check() {
        if (dialog?.isShowing == true) return
        selectedRelease = null
        checking = true
        run(UpdateMessage.CHECKING, UpdateMessage.NETWORK, operation = {
            latest(role, installed().versionName.orEmpty())
        }) { release ->
            if (release == null) {
                show(UpdateMessage.CURRENT)
            } else {
                offerDownload(release)
            }
        }
    }

    fun savePending(): Bundle? {
        rotationState?.let { return it }
        val waiting = waitingForInstallPermission
        val visible = dialog?.isShowing == true
        val release = waiting ?: selectedRelease?.takeIf { visible }
        if (release == null) return Bundle().takeIf { visible && checking && worker != null }
            ?.apply { putBoolean("checking", true) }
        return Bundle().apply {
            putBoolean("waitingForPermission", waiting != null)
            putString("version", release.version)
            putString("url", release.url.toString())
            putLong("size", release.size)
            putByteArray("sha256", release.sha256)
        }
    }

    fun restorePending(state: Bundle) {
        if (state.getBoolean("checking")) {
            afterRestore = ::check
            return
        }
        val version = state.getString("version") ?: return
        val url = state.getString("url")?.let { runCatching { URI(it) }.getOrNull() } ?: return
        val size = state.getLong("size").takeIf { it > 0 } ?: return
        val hash = state.getByteArray("sha256")?.takeIf { it.size == 32 } ?: return
        val release = ReleaseUpdate(version, url, size, hash)
        if (state.getBoolean("waitingForPermission", true)) waitingForInstallPermission = release
        else afterRestore = { offerDownload(release) }
    }

    override fun onResume(owner: LifecycleOwner) {
        afterRestore?.let { resume ->
            afterRestore = null
            resume()
        }
        val release = waitingForInstallPermission ?: return
        waitingForInstallPermission = null
        if (packages.canRequestPackageInstalls()) download(release) else offerDownload(release)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (activity.isChangingConfigurations) rotationState = savePending()
        worker?.interrupt()
        worker = null
        checking = false
        selectedRelease = null
        dialog?.dismiss()
        dialog = null
        discardStagedApk()
    }

    private fun offerDownload(release: ReleaseUpdate) {
        show(UpdateMessage.AVAILABLE, formatVersion(release), action = UpdateMessage.DOWNLOAD, release = release) {
            if (packages.canRequestPackageInstalls()) download(release) else askInstallPermission(release)
        }
    }

    private fun askInstallPermission(release: ReleaseUpdate) {
        show(UpdateMessage.PERMISSION, action = UpdateMessage.SETTINGS, release = release) {
            try {
                waitingForInstallPermission = release
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${activity.packageName}".toUri()))
            } catch (_: RuntimeException) {
                waitingForInstallPermission = null
                show(UpdateMessage.INSTALL_FAILED)
            }
        }
    }

    private fun download(release: ReleaseUpdate) {
        selectedRelease = release
        run(UpdateMessage.DOWNLOADING, UpdateMessage.NETWORK, discard = { it.parentFile?.deleteRecursively() },
            operation = {
                val root = File(activity.cacheDir, "updates").apply { mkdirs() }
                val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000
                root.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
                val directory = Files.createTempDirectory(root.toPath(), "apk-").toFile()
                val file = File(directory, "${role.assetPrefix}-${release.version}.apk")
                try {
                    file.outputStream().use { UpdateReleases.download(release, it) }
                    verifyApk(file, release)
                    file
                } catch (error: Exception) {
                    directory.deleteRecursively()
                    throw error
                }
            }
        ) { file ->
            stagedApk = file
            show(UpdateMessage.READY, formatVersion(release), action = UpdateMessage.INSTALL, release = release) {
                if (packages.canRequestPackageInstalls()) install(file) else askInstallPermission(release)
            }
                .setOnDismissListener { discardStagedApk() }
        }
    }

    private fun install(file: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.updates", file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val installer = packages.queryIntentActivities(intent,
                PackageManager.MATCH_DEFAULT_ONLY or PackageManager.MATCH_SYSTEM_ONLY).firstOrNull()
                ?: throw UpdateProblem(UpdateMessage.INSTALL_FAILED)
            intent.setClassName(installer.activityInfo.packageName, installer.activityInfo.name)
            activity.startActivity(intent)
            stagedApk = null // The Android installer can read the file after the activity stops.
        } catch (_: Exception) {
            show(UpdateMessage.INSTALL_FAILED)
        }
    }

    private fun verifyApk(file: File, release: ReleaseUpdate) {
        val current = installed()
        val apk = packages.getPackageArchiveInfo(file.absolutePath, updateSigningFlags())
            ?: throw UpdateProblem(UpdateMessage.INVALID)
        validateUpdateIdentity(apk, current, release.version)
        val app = apk.applicationInfo ?: throw UpdateProblem(UpdateMessage.INVALID)
        val abis = ZipFile(file).use { zip ->
            zip.entries().asSequence().filter { it.name.startsWith("lib/") && it.name.endsWith(".so") }
                .map { it.name.removePrefix("lib/").substringBefore('/') }.toSet()
        }
        if (!updateIsCompatible(app.minSdkVersion, Build.VERSION.SDK_INT, abis, Build.SUPPORTED_ABIS.toSet())) {
            throw UpdateProblem(UpdateMessage.INCOMPATIBLE)
        }
    }

    private fun installed(): PackageInfo =
        packages.getPackageInfo(activity.packageName, updateSigningFlags())

    private fun formatVersion(release: ReleaseUpdate) =
        BidiFormatter.getInstance(activity.resources.configuration.locales[0])
            .unicodeWrap(release.version, TextDirectionHeuristicsCompat.LTR)

    private fun discardStagedApk() {
        stagedApk?.parentFile?.deleteRecursively()
        stagedApk = null
    }

    private fun show(message: UpdateMessage, vararg args: Any, action: UpdateMessage? = null, release: ReleaseUpdate? = null,
                     onAction: () -> Unit = {}): ModalSheetDialog {
        selectedRelease = release
        val builder = ModalSheetBuilder(activity).setTitle(UpdateMessage.TITLE.text(activity))
            .setMessage(message.text(activity, *args))
        if (action == null) {
            builder.setPositiveButton(android.R.string.ok, null)
        } else {
            builder.setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(action.text(activity)) { _, _ -> onAction() }
        }
        return builder.show().also { dialog = it }
    }

    private fun <T> run(status: UpdateMessage, failure: UpdateMessage, discard: (T) -> Unit = {},
                        operation: () -> T, finished: (T) -> Unit) {
        val progress = ModalSheetBuilder(activity).setTitle(UpdateMessage.TITLE.text(activity))
            .setMessage(status.text(activity)).setNegativeButton(android.R.string.cancel, null).create()
        val task = Thread {
            val result = try { Result.success(operation()) } catch (error: Exception) { Result.failure(error) }
            val ran = Thread.currentThread()
            activity.runOnUiThread {
                if (worker !== ran) {
                    result.onSuccess(discard)
                    return@runOnUiThread
                }
                worker = null
                checking = false
                progress.dismiss()
                if (activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    result.fold(finished) { show((it as? UpdateProblem)?.reason ?: failure) }
                } else {
                    result.onSuccess(discard)
                }
            }
        }
        fun cancel() {
            if (worker === task) worker = null
            task.interrupt()
        }
        progress.setOnCancelListener { cancel() }
        progress.show()
        progress.getButton(DialogInterface.BUTTON_NEGATIVE).setOnClickListener { cancel(); progress.dismiss() }
        dialog = progress
        worker = task
        task.start()
    }
}

@Suppress("DEPRECATION")
private fun updateSigningFlags() =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) PackageManager.GET_SIGNING_CERTIFICATES
    else PackageManager.GET_SIGNATURES

@Suppress("DEPRECATION")
private fun PackageInfo.updateSigners() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
    signingInfo?.apkContentsSigners?.toSet().orEmpty()
} else {
    signatures?.toSet().orEmpty()
}

fun validateUpdateIdentity(apk: PackageInfo, current: PackageInfo, version: String) {
    if (apk.packageName != current.packageName || apk.versionName != version ||
        PackageInfoCompat.getLongVersionCode(apk) <= PackageInfoCompat.getLongVersionCode(current)) {
        throw UpdateProblem(UpdateMessage.INVALID)
    }
    val apkSigners = apk.updateSigners()
    if (apkSigners.isEmpty() || apkSigners != current.updateSigners()) {
        throw UpdateProblem(UpdateMessage.SIGNATURE)
    }
}
