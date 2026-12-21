package app.ezcall.android

import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Wire and validation model for the sender-hosted local Wi-Fi hotspot used for direct call audio.
 * Credentials travel only inside authenticated control frames and are never placed in status objects,
 * diagnostics or logs.
 */
internal object LocalHotspotProtocol {
    const val CAPABILITY = "lan_hotspot"
    const val MESSAGE = "local_hotspot"
    const val REPORT = "local_hotspot_report"
    const val MAX_HOSTS = 4
    const val MAX_SSID_BYTES = 32
    const val MIN_PASSWORD = 8
    const val MAX_PASSWORD = 63
    const val MAX_REASON = 32

    const val OUTCOME_JOINED = "joined"
    const val OUTCOME_LEFT = "left"
    const val OUTCOME_LOST = "lost"
    const val OUTCOME_FAILED = "failed"
    const val OUTCOME_AUTH_FAILED = "auth_failed"

    val states = setOf("starting", "ready", "unavailable", "stopped")
    val securityTypes = setOf("wpa2", "wpa3")

    fun validSsid(value: String) = value.isNotBlank() &&
        value.toByteArray(Charsets.UTF_8).size in 1..MAX_SSID_BYTES &&
        value.none { it.isISOControl() }

    fun validPassword(value: String) = value.length in MIN_PASSWORD..MAX_PASSWORD &&
        value.all { it in ' '..'~' } && value.toByteArray(Charsets.UTF_8).size <= MAX_PASSWORD

    fun validHost(value: String) = hostPattern.matches(value) && LanAudio.parseAddress(value) != null

    fun validReason(value: String) = value.length in 1..MAX_REASON &&
        value.all { it.isLetterOrDigit() || it == '_' || it == '-' }

    private val hostPattern = Regex("[0-9]{1,3}(?:\\.[0-9]{1,3}){3}")
}

internal data class HotspotCredentials(
    val ssid: String,
    val password: String,
    val security: String,
) {
    val valid: Boolean
        get() = LocalHotspotProtocol.validSsid(ssid) &&
            LocalHotspotProtocol.validPassword(password) &&
            security in LocalHotspotProtocol.securityTypes

    fun write(packet: JSONObject): JSONObject = packet
        .put("ssid", ssid)
        .put("password", password)
        .put("security", security)

    /** Keep secrets out of any accidental string interpolation or logging. */
    override fun toString() = "HotspotCredentials(ssid=<redacted>, password=<redacted>, security=$security)"

    companion object {
        fun read(packet: JSONObject): HotspotCredentials? {
            val ssid = packet.opt("ssid") as? String ?: return null
            val password = packet.opt("password") as? String ?: return null
            val security = packet.opt("security") as? String ?: return null
            return HotspotCredentials(ssid, password, security).takeIf { it.valid }
        }
    }
}

internal enum class HotspotOfferState(val wire: String) {
    STARTING("starting"), READY("ready"), UNAVAILABLE("unavailable"), STOPPED("stopped");

    companion object {
        fun read(value: String?) = entries.firstOrNull { it.wire == value }
    }
}

internal data class HotspotOffer(
    val revision: Int,
    val state: HotspotOfferState,
    val credentials: HotspotCredentials? = null,
    val hosts: List<String> = emptyList(),
    val reason: String? = null,
) {
    fun write(packet: JSONObject): JSONObject = packet.apply {
        put("revision", revision)
        put("state", state.wire)
        when (state) {
            HotspotOfferState.READY -> {
                val credentials = checkNotNull(credentials)
                credentials.write(this)
                put("hosts", JSONArray(hosts))
            }
            else -> {
                if (hosts.isNotEmpty()) put("hosts", JSONArray(hosts))
                reason?.let { put("reason", it) }
            }
        }
    }

    override fun toString() =
        "HotspotOffer(revision=$revision, state=$state, credentials=${if (credentials == null) "none" else "redacted"}, " +
            "hosts=$hosts, reason=$reason)"

    companion object {
        fun read(packet: JSONObject): HotspotOffer? {
            val revision = (packet.opt("revision") as? Int)?.takeIf { it > 0 } ?: return null
            val state = HotspotOfferState.read(packet.opt("state") as? String) ?: return null
            val rawReason = packet.opt("reason")
            val reason = if (rawReason == null) null else {
                (rawReason as? String)?.takeIf(LocalHotspotProtocol::validReason) ?: return null
            }
            val rawHosts = packet.optJSONArray("hosts")
            if (rawHosts != null && rawHosts.length() > LocalHotspotProtocol.MAX_HOSTS) return null
            val hosts = buildList {
                if (rawHosts != null) {
                    for (index in 0 until rawHosts.length()) {
                        val host = rawHosts.opt(index) as? String ?: return null
                        if (!LocalHotspotProtocol.validHost(host)) return null
                        add(host)
                    }
                }
            }.distinct()
            val credentials = if (state == HotspotOfferState.READY) {
                HotspotCredentials.read(packet) ?: return null
            } else {
                if (packet.has("ssid") || packet.has("password") || packet.has("security")) return null
                null
            }
            return HotspotOffer(revision, state, credentials, hosts, reason)
        }
    }
}

internal data class HotspotReport(
    val revision: Int,
    val outcome: String,
) {
    fun write(packet: JSONObject): JSONObject = packet.put("revision", revision).put("outcome", outcome)

    companion object {
        val outcomes = setOf(
            LocalHotspotProtocol.OUTCOME_JOINED,
            LocalHotspotProtocol.OUTCOME_LEFT,
            LocalHotspotProtocol.OUTCOME_LOST,
            LocalHotspotProtocol.OUTCOME_FAILED,
            LocalHotspotProtocol.OUTCOME_AUTH_FAILED,
        )

        fun read(packet: JSONObject): HotspotReport? {
            val revision = (packet.opt("revision") as? Int)?.takeIf { it > 0 } ?: return null
            val outcome = (packet.opt("outcome") as? String)?.takeIf { it in outcomes } ?: return null
            return HotspotReport(revision, outcome)
        }
    }
}

/** Pure validation and redaction checks shared by sender, receiver and tests. */
internal object HotspotPolicy {
    fun redactForStatus(offer: HotspotOffer?): String = offer?.state?.wire ?: "none"

    fun mayExposeCredentials(authenticated: Boolean, receiverSupportsCapability: Boolean, senderSupports: Boolean) =
        authenticated && receiverSupportsCapability && senderSupports

    fun generateCredentials(random: SecureRandom = SecureRandom(), security: String = "wpa2"): HotspotCredentials {
        val suffix = randomBytes(random, 5).joinToString("") { "%02x".format(it) }
        val alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        val password = buildString(24) {
            repeat(24) { append(alphabet[random.nextInt(alphabet.length)]) }
        }
        return HotspotCredentials("EZcall-$suffix", password, security)
    }

    private fun randomBytes(random: SecureRandom, count: Int) = ByteArray(count).also(random::nextBytes)
}

/** Status shown in the advanced screens. It intentionally carries no credentials. */
internal enum class LocalHotspotStatus(val wire: String) {
    OFF("off"), STARTING("starting"), ACTIVE("active"), RETRYING("retrying"),
    PERMISSION_REQUIRED("permission"), UNAVAILABLE("unavailable")
}

internal data class LocalHotspotSnapshot(
    val status: LocalHotspotStatus = LocalHotspotStatus.OFF,
    val security: String? = null,
    val revision: Int = 0,
    val restarts: Int = 0,
    val rotations: Int = 0,
    val retries: Int = 0,
    val reason: String? = null,
    val nextRetryAt: Long? = null,
    val hostCount: Int = 0,
) {
    override fun toString() = "LocalHotspotSnapshot(status=$status, security=$security, revision=$revision, " +
        "restarts=$restarts, rotations=$rotations, retries=$retries, reason=$reason, nextRetryAt=$nextRetryAt, " +
        "hostCount=$hostCount)"
}

internal sealed interface SenderHotspotAction {
    data class Start(val rotate: Boolean) : SenderHotspotAction
    data object Stop : SenderHotspotAction
    data class Advertise(val offer: HotspotOffer) : SenderHotspotAction
}

internal enum class LocalHotspotCallPhase { IDLE, RINGING, DIALING, ACTIVE }

internal data class SenderHotspotDemand(
    val stopped: Boolean = false,
    val manuallySuppressed: Boolean = false,
    val configured: Boolean = false,
    val capableReceiver: Boolean = false,
    val preferredReceiver: Boolean = false,
    val callPhase: LocalHotspotCallPhase = LocalHotspotCallPhase.IDLE,
    val holdActive: Boolean = false,
    val outageRetained: Boolean = false,
) {
    override fun toString() =
        "SenderHotspotDemand(stopped=$stopped, suppressed=$manuallySuppressed, configured=$configured, " +
            "capable=$capableReceiver, preferred=$preferredReceiver, call=$callPhase, hold=$holdActive, " +
            "outage=$outageRetained)"
}

/** Pure demand policy: no automatic hotspot for an idle link, only calls, bounded holds or outage grace. */
internal object SenderHotspotPolicy {
    fun wanted(demand: SenderHotspotDemand): Boolean {
        if (demand.stopped || demand.manuallySuppressed || !demand.configured) return false
        if (demand.holdActive && demand.capableReceiver) return true
        if (demand.callPhase == LocalHotspotCallPhase.IDLE) return false
        if (demand.capableReceiver && demand.preferredReceiver) return true
        return demand.outageRetained
    }
}

/** Bounded timer helper so a clamp longer than 60 seconds reschedules from the controller's next wake time. */
internal object LocalHotspotRetryTiming {
    const val MAX_SCHEDULE_MS = 60_000L

    fun clampedDelay(now: Long, at: Long): Long =
        (at - now).coerceAtLeast(0L).coerceAtMost(MAX_SCHEDULE_MS)

    fun stillPending(now: Long, nextWakeAt: Long?): Boolean = nextWakeAt != null && nextWakeAt > now
}

/** Derives manual-network hotspot suppression from the latest reported state, with a pending command override. */
internal object SenderHotspotSuppression {
    fun suppressed(pendingCommand: Boolean?, reportedHotspot: Boolean?): Boolean =
        pendingCommand ?: (reportedHotspot == true)
}

internal enum class SenderHotspotHealth { HEALTHY, WAITING, STOPPED }

/** Health probe validates the reservation, Wi-Fi radio and hotspot interface address, not just a non-null handle. */
internal object SenderHotspotHealthPolicy {
    const val MISSING_INTERFACE_LIMIT = 2

    fun check(reservationPresent: Boolean, wifiEnabled: Boolean, hosts: List<String>,
              consecutiveMissing: Int): SenderHotspotHealth {
        if (!reservationPresent || !wifiEnabled) return SenderHotspotHealth.STOPPED
        if (hosts.none(LocalHotspotProtocol::validHost)) {
            return if (consecutiveMissing + 1 >= MISSING_INTERFACE_LIMIT) SenderHotspotHealth.STOPPED
            else SenderHotspotHealth.WAITING
        }
        return SenderHotspotHealth.HEALTHY
    }
}

/**
 * Ties an intentional LocalOnlyHotspot close to the specific start token. Closing invalidates pending starts
 * and marks the active token intentionally stopped so a later real stop for a new reservation is never swallowed.
 */
internal class HotspotStartTracker {
    private var generation = 0
    private var activeToken: Int? = null
    private val intentionalStops = mutableSetOf<Int>()

    fun begin(): Int {
        generation++
        if (intentionalStops.size > 16) intentionalStops.removeAll { it < generation - 16 }
        return generation
    }

    fun isCurrent(token: Int): Boolean = token == generation

    fun invalidate() { generation++ }

    fun activeToken(): Int? = activeToken

    fun markStarted(token: Int): Boolean {
        if (token != generation) return false
        activeToken = token
        return true
    }

    fun clearActive(token: Int) {
        if (activeToken == token) activeToken = null
    }

    /** Invalidates a pending start or marks the active reservation as deliberately closed. */
    fun stopIntentionally(preferredToken: Int? = activeToken): Boolean {
        val token = preferredToken ?: activeToken ?: generation.takeIf { it != 0 }
        val hadReservation = activeToken != null
        if (token != null) {
            intentionalStops += token
            if (token == generation) generation++
        }
        activeToken = null
        return hadReservation
    }

    /** Returns true for an intentional stop of a known token; stale callbacks are ignored separately. */
    fun consumeIntentional(token: Int): Boolean = intentionalStops.remove(token)
}

/**
 * Sender-side hotspot lifecycle. Platform code owns the actual reservation and calls these callbacks.
 * Every start gets fresh system-generated credentials; revision strictly increases for advertisements.
 */
internal class SenderHotspotCoordinator(
    private val maxStartFailures: Int = 5,
    private val initialBackoffMs: Long = 1_000L,
    private val maxBackoffMs: Long = 30_000L,
    private val slowRetryMs: Long = 60_000L,
    private val restartDelayMs: Long = 1_000L,
    private val maxQuickRestarts: Int = 3,
    private val quickRestartWindowMs: Long = 60_000L,
    private val rotationCooldownMs: Long = 60_000L,
    private val authFailureThreshold: Int = 2,
    private val authFailureWindowMs: Long = 30_000L,
) {
    private enum class Phase { STOPPED, STARTING, ACTIVE, BACKOFF, UNAVAILABLE, PERMISSION_REQUIRED }

    private var desired = false
    private var phase = Phase.STOPPED
    private var revision = 0
    private var credentials: HotspotCredentials? = null
    private var hosts: List<String> = emptyList()
    private var startFailures = 0
    private var restarts = 0
    private var rotations = 0
    private var lastError: String? = null
    private var nextRetryAt: Long? = null
    private var lastStartedAt = 0L
    private var lastRotationAt = 0L
    private val restartTimes = mutableListOf<Long>()
    private var authFailures = 0
    private var authFailureAt = 0L
    private var authFailureRevision = 0

    val isDesired get() = desired

    fun snapshot(now: Long = 0L): LocalHotspotSnapshot {
        val status = when (phase) {
            Phase.STOPPED -> LocalHotspotStatus.OFF
            Phase.STARTING -> LocalHotspotStatus.STARTING
            Phase.ACTIVE -> LocalHotspotStatus.ACTIVE
            Phase.BACKOFF -> LocalHotspotStatus.RETRYING
            Phase.UNAVAILABLE -> LocalHotspotStatus.UNAVAILABLE
            Phase.PERMISSION_REQUIRED -> LocalHotspotStatus.PERMISSION_REQUIRED
        }
        return LocalHotspotSnapshot(status, credentials?.security, revision, restarts, rotations,
            startFailures, lastError, nextRetryAt, hosts.size)
    }

    fun currentOffer(): HotspotOffer? = when (phase) {
        Phase.ACTIVE -> credentials?.let { HotspotOffer(revision, HotspotOfferState.READY, it, hosts) }
        else -> null
    }

    fun setDesired(value: Boolean, now: Long, restart: Boolean = false): List<SenderHotspotAction> {
        if (!value) {
            if (!desired && phase == Phase.STOPPED) return emptyList()
            desired = false
            authFailures = 0
            val wasActive = phase == Phase.STARTING || phase == Phase.ACTIVE || phase == Phase.BACKOFF ||
                phase == Phase.UNAVAILABLE || phase == Phase.PERMISSION_REQUIRED
            phase = Phase.STOPPED
            credentials = null
            hosts = emptyList()
            nextRetryAt = null
            startFailures = 0
            lastError = null
            restartTimes.clear()
            if (!wasActive) return emptyList()
            val offer = HotspotOffer(++revision, HotspotOfferState.STOPPED)
            return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer))
        }
        if (desired && !restart) return emptyList()
        desired = true
        if (phase == Phase.PERMISSION_REQUIRED && !restart) return emptyList()
        startFailures = 0
        lastError = null
        nextRetryAt = null
        if (phase == Phase.ACTIVE || phase == Phase.STARTING) {
            val stop = SenderHotspotAction.Stop
            credentials = null
            hosts = emptyList()
            phase = Phase.STARTING
            rotations++
            val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
            return listOf(stop, SenderHotspotAction.Advertise(offer), SenderHotspotAction.Start(rotate = true))
        }
        phase = Phase.STARTING
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Advertise(offer), SenderHotspotAction.Start(rotate = false))
    }

    fun onPermissionMissing(): List<SenderHotspotAction> {
        if (!desired || phase == Phase.PERMISSION_REQUIRED) return emptyList()
        phase = Phase.PERMISSION_REQUIRED
        credentials = null
        hosts = emptyList()
        nextRetryAt = null
        lastError = "permission"
        val offer = HotspotOffer(++revision, HotspotOfferState.UNAVAILABLE, reason = "permission")
        return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer))
    }

    fun onPermissionGranted(now: Long): List<SenderHotspotAction> {
        if (!desired || phase != Phase.PERMISSION_REQUIRED) return emptyList()
        startFailures = 0
        lastError = null
        nextRetryAt = null
        phase = Phase.STARTING
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Advertise(offer), SenderHotspotAction.Start(rotate = false))
    }

    fun onStarted(credentials: HotspotCredentials, hosts: List<String>, now: Long): List<SenderHotspotAction> {
        if (phase != Phase.STARTING || !credentials.valid) return emptyList()
        val cleanHosts = hosts.filter(LocalHotspotProtocol::validHost).distinct().take(LocalHotspotProtocol.MAX_HOSTS)
        this.credentials = credentials
        this.hosts = cleanHosts
        phase = Phase.ACTIVE
        startFailures = 0
        lastError = null
        nextRetryAt = null
        lastStartedAt = now
        val offer = HotspotOffer(++revision, HotspotOfferState.READY, credentials, cleanHosts)
        return listOf(SenderHotspotAction.Advertise(offer))
    }

    fun onHostsChanged(hosts: List<String>, now: Long): List<SenderHotspotAction> {
        if (phase != Phase.ACTIVE) return emptyList()
        val clean = hosts.filter(LocalHotspotProtocol::validHost).distinct().take(LocalHotspotProtocol.MAX_HOSTS)
        if (clean == this.hosts) return emptyList()
        this.hosts = clean
        // Host addresses can change while the same hotspot credentials stay usable; keep the revision stable.
        val offer = HotspotOffer(revision, HotspotOfferState.READY, checkNotNull(credentials), clean)
        return listOf(SenderHotspotAction.Advertise(offer))
    }

    fun onStartFailed(reason: String, now: Long): List<SenderHotspotAction> {
        if (phase != Phase.STARTING) return emptyList()
        val cleanReason = reason.takeIf(LocalHotspotProtocol::validReason) ?: "failed"
        credentials = null
        hosts = emptyList()
        if (cleanReason in terminalReasons) {
            return onEnvironmentUnavailable(cleanReason, phaseNow = Phase.STARTING)
        }
        startFailures++
        lastError = cleanReason
        val delay = when {
            startFailures <= maxStartFailures ->
                (initialBackoffMs shl (startFailures - 1).coerceAtMost(10)).coerceAtMost(maxBackoffMs)
            else -> slowRetryMs
        }
        phase = if (startFailures >= maxStartFailures) Phase.UNAVAILABLE else Phase.BACKOFF
        nextRetryAt = now + delay
        val offer = HotspotOffer(++revision, HotspotOfferState.UNAVAILABLE, reason = cleanReason)
        return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer))
    }

    /**
     * Terminal unavailable state (unsupported hardware, tethering disabled, Wi-Fi/location restriction).
     * It does not schedule a 60-second retry loop; an environment change or explicit retry is required.
     */
    fun onEnvironmentUnavailable(reason: String): List<SenderHotspotAction> =
        onEnvironmentUnavailable(reason, phaseNow = phase)

    private fun onEnvironmentUnavailable(reason: String, phaseNow: Phase): List<SenderHotspotAction> {
        if (!desired) return emptyList()
        val cleanReason = reason.takeIf(LocalHotspotProtocol::validReason) ?: "unavailable"
        if (phase == Phase.UNAVAILABLE && lastError == cleanReason && credentials == null && hosts.isEmpty()) {
            return emptyList()
        }
        phase = Phase.UNAVAILABLE
        credentials = null
        hosts = emptyList()
        nextRetryAt = null
        startFailures = 0
        lastError = cleanReason
        val offer = HotspotOffer(++revision, HotspotOfferState.UNAVAILABLE, reason = cleanReason)
        return if (phaseNow == Phase.STOPPED) listOf(SenderHotspotAction.Advertise(offer))
        else listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer))
    }

    fun onUnexpectedStop(now: Long): List<SenderHotspotAction> {
        if (phase != Phase.ACTIVE) return emptyList()
        credentials = null
        hosts = emptyList()
        restarts++
        restartTimes.add(now)
        restartTimes.removeAll { now - it > quickRestartWindowMs }
        val quick = restartTimes.size.coerceAtMost(10)
        val delay = if (quick > maxQuickRestarts) {
            (restartDelayMs shl (quick - maxQuickRestarts).coerceAtMost(8)).coerceAtMost(maxBackoffMs)
        } else restartDelayMs
        phase = Phase.BACKOFF
        nextRetryAt = now + delay
        lastError = "stopped"
        val offer = HotspotOffer(++revision, HotspotOfferState.UNAVAILABLE, reason = "stopped")
        return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer))
    }

    fun onManualRestart(now: Long): List<SenderHotspotAction> {
        if (!desired) return emptyList()
        credentials = null
        hosts = emptyList()
        startFailures = 0
        lastError = null
        nextRetryAt = null
        restarts++
        rotations++
        lastRotationAt = now
        phase = Phase.STARTING
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer),
            SenderHotspotAction.Start(rotate = true))
    }

    fun onReceiverReport(report: HotspotReport, now: Long): List<SenderHotspotAction> {
        if (phase != Phase.ACTIVE || credentials == null) return emptyList()
        if (report.revision != revision) return emptyList()
        if (report.outcome == LocalHotspotProtocol.OUTCOME_JOINED) {
            authFailures = 0
            authFailureRevision = 0
            return emptyList()
        }
        // Timeouts and generic join failures never rotate credentials; only authentication failures do.
        if (report.outcome != LocalHotspotProtocol.OUTCOME_AUTH_FAILED) return emptyList()
        if (authFailureRevision != revision || now - authFailureAt > authFailureWindowMs) {
            authFailureRevision = revision
            authFailures = 0
        }
        authFailureAt = now
        authFailures++
        if (authFailures < authFailureThreshold) return emptyList()
        if (lastRotationAt > 0 && now - lastRotationAt < rotationCooldownMs) return emptyList()
        authFailures = 0
        authFailureRevision = 0
        rotations++
        lastRotationAt = now
        credentials = null
        hosts = emptyList()
        phase = Phase.STARTING
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Stop, SenderHotspotAction.Advertise(offer),
            SenderHotspotAction.Start(rotate = true))
    }

    fun tick(now: Long): List<SenderHotspotAction> {
        if (!desired || phase == Phase.PERMISSION_REQUIRED) return emptyList()
        if (phase != Phase.BACKOFF && phase != Phase.UNAVAILABLE) return emptyList()
        val at = nextRetryAt ?: return emptyList()
        if (now < at) return emptyList()
        phase = Phase.STARTING
        nextRetryAt = null
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Advertise(offer), SenderHotspotAction.Start(rotate = true))
    }

    /** Resets a retry backoff after a meaningful environment change, such as Wi-Fi returning. */
    fun retryNow(now: Long): List<SenderHotspotAction> {
        if (!desired || phase != Phase.BACKOFF && phase != Phase.UNAVAILABLE) return emptyList()
        startFailures = 0
        lastError = null
        nextRetryAt = null
        phase = Phase.STARTING
        val offer = HotspotOffer(++revision, HotspotOfferState.STARTING)
        return listOf(SenderHotspotAction.Advertise(offer), SenderHotspotAction.Start(rotate = true))
    }

    fun nextWakeAt(): Long? = if (desired) nextRetryAt else null

    /** True when a platform health probe should verify the active reservation. */
    fun needsHealthCheck() = desired && phase == Phase.ACTIVE

    private companion object {
        val terminalReasons = setOf("unsupported", "disabled", "location", "restricted", "wifi_off")
    }
}

internal sealed interface ReceiverJoinAction {
    data class Open(val credentials: HotspotCredentials, val revision: Int) : ReceiverJoinAction
    data object Close : ReceiverJoinAction
    data class Report(val revision: Int, val outcome: String) : ReceiverJoinAction
    data class Schedule(val at: Long) : ReceiverJoinAction
}

internal enum class ReceiverJoinPhase(val wire: String) {
    IDLE("idle"), WAITING_OFFER("waiting"), WAITING_NEED("waiting"), WAITING_PERMISSION("permission"),
    WAITING_LOCATION("location"), WAITING_WIFI("wifi_off"), CONNECTING("connecting"), CONNECTED("connected"),
    BACKOFF("retrying"), UNSUPPORTED("unsupported"), UNAVAILABLE("unavailable")
}

internal data class ReceiverHotspotSnapshot(
    val phase: ReceiverJoinPhase = ReceiverJoinPhase.IDLE,
    val revision: Int = 0,
    val joinedRevision: Int = 0,
    val attempts: Int = 0,
    val nextRetryAt: Long? = null,
    val reason: String? = null,
    val permissionRequired: Boolean = false,
    val locationRequired: Boolean = false,
    val hasOffer: Boolean = false,
) {
    val connected get() = phase == ReceiverJoinPhase.CONNECTED
}

/**
 * Receiver-side join policy. It joins only while call audio needs the local link, releases the request
 * afterwards, retries with bounded backoff and accepts only newer authenticated offers.
 */
internal class ReceiverHotspotJoinController(
    private val initialBackoffMs: Long = 1_000L,
    private val maxBackoffMs: Long = 30_000L,
    private val maxFastAttempts: Int = 5,
    private val slowRetryMs: Long = 60_000L,
) {
    private var offer: HotspotOffer? = null
    private var offerRevision = 0
    private var reasons = mutableSetOf<String>()
    private var needed = false
    private var permission = true
    private var locationAvailable = true
    private var wifiAvailable = true
    private var senderConnected = true
    private var platformUnsupported = false
    private var restrictedReason: String? = null
    private var phase = ReceiverJoinPhase.IDLE
    private var attempts = 0
    private var lossCycles = 0
    private var nextRetryAt: Long? = null
    private var joinedRevision = 0
    private var lastReason: String? = null
    private var lastReported: Pair<Int, String>? = null
    private var connectedCredentials: HotspotCredentials? = null

    val currentRevision get() = offerRevision

    fun snapshot() = ReceiverHotspotSnapshot(
        phase = phase, revision = offerRevision, joinedRevision = joinedRevision, attempts = attempts,
        nextRetryAt = nextRetryAt, reason = lastReason,
        permissionRequired = !permission, locationRequired = !locationAvailable,
        hasOffer = offer?.state == HotspotOfferState.READY,
    )

    fun latestOffer(): HotspotOffer? = offer

    fun setNeed(reason: String, active: Boolean, now: Long): List<ReceiverJoinAction> {
        val changed = if (active) reasons.add(reason) else reasons.remove(reason)
        if (!changed) return emptyList()
        val want = reasons.isNotEmpty()
        if (want == needed) return if (want) evaluate(now) else emptyList()
        needed = want
        if (!want) {
            val actions = mutableListOf<ReceiverJoinAction>()
            if (phase == ReceiverJoinPhase.CONNECTED) {
                actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
            }
            if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
                phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
            attempts = 0
            lossCycles = 0
            restrictedReason = null
            nextRetryAt = null
            joinedRevision = 0
            connectedCredentials = null
            phase = if (offer?.state == HotspotOfferState.READY) ReceiverJoinPhase.WAITING_NEED else ReceiverJoinPhase.WAITING_OFFER
            return actions
        }
        return evaluate(now)
    }

    fun onOffer(next: HotspotOffer, now: Long): List<ReceiverJoinAction> {
        if (!senderConnected) return emptyList()
        if (next.revision < offerRevision) return emptyList()
        if (next.revision == offerRevision) {
            val current = offer ?: return emptyList()
            if (current.state != next.state || current.credentials != next.credentials) return emptyList()
            offer = next
            return emptyList()
        }
        val previous = offer
        offerRevision = next.revision
        offer = next
        val actions = mutableListOf<ReceiverJoinAction>()
        if (next.state != HotspotOfferState.READY || next.credentials == null) {
            val wasConnected = phase == ReceiverJoinPhase.CONNECTED
            if (wasConnected) actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
            if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
                phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
            attempts = 0
            lossCycles = 0
            nextRetryAt = null
            joinedRevision = 0
            connectedCredentials = null
            lastReason = next.reason
            phase = if (needed) ReceiverJoinPhase.WAITING_OFFER else ReceiverJoinPhase.IDLE
            return actions
        }
        val freshCredentials = previous?.state != HotspotOfferState.READY || previous.credentials != next.credentials
        if (freshCredentials) lossCycles = 0
        val sameCredentials = previous?.state == HotspotOfferState.READY &&
            previous.credentials == next.credentials && connectedCredentials == next.credentials
        if (sameCredentials && (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING)) {
            joinedRevision = next.revision
            if (phase == ReceiverJoinPhase.CONNECTED) {
                actions += ReceiverJoinAction.Report(next.revision, LocalHotspotProtocol.OUTCOME_JOINED)
            }
            return actions
        }
        if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
            phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
        attempts = 0
        nextRetryAt = null
        joinedRevision = 0
        connectedCredentials = null
        lastReason = null
        phase = ReceiverJoinPhase.WAITING_NEED
        if (needed) actions += evaluate(now)
        return actions
    }

    private fun evaluate(now: Long): List<ReceiverJoinAction> {
        if (!needed) {
            phase = if (offer?.state == HotspotOfferState.READY) ReceiverJoinPhase.WAITING_NEED else ReceiverJoinPhase.WAITING_OFFER
            return emptyList()
        }
        if (platformUnsupported) {
            phase = ReceiverJoinPhase.UNSUPPORTED
            lastReason = "unsupported"
            return emptyList()
        }
        restrictedReason?.let {
            phase = ReceiverJoinPhase.UNAVAILABLE
            lastReason = it
            return emptyList()
        }
        if (!senderConnected) {
            phase = ReceiverJoinPhase.WAITING_OFFER
            return emptyList()
        }
        if (!permission) {
            phase = ReceiverJoinPhase.WAITING_PERMISSION
            lastReason = "permission"
            return emptyList()
        }
        if (!locationAvailable) {
            phase = ReceiverJoinPhase.WAITING_LOCATION
            lastReason = "location"
            return emptyList()
        }
        if (!wifiAvailable) {
            phase = ReceiverJoinPhase.WAITING_WIFI
            lastReason = "wifi_off"
            return emptyList()
        }
        val current = offer
        if (current == null || current.state != HotspotOfferState.READY || current.credentials == null) {
            phase = ReceiverJoinPhase.WAITING_OFFER
            return emptyList()
        }
        if (phase == ReceiverJoinPhase.CONNECTED && joinedRevision == current.revision &&
            connectedCredentials == current.credentials) return emptyList()
        if (phase == ReceiverJoinPhase.CONNECTING) return emptyList()
        val retryAt = nextRetryAt
        if (retryAt != null && now < retryAt) return emptyList()
        attempts++
        nextRetryAt = null
        phase = ReceiverJoinPhase.CONNECTING
        lastReason = null
        return listOf(ReceiverJoinAction.Open(checkNotNull(current.credentials), current.revision))
    }

    fun onAvailable(now: Long): List<ReceiverJoinAction> {
        if (phase != ReceiverJoinPhase.CONNECTING) return emptyList()
        val current = offer?.takeIf { it.state == HotspotOfferState.READY && it.credentials != null } ?: return emptyList()
        phase = ReceiverJoinPhase.CONNECTED
        joinedRevision = current.revision
        connectedCredentials = current.credentials
        attempts = 0
        nextRetryAt = null
        lastReason = null
        // Keep lossCycles: a successful reconnect does not erase a flapping-link penalty.
        return listOf(ReceiverJoinAction.Report(current.revision, LocalHotspotProtocol.OUTCOME_JOINED))
    }

    fun onUnavailable(now: Long, timeout: Boolean = false): List<ReceiverJoinAction> {
        if (phase != ReceiverJoinPhase.CONNECTING) return emptyList()
        val revision = offerRevision
        val recoveringLoss = lossCycles > 0
        val outcome = when {
            timeout -> LocalHotspotProtocol.OUTCOME_FAILED
            recoveringLoss -> LocalHotspotProtocol.OUTCOME_FAILED
            attempts in 2..maxFastAttempts -> LocalHotspotProtocol.OUTCOME_AUTH_FAILED
            else -> LocalHotspotProtocol.OUTCOME_FAILED
        }
        lastReason = if (timeout) "timeout" else "unavailable"
        val delay = if (attempts <= maxFastAttempts) {
            (initialBackoffMs shl (attempts - 1).coerceIn(0, 10)).coerceAtMost(maxBackoffMs)
        } else slowRetryMs
        nextRetryAt = now + delay
        phase = ReceiverJoinPhase.BACKOFF
        return listOfNotNull(
            ReceiverJoinAction.Report(revision, outcome),
            ReceiverJoinAction.Schedule(now + delay),
        )
    }

    private fun lossDelay(cycle: Int): Long =
        if (cycle >= 5) slowRetryMs
        else (initialBackoffMs shl cycle.coerceIn(0, 10)).coerceAtMost(slowRetryMs)

    fun onLost(now: Long): List<ReceiverJoinAction> {
        if (phase != ReceiverJoinPhase.CONNECTED) return emptyList()
        val revision = joinedRevision
        phase = ReceiverJoinPhase.BACKOFF
        connectedCredentials = null
        joinedRevision = 0
        attempts = 0
        val delay = lossDelay(lossCycles)
        lossCycles = (lossCycles + 1).coerceAtMost(5)
        nextRetryAt = now + delay
        lastReason = "lost"
        return listOf(
            ReceiverJoinAction.Report(revision, LocalHotspotProtocol.OUTCOME_LOST),
            ReceiverJoinAction.Schedule(now + delay),
        )
    }

    fun onSenderDisconnected(now: Long): List<ReceiverJoinAction> {
        senderConnected = false
        offer = null
        offerRevision = 0
        attempts = 0
        lossCycles = 0
        restrictedReason = null
        nextRetryAt = null
        joinedRevision = 0
        connectedCredentials = null
        lastReported = null
        val close = phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
            phase == ReceiverJoinPhase.BACKOFF
        phase = if (needed) ReceiverJoinPhase.WAITING_OFFER else ReceiverJoinPhase.IDLE
        return if (close) listOf(ReceiverJoinAction.Close) else emptyList()
    }

    fun onSenderConnected(now: Long): List<ReceiverJoinAction> {
        senderConnected = true
        return if (needed) evaluate(now) else emptyList()
    }

    fun setPermission(allowed: Boolean, now: Long): List<ReceiverJoinAction> {
        if (permission == allowed) return emptyList()
        permission = allowed
        if (!allowed) {
            val actions = mutableListOf<ReceiverJoinAction>()
            if (phase == ReceiverJoinPhase.CONNECTED) actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
            if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
                phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
            nextRetryAt = null
            joinedRevision = 0
            connectedCredentials = null
            phase = if (needed) ReceiverJoinPhase.WAITING_PERMISSION else ReceiverJoinPhase.IDLE
            lastReason = "permission"
            return actions
        }
        restrictedReason = null
        return evaluate(now)
    }

    fun setLocationAvailable(available: Boolean, now: Long): List<ReceiverJoinAction> {
        if (locationAvailable == available) return emptyList()
        locationAvailable = available
        if (!available) {
            val actions = mutableListOf<ReceiverJoinAction>()
            if (phase == ReceiverJoinPhase.CONNECTED) actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
            if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
                phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
            nextRetryAt = null
            joinedRevision = 0
            connectedCredentials = null
            phase = when {
                !needed -> ReceiverJoinPhase.IDLE
                !permission -> ReceiverJoinPhase.WAITING_PERMISSION
                else -> ReceiverJoinPhase.WAITING_LOCATION
            }
            lastReason = if (!permission) "permission" else "location"
            return actions
        }
        attempts = 0
        restrictedReason = null
        return evaluate(now)
    }

    fun setWifiAvailable(available: Boolean, now: Long): List<ReceiverJoinAction> {
        if (wifiAvailable == available) return emptyList()
        wifiAvailable = available
        if (!available) {
            val actions = mutableListOf<ReceiverJoinAction>()
            if (phase == ReceiverJoinPhase.CONNECTED) actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
            if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
                phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
            nextRetryAt = null
            joinedRevision = 0
            connectedCredentials = null
            phase = when {
                !permission -> ReceiverJoinPhase.WAITING_PERMISSION
                !locationAvailable -> ReceiverJoinPhase.WAITING_LOCATION
                else -> ReceiverJoinPhase.WAITING_WIFI
            }
            lastReason = when {
                !permission -> "permission"
                !locationAvailable -> "location"
                else -> "wifi_off"
            }
            return actions
        }
        attempts = 0
        restrictedReason = null
        return evaluate(now)
    }

    fun onUnsupported(now: Long): List<ReceiverJoinAction> {
        platformUnsupported = true
        val close = phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING
        nextRetryAt = null
        joinedRevision = 0
        connectedCredentials = null
        phase = ReceiverJoinPhase.UNSUPPORTED
        lastReason = "unsupported"
        return if (close) listOf(ReceiverJoinAction.Close) else emptyList()
    }

    /** Terminal OEM/policy refusal that is not a missing runtime permission or Location service. */
    fun onRestricted(reason: String = "restricted"): List<ReceiverJoinAction> {
        val clean = reason.takeIf(LocalHotspotProtocol::validReason) ?: "restricted"
        restrictedReason = clean
        val actions = mutableListOf<ReceiverJoinAction>()
        if (phase == ReceiverJoinPhase.CONNECTED) {
            actions += ReceiverJoinAction.Report(joinedRevision, LocalHotspotProtocol.OUTCOME_LEFT)
        } else if (phase == ReceiverJoinPhase.CONNECTING) {
            actions += ReceiverJoinAction.Report(offerRevision, LocalHotspotProtocol.OUTCOME_FAILED)
        }
        if (phase == ReceiverJoinPhase.CONNECTED || phase == ReceiverJoinPhase.CONNECTING ||
            phase == ReceiverJoinPhase.BACKOFF) actions += ReceiverJoinAction.Close
        nextRetryAt = null
        joinedRevision = 0
        connectedCredentials = null
        lastReason = clean
        phase = if (needed) ReceiverJoinPhase.UNAVAILABLE else ReceiverJoinPhase.IDLE
        return actions
    }

    fun manualRetry(now: Long): List<ReceiverJoinAction> {
        if (platformUnsupported) return emptyList()
        attempts = 0
        lossCycles = 0
        nextRetryAt = null
        lastReported = null
        restrictedReason = null
        if (phase == ReceiverJoinPhase.CONNECTED) return emptyList()
        val close = phase == ReceiverJoinPhase.CONNECTING || phase == ReceiverJoinPhase.BACKOFF
        if (close || phase == ReceiverJoinPhase.UNAVAILABLE) {
            phase = if (offer?.state == HotspotOfferState.READY) ReceiverJoinPhase.WAITING_NEED
            else ReceiverJoinPhase.WAITING_OFFER
        }
        return (if (close) listOf(ReceiverJoinAction.Close) else emptyList()) + evaluate(now)
    }

    fun tick(now: Long): List<ReceiverJoinAction> {
        if (phase != ReceiverJoinPhase.BACKOFF && phase != ReceiverJoinPhase.WAITING_WIFI &&
            phase != ReceiverJoinPhase.WAITING_PERMISSION && phase != ReceiverJoinPhase.WAITING_LOCATION) return emptyList()
        val at = nextRetryAt
        if (phase == ReceiverJoinPhase.BACKOFF && at != null && now < at) return emptyList()
        nextRetryAt = null
        return evaluate(now)
    }

    fun nextWakeAt(): Long? = nextRetryAt
}
