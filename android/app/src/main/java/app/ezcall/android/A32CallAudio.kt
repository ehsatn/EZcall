package app.ezcall.android

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build

/** A325F reported one modem input but no output even during an answered cellular call. */
internal object A32CallAudio {
    fun matches(sdk: Int, model: String?, build: String?) =
        sdk == 33 && model == "SM-A325F" && build == "A325FXXSCDYB2"

    fun device() = matches(Build.VERSION.SDK_INT, Build.MODEL, Build.VERSION.INCREMENTAL)

    fun selected(context: Context) = device() && CallAudio.Setup.method(context) == CallAudio.Setup.Method.ROOT

    fun allowsRedirect(uid: Int, path: SimPath, redirect: Boolean, isolated: Boolean,
                       method: HandsetMethod, micTrial: Boolean) =
        uid == 0 && path == SimPath.SYSTEM && redirect && isolated && method == HandsetMethod.MUTE && !micTrial

    fun allows(uid: Int, path: SimPath, normal: Boolean, isolated: Boolean, method: HandsetMethod,
               micTrial: Boolean) = uid == 0 && normal && isolated && method == HandsetMethod.MUTE &&
        !micTrial && (path == SimPath.RX || path == SimPath.CALL_RX)
}

/** Try to discover a missing modem output after starting capture on two Android 13 builds. */
internal object Samsung13Recorder {
    fun selected(context: Context) = A22CallAudio.selected(context) || A32CallAudio.selected(context)

    fun savedRedirect(route: CallAudioCalibration.Route?, media: CallMedia) =
        route != null && !route.normal && route.sim == SimPath.SYSTEM && route.method == HandsetMethod.MUTE &&
            route.media == media && !route.internet

    fun canProbe(inCall: Boolean, rx: Int?, tx: Int?, authorized: Boolean) =
        inCall && authorized && rx == 1 && (tx == 0 || tx == 1)

    // Optional on Android 13. A missing method never implies that the route is correct.
    @android.annotation.SuppressLint("SoonBlockedPrivateApi")
    private fun nativeRouteMethod(): java.lang.reflect.Method? {
        val uid = android.os.Process.myUid()
        if (!(A32CallAudio.device() && uid == 0 || A22CallAudio.shellDevice() && uid == 2000)) return null
        return runCatching {
            AudioTrack::class.java.getDeclaredMethod("native_getRoutedDeviceId").apply { isAccessible = true }
        }.getOrNull()
    }

    private val nativeRoute by lazy { nativeRouteMethod() }

    // AudioTrack can return null when AudioManager has not cached a newly added device.
    // Accept only an actual native route matching the unique telephony sink from AudioSystem.
    fun nativeMatch(track: AudioTrack, expected: AudioDeviceInfo?): AudioDeviceInfo? {
        if (expected == null || !expected.isSink || expected.id <= 0 ||
            expected.type != AudioDeviceInfo.TYPE_TELEPHONY) return null
        return runCatching { expected.takeIf { nativeRoute?.invoke(track) == it.id } }.getOrNull()
    }

    // Android 13 AudioManager refuses to build the PSTN track if either port was absent at
    // enumeration. Request its call-assistant policy directly after the recorder is running.
    // The flags alone prove nothing. Only a routed modem sink can receive non-silent frames.
    fun policyTrack(format: AudioFormat): AudioTrack {
        val attributes = AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        AudioAttributes.Builder::class.java.getMethod("setSystemUsage", Integer.TYPE)
            .invoke(attributes, 17) // USAGE_CALL_ASSISTANT
        val builder = AudioTrack.Builder().setAudioAttributes(attributes.build()).setAudioFormat(format)
        AudioTrack.Builder::class.java.getMethod("setCallRedirectionMode", Integer.TYPE)
            .invoke(builder, 1) // CALL_REDIRECT_PSTN
        return builder.build()
    }
}
