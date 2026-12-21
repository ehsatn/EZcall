package app.ezcall.receiver

import android.content.Context
import app.ezcall.shared.R as SharedR

private const val unconfirmedSms = " Check the sending phone before retrying the unconfirmed SMS."

/** English notices from this app and the Android Sender, mapped to localized resources. */
internal val receiverNoticeResources: Map<String, Int> = mapOf(
    "Allow microphone access to take the call." to R.string.r_call_take_mic,
    "Android couldn't move the call." to R.string.r_call_could_not_move,
    "Allow Send SMS from the receiving phone in ezcall on Android." to R.string.r_sms_needs_permission,
    "Allow call control in ezcall on Android." to R.string.r_call_control_needed,
    "Enable Two-way Call Audio in EasyCall on the sending Android to make calls." to R.string.r_dial_two_way_needed,
    "Android could not confirm the SMS. Check Android before retrying." to R.string.r_sms_check_sender,
    "Android could not send the SMS. Check the SIM and permissions." to R.string.r_sms_sim_error,
    "Android couldn't answer the call. You can still answer on Android if it's ringing." to R.string.r_answer_failed,
    "Android couldn't place the call." to R.string.r_dial_failed,
    "Answering on the sending phone…" to R.string.r_answering,
    "Audio stopped. Continue the call on the sending phone." to R.string.r_audio_interrupted,
    "Android couldn't move call audio to the receiving phone. Use the sending phone." to R.string.r_audio_interrupted,
    "Android stopped capturing call audio." to R.string.r_audio_interrupted,
    "Android stopped receiving call audio." to R.string.r_audio_interrupted,
    "Call audio stopped on Android." to R.string.r_audio_interrupted,
    "Android couldn't start the Opus codec." to R.string.r_audio_codec_failed,
    "Call audio isn't running on Android. Set it up in ezcall on Android." to R.string.r_audio_setup_needed,
    "Bluetooth disconnected. Reconnecting…" to R.string.r_reconnecting,
    "Bluetooth scan failed. Trying again." to R.string.r_scan_failed,
    "Call audio is on the sending phone." to R.string.r_audio_sender,
    "Connecting…" to R.string.r_pair_connecting,
    "Call audio is on this phone." to R.string.r_audio_receiver,
    "Call audio returned to the sending phone." to R.string.r_audio_returned,
    "Call connected." to R.string.r_call_connected,
    "Call ended." to R.string.r_call_ended,
    "Call reconnected." to R.string.r_call_reconnect,
    "Call status was not confirmed. Check the sending phone." to R.string.r_call_unconfirmed,
    "Check the sending phone before retrying the unconfirmed SMS." to R.string.r_sms_uncertain_suffix,
    "Connected over Bluetooth" to R.string.r_bt_connected,
    "Connected over Bluetooth." to R.string.r_bt_confirm,
    "Connecting to the sending phone…" to R.string.r_connecting,
    "Connection test passed." to SharedR.string.ez_test_passed,
    "Could not establish a secure Bluetooth link. Check the pairing code and try again." to R.string.r_secure_failed,
    "Could not remove the saved link. Try again." to R.string.r_forget_failed,
    "Could not save relayed data on this phone." to R.string.r_save_failed,
    "Could not save the sync. Try again." to R.string.r_sync_save_failed,
    "Dialing from the sending phone…" to R.string.r_dialing,
    "Ending the call…" to R.string.r_ending,
    "Enter a phone number and a message of up to 1,024 UTF-8 bytes." to R.string.r_send_validation,
    "Enter a phone number and a shorter message." to R.string.r_sms_shorter,
    "Enter a valid phone number." to R.string.r_invalid_number,
    "Finish the current call on Android first." to R.string.r_finish_other_call,
    "Incoming call" to R.string.r_call_incoming,
    "Incoming calls" to R.string.r_channel_calls,
    "Incoming messages" to R.string.r_channel_messages,
    "Listening on this phone. Speak into the sending phone." to R.string.r_audio_listen,
    "Looking for the sending phone…" to R.string.r_searching,
    "Messages and contacts are up to date." to R.string.r_synced,
    "New relayed message" to R.string.r_new_relayed,
    "No SMS confirmation received. Check the sending phone before retrying." to R.string.r_send_unconfirmed,
    "Open ezcall to read it." to R.string.r_open_message_alert,
    "Open ezcall to view the call." to R.string.r_open_call_alert,
    "Pairing removed." to R.string.r_pair_removed,
    "Pairing timed out. Show a new QR code on the sending phone and scan again." to R.string.r_pair_timeout,
    "Receiver connection" to R.string.r_channel_link,
    "SMS sent." to R.string.r_sent,
    "Securing the Bluetooth link…" to R.string.r_securing,
    "Sending SMS…" to R.string.r_sending,
    SMS_CHECKING to SharedR.string.ez_sms_checking,
    "Choose an available SIM on the sending phone." to SharedR.string.ez_sim_unavailable,
    "Choose an available SIM, or set the default calling SIM in Android Settings." to R.string.r_default_call_sim_hint,
    "Some or all of the SMS could not be sent. Check Android before retrying." to R.string.r_sms_some_unsent,
    "Sync could not finish. Try again." to R.string.r_sync_peer_failed,
    "Sync failed. Try again." to R.string.r_sync_failed,
    "Sync timed out. Try again." to R.string.r_sync_timeout,
    "Schedule was not confirmed. Refresh scheduled messages before trying again." to R.string.sms_schedule_uncertain,
    "Could not change scheduled messages on the sending phone." to R.string.sms_schedule_failed,
    "SMS scheduled on the sending phone." to R.string.sms_schedule_saved,
    "Syncing messages and contacts…" to R.string.r_sync_progress,
    "Testing the connection…" to R.string.r_test_progress,
    "That number can't be dialed." to R.string.r_cant_dial,
    "The Bluetooth write timed out." to R.string.r_bt_timeout,
    "The call is no longer available on the receiving phone." to R.string.r_call_gone,
    "The call is no longer ringing." to R.string.r_ringing_ended,
    "The relay did not respond." to R.string.r_relay_no_response,
    "The saved pairing cannot be opened. Forget it and scan a fresh code." to R.string.r_open_pair_failed,
    "The sending phone could not complete the call action." to R.string.r_call_action_failed,
    "The sending phone could not send this SMS." to R.string.r_send_failed,
    "The sending phone did not answer the test." to R.string.r_test_failed,
    "The sending phone removed this link." to R.string.r_sender_unpaired,
    "This SMS is too long to send." to R.string.r_sms_too_long,
    "Turn on Bluetooth to receive calls and messages." to R.string.r_bt_off,
    "Wait for Android to finish sending the previous SMS." to R.string.r_sms_previous,
    "Waiting for the sending phone" to R.string.r_wait_sender,
    "Bluetooth audio setup timed out. Reconnecting…" to R.string.r_bt_audio_setup_timeout,
    "Syncing the latest changes…" to R.string.r_sync_latest,
    "Could not save the sharing change on this phone." to R.string.r_sharing_save_failed,
    "Could not save this SMS request on this phone." to R.string.r_sms_request_save_failed,
    SMS_NOT_SENT to R.string.r_sms_not_sent,
    // Messages the Android Sender sends in call_error, audio_stop, sms_result and sync errors.
    "This call is being handled on another device." to R.string.r_call_other_device,
    "This call is unavailable on this device." to R.string.r_call_unavailable_here,
    "End this call on Android." to R.string.r_call_end_on_sender,
    "Use Carrier code (USSD) in Phone Tools to send this code." to R.string.r_call_use_ussd,
    "Android could not decline the call with an SMS." to R.string.r_decline_sms_failed,
    "Android could not identify the caller or their SIM, or the message is too long." to R.string.r_decline_sms_invalid,
    "The call is no longer available to decline with an SMS." to R.string.r_decline_sms_gone,
    "Android could not confirm the call was declined. No reply was sent." to R.string.r_decline_sms_unconfirmed,
    "Call audio is unavailable on the receiver." to R.string.r_call_audio_unavailable,
    "Audio calibration timed out." to R.string.r_audio_calibration_timeout,
    "40 ms audio requires a compatible receiver and Bluetooth link." to R.string.r_audio_40ms_unsupported,
    "L2CAP audio is unavailable. Choose a different call audio connection or move the call audio to the Sender." to R.string.r_audio_coc_unavailable,
    "Wi-Fi call audio is unavailable. Check that both phones are on the same network or choose a different call audio connection." to R.string.r_audio_wifi_unavailable,
    "Relay stopped because Android blocked it from starting in the background. Open Receiver to start it again." to R.string.r_relay_stopped_background,
    "Relay stopped because Nearby devices permission is required." to R.string.r_relay_stopped_permission,
    "Relay stopped because location access is needed to scan for the sending phone." to R.string.r_relay_stopped_location,
    "Relay stopped because its notification could not be shown. Check notification settings." to R.string.r_relay_stopped_foreground,
    "Relay stopped because saved data could not be opened on this phone." to R.string.r_relay_stopped_vault
)

/** Marks free text received from the Sender so that the UI can label it as such. */
private const val SENDER_TEXT = "\u0000sender:"

/** Keeps known Sender messages as their English keys; marks any other Sender text for a localized prefix. */
internal fun senderNotice(text: String): String =
    if (text.isBlank() || text in receiverNoticeResources) text else SENDER_TEXT + text

internal fun Context.receiverNotice(notice: String): String {
    receiverNoticeResources[notice]?.let { return getString(it) }
    if (notice.startsWith(SENDER_TEXT)) {
        val raw = notice.removePrefix(SENDER_TEXT)
        if (raw.endsWith(unconfirmedSms)) {
            return getString(R.string.r_sender_message, raw.removeSuffix(unconfirmedSms)) + " " + getString(R.string.r_sms_uncertain_suffix)
        }
        return getString(R.string.r_sender_message, raw)
    }
    return if (notice.endsWith(unconfirmedSms)) {
        receiverNotice(notice.removeSuffix(unconfirmedSms)) + " " + getString(R.string.r_sms_uncertain_suffix)
    } else notice
}

internal fun handsetCallAudioAcknowledged(context: android.content.Context): Boolean =
    context.getSharedPreferences("call_warnings", android.content.Context.MODE_PRIVATE)
        .getBoolean("handset_audio", false)

internal fun acknowledgeHandsetCallAudio(context: android.content.Context) {
    context.getSharedPreferences("call_warnings", android.content.Context.MODE_PRIVATE)
        .edit().putBoolean("handset_audio", true).apply()
}
