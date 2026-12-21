package app.ezcall.receiver

/**
 * The Android Receiver does not advertise `lan_pcm_10`. It recognizes an explicit raw 10 ms
 * PCM offer only for compatibility with a peer that requests it, and only on the unpinned
 * Wi-Fi path where UDP carries the raw uplink. Pinned `wifi` media uses Opus in both
 * directions; accepting raw there would leave the peer expecting PCM while this Receiver can
 * only send Opus, so pinned explicit raw offers are rejected.
 */
internal object ReceiverLanPcm {
    const val ADVERTISED = false

    fun acceptsExplicitOffer(offered: Boolean, pinnedWifi: Boolean): Boolean =
        offered && !pinnedWifi
}
