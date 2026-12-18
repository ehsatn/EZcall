package app.ezcall.android

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep
import androidx.core.content.pm.PackageInfoCompat
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess
import rikka.shizuku.Shizuku

@Keep
class ShizukuAudioLauncher(private val context: Context) : IShizukuAudioLauncher.Stub() {
    override fun start(port: Int, token: ByteArray) {
        check(Binder.getCallingUid() == context.applicationInfo.uid)
        val uid = Process.myUid()
        check(supportsUid(uid))
        val apk = context.applicationInfo.sourceDir
        val command = if (uid == 0) CallAudio.Setup.rootLaunchCommand(apk, port, token)
            else CallAudio.Setup.launchCommand(apk, port, token)
        CallAudio.Setup.runLauncher("/system/bin/sh", command, 3)
    }

    override fun grantSmsDeletion() {
        val app = context.applicationInfo
        check(Binder.getCallingUid() == app.uid && supportsUid(Process.myUid()))
        CallAudio.Setup.runLauncher("/system/bin/sh", SenderSmsInbox.deleteAccessCommand(app.packageName, app.uid), 5)
    }

    override fun destroy() {
        check(Binder.getCallingUid() == Process.myUid())
        exitProcess(0)
    }

    internal companion object {
        // Android's shell UID is also 2000 before Process.SHELL_UID became public in API 29.
        fun isShell(uid: Int) = uid == 2000

        fun supportsUid(uid: Int) = uid == 0 || isShell(uid)

        // The app grant and the debugging service's own audio privileges are independent.
        fun restrictedAudio(uid: Int, permission: (String) -> Int) =
            isShell(uid) && listOf("CALL_AUDIO_INTERCEPTION", "CAPTURE_AUDIO_OUTPUT", "MODIFY_AUDIO_ROUTING")
                .any { permission("android.permission.$it") == PackageManager.PERMISSION_DENIED }

        fun supported() = !Shizuku.isPreV11() && Shizuku.getVersion() >= 13 &&
            supportsUid(Shizuku.getUid())

        fun issue() = runCatching {
            when {
                !Shizuku.pingBinder() -> AudioSetupDiagnostics.ShizukuIssue.INACTIVE
                !supported() -> AudioSetupDiagnostics.ShizukuIssue.UNSUPPORTED
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> AudioSetupDiagnostics.ShizukuIssue.DENIED
                else -> null
            }
        }.getOrElse { AudioSetupDiagnostics.ShizukuIssue.REQUEST_FAILED }

        fun authorized() = issue() == null

        fun launch(context: Context, port: Int, token: ByteArray, interactive: Boolean) =
            useLauncher(context, interactive && XiaomiBackground.applies()) { it.start(port, token) }

        fun grantSmsDeletion(context: Context) = useLauncher(context) { it.grantSmsDeletion() }

        private fun useLauncher(context: Context, slowStart: Boolean = false, action: (IShizukuAudioLauncher) -> Unit) {
            check(authorized())
            val args = Shizuku.UserServiceArgs(ComponentName(context, ShizukuAudioLauncher::class.java))
                .processNameSuffix("audio_launcher").daemon(false)
                .version(PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0)).toInt())
            val bound = CompletableFuture<IShizukuAudioLauncher>()
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                    bound.complete(IShizukuAudioLauncher.Stub.asInterface(binder))
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    bound.completeExceptionally(IOException("Shizuku disconnected"))
                }
            }
            try {
                Shizuku.bindUserService(args, connection)
                // Allow a slow Xiaomi cold start, never replay a privileged action.
                val service = bound.get(if (slowStart) 12L else 7L, TimeUnit.SECONDS)
                action(service)
            } finally {
                runCatching { Shizuku.unbindUserService(args, connection, true) }
                runCatching { Shizuku.unbindUserService(args, connection, false) }
            }
        }
    }
}
