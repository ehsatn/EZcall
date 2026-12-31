package app.ezcall.android

/** Only DEFAULT can use the platform's legacy behavior. Values are persisted and sent to the helper. */
internal enum class HandsetMethod(val wire: Int) {
    DEFAULT(0), MUTE(1), LOW(2), GAIN(3);

    val reduced get() = this == LOW || this == GAIN
}

/** Independent SIM endpoints. The default retains the system interception API in both directions. */
internal enum class SimPath(val wire: Int, val rx: Boolean, val tx: Boolean, val fixedTxHz: Int? = null) {
    SYSTEM(0, false, false), RX(1, true, false), TX(2, false, true), BOTH(3, true, true),
    TX_48(4, false, true, 48_000), TX_8(5, false, true, 8_000), CALL_RX(6, true, false),
    TX_16(7, false, true, 16_000);

    fun allowed(normal: Boolean, method: HandsetMethod) =
        this == SYSTEM || (normal && method == HandsetMethod.MUTE)

    fun canOpen(intercept: Boolean?, hasRx: Boolean?, hasTx: Boolean?, isolated: Boolean, authorized: Boolean): Boolean {
        if (this == SYSTEM) return intercept == true
        // A system-provided direction can work without a publicly listed device.
        return isolated && authorized && (!rx || hasRx == true) && (!tx || hasTx == true) &&
            (intercept == true || (this == BOTH && intercept == false))
    }

    /** A preference alone is insufficient. Verify the actual port before releasing any media. */
    fun matchesPort(expected: Int?, actual: Int?, telephony: Boolean) =
        expected != null && actual == expected && telephony

    fun acceptsOutput(count: Int, expected: Int?, actual: Int?, telephony: Boolean,
                      requireReportedOutput: Boolean = false): Boolean = when {
        count == 0 -> this == SYSTEM && !requireReportedOutput // Some system tracks expose no output.
        count != 1 -> false
        tx -> matchesPort(expected, actual, telephony)
        else -> telephony
    }
}

/** An explicit test owns one real SIM call and tries each eligible route at most once. */
internal class CallAudioCalibration {
    data class Route(val normal: Boolean, val media: CallMedia, val method: HandsetMethod = HandsetMethod.DEFAULT,
                     val sim: SimPath = SimPath.SYSTEM, val internet: Boolean = false) {
        fun encode() = "${if (normal) "normal" else "redirect"}|${media.wire}" +
            (if (method == HandsetMethod.DEFAULT) "" else "|${method.wire}") +
            (if (internet) "|internet" else if (sim == SimPath.SYSTEM) "" else "|${sim.name.lowercase()}")

        fun simFor(isNormal: Boolean, path: CallMedia) =
            if (normal == isNormal && media == path) sim else SimPath.SYSTEM

        // Never apply attenuation to an untested override, mode switch or fallback transport.
        fun methodFor(isNormal: Boolean, path: CallMedia, viaInternet: Boolean = false) =
            if (normal == isNormal && media == path && (!method.reduced || internet == viaInternet))
                method else HandsetMethod.DEFAULT
    }

    enum class Outcome { VERIFIED, MANUAL, INTERNAL, NO_PLAYBACK, INCONCLUSIVE, MIC_INACTIVE, MIC_SILENT, MIC_REPLY, MEDIA_GAP }
    data class Step(val route: Route, val outcome: Outcome)
    class LiveStep(val attempt: Int, val readiness: Int, val hasNext: Boolean)
    var liveConversation = false
        private set
    var liveStep: LiveStep? = null
        private set

    data class Progress(val current: Route?, val total: Int, val finished: List<Step>, val played: Boolean,
                        val checkingSpeech: Boolean = false, val micRequested: Boolean = false,
                        val micAccepted: Boolean = false, val manualProbe: GuidedNumber? = null,
                        val liveStep: LiveStep? = null) {
        val number get() = finished.size + if (current != null) 1 else 0
    }

    private val finished = mutableListOf<Step>()
    private var total = 0
    fun progress(): Progress? {
        val current = route.takeIf { running }
        if (current == null && finished.isEmpty()) return null
        return Progress(current, total, finished.toList(), digital && playedPilot, number?.checkingSpeech == true,
            number?.microphone != null, number?.microphone?.accepted == true, manualProbe, liveStep)
    }

    // The prompt identity changes on every activation, even when retrying the same route.
    val manualProbe get() = number?.takeIf {
        guidedNumber && !micTrial && route?.method != HandsetMethod.LOW &&
            (phase == Phase.LISTENING || phase == Phase.SPEAKING)
    }

    fun saveManually(probe: GuidedNumber): Route? {
        if (manualProbe !== probe) return null
        return finishManual()
    }

    fun saveLive(step: LiveStep): Route? {
        if (!liveConversation || micTrial || liveStep !== step || phase != Phase.LISTENING) return null
        return finishManual()
    }

    private fun finishManual(): Route? {
        val selected = route ?: return null
        finished.add(Step(selected, Outcome.MANUAL))
        reset(Phase.PASSED)
        route = selected
        return selected
    }

    private fun finishStep() {
        val current = route ?: return
        if (!running) return
        val mic = number?.microphone
        finished.add(Step(current, when {
            directionsVerified -> Outcome.VERIFIED
            mic?.gap != null -> Outcome.MEDIA_GAP
            mic != null && !mic.accepted -> Outcome.MIC_INACTIVE
            mic != null && !mic.hasSpeech -> Outcome.MIC_SILENT
            mic != null -> Outcome.MIC_REPLY
            internalOnly -> Outcome.INTERNAL
            digital && phase == Phase.LISTENING && !playedPilot -> Outcome.NO_PLAYBACK
            else -> Outcome.INCONCLUSIVE
        }))
    }

    private data class Result(val route: Route, val isolated: Boolean, val loss: Double, val local: Boolean) {
        fun preferredTo(other: Result) = when {
            local != other.local -> !local
            isolated != other.isolated -> isolated
            route.method != other.route.method -> route.method.wire < other.route.method.wire
            else -> loss < other.loss
        }
    }
    private var paths = DirectCallPaths.UNKNOWN
    private var best: Result? = null
    private val verifiedIsolated = mutableListOf<Result>()

    // Read before confirm() resets the comparison. Never promote attenuation as a backup.
    fun backup(): Route? {
        val winner = best?.route ?: return null
        return verifiedIsolated.filter { it.route != winner && it.route.media == winner.media }
            .minByOrNull { it.loss }?.route
    }
    private var submitted = 0
    private var dropped = 0
    var comparing = false
        private set
    private var verified = false
    val hasWinner get() = best != null

    fun packet(queued: Boolean) {
        if (!comparing || verified || !running) return
        submitted++
        if (!queued) dropped++
    }

    fun verifiedCandidate(): Boolean {
        if (!comparing || verified || phase != Phase.SPEAKING || (!directionsVerified && !internalOnly)) return false
        val candidate = route ?: return false
        verified = true
        val result = Result(candidate, paths == DirectCallPaths.NONE,
            if (submitted == 0) 1.0 else dropped.toDouble() / submitted, internalOnly)
        if (!result.local && result.isolated && candidate.method == HandsetMethod.MUTE) verifiedIsolated.add(result)
        val previous = best
        if (previous == null || result.preferredTo(previous)) best = result
        // Compare all handset methods on this transport. Other transports are fallbacks.
        remaining.removeAll { it.media != candidate.media }
        total = finished.size + 1 + remaining.size
        return true
    }

    enum class Phase { IDLE, WAITING, CONNECTING, LISTENING, SPEAKING, PASSED, INTERNAL, FAILED, AUDIO_UNAVAILABLE, SPEECH_UNAVAILABLE, UPDATE_RECEIVER }

    var phase = Phase.IDLE
        private set
    var callId: String? = null
        private set
    var route: Route? = null
        private set
    var waitingFor: String? = null
        private set
    private var remaining = ArrayDeque<Route>()
    private var listenAt = Long.MAX_VALUE
    private var speakAt = Long.MAX_VALUE
    private var downlink = false
    private var lateDownlink = false
    private var uplink = false
    // A short call can end before advance(). Keep one unverified alternative for an explicit retry only.
    private var retry: Pair<String, Route>? = null

    val running get() = phase == Phase.CONNECTING || phase == Phase.LISTENING || phase == Phase.SPEAKING
    var acoustic = false
        private set
    var digital = false
        private set
    private var minimumVolume = false
    var guidedNumber = false
        private set
    var number: GuidedNumber? = null
        private set
    private var numberPassed = false
    var requireMic = false
        private set
    var micPassed = false
        private set
    var guidedCall: GuidedCall? = null
        private set
    private var retryNumber = false
    private val retried = mutableSetOf<Route>()

    val minimumNext get() = (guidedNumber || liveConversation) && !minimumVolume &&
        remaining.firstOrNull()?.method == HandsetMethod.LOW

    fun retryNumberOnce() {
        val current = route ?: return
        if (minimumNext) return
        if (guidedNumber && !micTrial && running && retried.add(current)) retryNumber = true
    }

    fun spokenNumber(id: String, current: GuidedNumber, pair: Int?, available: Boolean, now: Long): GuidedNumber.Answer {
        if (callId != id || !guidedNumber || number !== current ||
            (phase != Phase.LISTENING && phase != Phase.SPEAKING)) return GuidedNumber.Answer.IGNORED
        val answer = current.microphone?.resolve(pair, available, now) ?: current.spoken(pair, available, now)
        if (answer == GuidedNumber.Answer.CORRECT) numberPassed = true
        return answer
    }

    fun answerNumber(id: String, current: GuidedNumber, digit: Char, now: Long): GuidedNumber.Answer {
        if (callId != id || !guidedNumber || number !== current ||
            (phase != Phase.LISTENING && phase != Phase.SPEAKING)) return GuidedNumber.Answer.IGNORED
        val answer = current.key(digit, now)
        if (answer == GuidedNumber.Answer.CORRECT) numberPassed = true
        return answer
    }

    var endAfterTest = false
        private set
    val tonesOnly get() = acoustic || digital
    private var pilotAt = Long.MIN_VALUE
    private var playedPilot = false
    private var digitalResult: Int? = null
    private val internalOnly get() = digital && playedPilot && digitalResult == AudioBridge.CHECK_DIGITAL_LOCAL

    private fun resetDigitalEvidence() {
        number?.microphone?.discard()
        number = null
        numberPassed = false
        pilotAt = Long.MIN_VALUE
        playedPilot = false
        digitalResult = null
    }

    /** This callback belongs to the current authenticated call, attempt and ready ID. */
    fun digitalCheck(id: String, result: Int, direct: DirectCallPaths): Boolean {
        if (!digital || callId != id || phase != Phase.LISTENING || digitalResult != null ||
            (result != AudioBridge.CHECK_DIGITAL_LOCAL && result != AudioBridge.CHECK_DIGITAL_REMOTE)) return false
        digitalResult = result
        paths = direct
        return completeDigital()
    }

    private fun completeDigital(): Boolean {
        if (!playedPilot || digitalResult == null) return false
        phase = Phase.SPEAKING
        return true
    }

    private var acousticConfirmed = false
    val downlinkPlayed get() = number?.playback == true || playedPilot || acousticConfirmed || downlink || lateDownlink
    val uplinkReached get() = numberPassed || digitalResult != null || acousticConfirmed || uplink
    val directionsVerified get() = when {
        guidedNumber -> numberPassed && number?.playback == true && (!requireMic || number?.microphone?.verified == true)
        digital -> playedPilot && digitalResult == AudioBridge.CHECK_DIGITAL_REMOTE
        acoustic -> acousticConfirmed
        else -> downlink && lateDownlink && uplink
    }

    fun loopsMatched(id: String, direct: DirectCallPaths): Boolean {
        if (!acoustic || callId != id || phase != Phase.LISTENING || acousticConfirmed) return false
        acousticConfirmed = true
        paths = direct
        phase = Phase.SPEAKING
        return true
    }

    var micTrial = false
        private set
    var passedMicTrial = false
        private set

    fun arm(receiver: String? = null, micTrial: Boolean = false, compare: Boolean = false,
            acoustic: Boolean = false, digital: Boolean = false, endAfterTest: Boolean = false,
            guidedNumber: Boolean = false, minimumVolume: Boolean = false, requireMic: Boolean = false,
            liveConversation: Boolean = false) {
        val pending = retry?.takeIf { it.first == receiver }
        reset(Phase.WAITING)
        retry = pending
        waitingFor = receiver
        if (liveConversation && receiver != null) {
            this.liveConversation = true
            this.micTrial = micTrial
            this.minimumVolume = minimumVolume && !micTrial
            retry = null
            return
        }
        this.micTrial = micTrial && receiver != null
        this.acoustic = acoustic && receiver != null && !this.micTrial
        this.digital = digital && receiver != null && !this.micTrial && !this.acoustic
        this.guidedNumber = guidedNumber && receiver != null && !tonesOnly && !compare
        this.minimumVolume = minimumVolume && this.guidedNumber && !this.micTrial
        this.requireMic = requireMic && this.guidedNumber
        this.endAfterTest = endAfterTest && this.digital
        comparing = (compare || tonesOnly) && receiver != null && !this.micTrial
    }

    fun accepts(receiver: String, incoming: Boolean) =
        phase == Phase.WAITING && waitingFor == receiver && incoming

    fun offersTestTo(receiver: String) = waitingFor == receiver && (phase == Phase.WAITING || running)

    fun skipUnreadyWifi(id: String) {
        if (callId != id || phase != Phase.CONNECTING || route?.media != CallMedia.WIFI) return
        remaining.removeAll { it.media == CallMedia.WIFI }
        total = finished.size + 1 + remaining.size
    }

    // Returning to the mode picker must preserve a pending spoken-test retry.
    fun dismissResult() {
        if (running || phase == Phase.WAITING) return
        val pending = retry
        reset(Phase.IDLE)
        retry = pending
    }

    fun cancel() {
        reset(Phase.IDLE)
    }

    fun requireReceiverUpdate() {
        reset(Phase.UPDATE_RECEIVER)
    }

    fun bind(id: String, candidates: List<Route>, testPorts: Boolean = false, internet: Boolean = false,
             prioritizeTx: Boolean = false, deferRedirect: Boolean = false, earlyRx: Boolean = false,
             android13Tx: Boolean = false, liveCallSource: Boolean = false, samsungRecorder: Boolean = false,
             autoMinimum: Boolean = false, redmiTx: Boolean = false, android15Tx: Boolean = false,
             samsungRedirect: Boolean = false) {
        if (phase != Phase.WAITING) return
        callId = id
        guidedCall = if (guidedNumber) GuidedCall() else null
        // A silent test must not repeat all five methods across three transports.
        val routes = candidates.distinct().filter {
            (!digital || it.media == candidates.first().media) &&
                (!liveConversation || (it.sim == SimPath.SYSTEM && it.method == HandsetMethod.DEFAULT))
        }
        fun portTrials(group: List<Route>) = if (!testPorts) emptyList() else
            group.filter { it.normal }.distinctBy { it.media }.flatMap { base ->
                listOf(SimPath.RX, SimPath.TX, SimPath.BOTH).map {
                    base.copy(method = HandsetMethod.MUTE, sim = it)
                }
            }
        remaining = ArrayDeque(when {
            // The dedicated minimum-volume test skips the silent attempt.
            minimumVolume -> routes.filter { it.normal && it.sim == SimPath.SYSTEM }
                .map { it.copy(method = HandsetMethod.LOW, internet = internet) }
            micTrial -> routes.filter { it.normal && it.sim == SimPath.SYSTEM && it.method == HandsetMethod.DEFAULT }.take(1)
            comparing -> routes.groupBy { it.media }.values.flatMap { group ->
                group.map { it.copy(method = HandsetMethod.MUTE) } + portTrials(group) +
                    group.filter { !tonesOnly && it.normal }.flatMap { listOf(it.copy(method = HandsetMethod.LOW),
                        it.copy(method = HandsetMethod.GAIN)) }
            }
            samsungRecorder && (guidedNumber || liveConversation) -> {
                // A failed system preflight normally ends calibration. Try the isolated recorder first.
                // Mixed capture is reserved for a human listener, never for number recognition.
                val normal = routes.filter { it.normal && it.sim == SimPath.SYSTEM }
                val sources = if (liveConversation) listOf(SimPath.RX, SimPath.CALL_RX) else listOf(SimPath.RX)
                normal.flatMap { base ->
                    val ports = sources.map { base.copy(method = HandsetMethod.MUTE, sim = it) }
                    if (samsungRedirect && liveConversation && !internet)
                        ports + base.copy(normal = false, method = HandsetMethod.MUTE)
                    else ports
                } + normal
            }
            (guidedNumber || liveConversation) && android13Tx && !testPorts -> {
                // The system track and direct 16 kHz both failed on DXB1. Exercise
                // each rate separately even if Android accepts the first format.
                val normal = routes.filter { it.normal && it.sim == SimPath.SYSTEM }
                normal.flatMap { base ->
                    listOf(SimPath.TX_48, SimPath.TX_8, SimPath.SYSTEM).map {
                        base.copy(method = HandsetMethod.MUTE, sim = it)
                    }
                }
            }
            (guidedNumber || liveConversation) && android15Tx && testPorts -> {
                // Keep system capture and compare direct modem outputs on the same connection.
                routes.groupBy { it.media }.values.flatMap { group ->
                    val base = group.firstOrNull { it.normal && it.sim == SimPath.SYSTEM }
                    if (base == null) group else listOf(SimPath.TX_16, SimPath.TX_8, SimPath.TX_48).map {
                        base.copy(method = HandsetMethod.MUTE, sim = it)
                    } + group
                }
            }
            // A14 callers heard the uplink, but the listener heard nothing on either RX source.
            (guidedNumber || (liveConversation && !liveCallSource)) && prioritizeTx && testPorts -> {
                // Try another SIM output before spending the call on transport changes.
                val ports = portTrials(routes)
                val first = if (earlyRx) ports.take(3).sortedBy { it.sim != SimPath.TX }
                    else ports.filter { it.sim.tx }.take(2)
                val ordered = first + routes + (ports - first.toSet())
                if (deferRedirect) ordered.sortedByDescending { it.normal } else ordered
            }
            liveConversation -> routes.groupBy { it.media }.values.flatMap { group ->
                // Mixed audio can include our own prompts. Only offer it to human listeners.
                val normal = group.filter { it.normal }
                val mixed = if (liveCallSource && testPorts)
                    normal.map { it.copy(method = HandsetMethod.MUTE, sim = SimPath.CALL_RX) } else emptyList()
                mixed + normal + portTrials(group) + group.filterNot { it.normal }
            }
            else -> routes + portTrials(routes)
        })
        if (!micTrial && !tonesOnly) retry?.second?.let { if (remaining.remove(it)) remaining.addFirst(it) }
        retry = null
        if ((guidedNumber || liveConversation) && !minimumVolume && !micTrial && autoMinimum && !samsungRecorder) {
            // Follow the first attempt on each transport, even when it uses redirect or a pinned port.
            val normal = routes.filter { it.normal && it.sim == SimPath.SYSTEM }.associateBy { it.media }
            val seen = mutableSetOf<CallMedia>()
            val ordered = ArrayDeque<Route>()
            for (attempt in remaining) {
                ordered.add(attempt)
                val base = normal[attempt.media] ?: continue
                if (!seen.add(attempt.media)) continue
                val low = base.copy(method = HandsetMethod.LOW, internet = internet)
                // On Redmi ocean the two-way live result was SYSTEM at minimum volume.
                if (redmiTx && liveConversation && !internet && attempt.media == CallMedia.COC) {
                    ordered.removeLast()
                    ordered.add(low)
                    ordered.add(attempt)
                } else ordered.add(low)
                if (redmiTx && testPorts) {
                    ordered.add(base.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_16))
                    ordered.add(base.copy(method = HandsetMethod.MUTE, sim = SimPath.TX_8))
                }
            }
            remaining = ordered
        }
        total = remaining.size
        advance()
    }

    fun active(id: String, now: Long, challenge: GuidedNumber? = null, attempt: Int = 0, readiness: Int = 0) {
        if (callId != id || !running) return
        if (liveConversation && attempt > 0 && readiness > 0)
            liveStep = LiveStep(attempt, readiness, remaining.isNotEmpty())
        acousticConfirmed = false
        resetDigitalEvidence()
        if (guidedNumber) number = challenge
        if (digital) pilotAt = now
        submitted = 0
        dropped = 0
        paths = DirectCallPaths.UNKNOWN
        phase = Phase.LISTENING
        listenAt = now + LISTEN_SETTLE_MS
        speakAt = now + SPEAK_AT_MS
        downlink = false
        lateDownlink = false
        uplink = false
    }

    fun speak(id: String) {
        if (!liveConversation && !tonesOnly && !guidedNumber && callId == id && phase == Phase.LISTENING) phase = Phase.SPEAKING
    }

    fun pilotElapsed(now: Long) = if (pilotAt == Long.MIN_VALUE) -1L else now - pilotAt

    fun played(id: String, now: Long): Boolean {
        if (liveConversation) return false
        if (guidedNumber) {
            if (id == callId && phase == Phase.LISTENING) {
                val answer = number?.played(now)
                if (downlinkPlayed) phase = Phase.SPEAKING
                if (answer == GuidedNumber.Answer.CORRECT) {
                    numberPassed = true
                    return true
                }
            }
            return false
        }
        if (digital) {
            if (callId != id || phase != Phase.LISTENING || playedPilot ||
                now - pilotAt !in 600L until DigitalCalibration.TIMEOUT_MS) return false
            playedPilot = true
            return completeDigital()
        }
        if (acoustic || callId != id || !running || now < listenAt) return false
        if (now < speakAt) downlink = true
        else lateDownlink = true
        return downlink && lateDownlink && uplink
    }

    fun reached(id: String, now: Long, direct: DirectCallPaths = DirectCallPaths.UNKNOWN): Boolean {
        if (guidedNumber || tonesOnly || callId != id || phase != Phase.SPEAKING || now < speakAt) return false
        if (!uplink) paths = direct
        uplink = true
        return downlink && lateDownlink
    }

    fun confirm(): Route? {
        if (liveConversation) return null
        val verified = if (comparing) {
            if (remaining.isNotEmpty()) return null
            best?.route ?: return null
        } else route?.takeIf { phase == Phase.SPEAKING && directionsVerified } ?: return null
        val trial = micTrial
        val microphone = number?.microphone?.verified == true
        finishStep()
        reset(if (best?.local == true) Phase.INTERNAL else Phase.PASSED)
        micPassed = microphone
        passedMicTrial = trial
        route = verified
        return verified
    }

    private fun alternate(): Route? {
        if (micTrial || tonesOnly || phase != Phase.SPEAKING || !downlinkPlayed || uplink) return null
        val current = route ?: return null
        return current.copy(normal = !current.normal).takeIf { it in remaining }
    }

    fun advance() {
        liveStep = null
        if (retryNumber) {
            retryNumber = false
            resetDigitalEvidence()
            phase = Phase.CONNECTING
            return
        }
        val gap = number?.microphone?.gap != null
        finishStep()
        resetDigitalEvidence()
        acousticConfirmed = false
        verified = false
        val next = when {
            minimumNext -> null
            gap -> remaining.firstOrNull { it.media != route?.media }
            else -> alternate()
        }
        next?.let { remaining.remove(it); remaining.addFirst(it) }
        route = remaining.removeFirstOrNull()
        if (route == null && (guidedNumber || liveConversation)) {
            reset(Phase.FAILED)
            return
        }
        phase = if (route == null && best == null) Phase.FAILED else Phase.CONNECTING
        listenAt = Long.MAX_VALUE
        speakAt = Long.MAX_VALUE
        downlink = false
        lateDownlink = false
        uplink = false
    }

    fun handlesNumberKeys(id: String) = guidedNumber && running && callId == id

    fun speechUnavailable(id: String) {
        if (!handlesNumberKeys(id)) return
        finishStep()
        reset(Phase.SPEECH_UNAVAILABLE)
    }

    fun fail(id: String, audioUnavailable: Boolean = false) {
        if (callId != id || !running) return
        val receiver = waitingFor
        val next = if (!audioUnavailable && receiver != null) alternate()?.let { receiver to it } else null
        finishStep()
        reset(if (audioUnavailable) Phase.AUDIO_UNAVAILABLE else Phase.FAILED)
        retry = next
    }

    private fun reset(next: Phase) {
        liveConversation = false
        liveStep = null
        requireMic = false
        micPassed = false
        guidedCall = null
        retryNumber = false
        retried.clear()
        if (next == Phase.IDLE || next == Phase.WAITING || next == Phase.UPDATE_RECEIVER) {
            finished.clear()
            total = 0
        }
        phase = next
        acousticConfirmed = false
        // Keep the result type for the final screen. Arming a new test always resets it.
        resetDigitalEvidence()
        guidedNumber = false
        minimumVolume = false
        if (next != Phase.PASSED && next != Phase.FAILED) acoustic = false
        if (next != Phase.PASSED && next != Phase.INTERNAL && next != Phase.FAILED) digital = false
        if (!digital) endAfterTest = false
        comparing = false
        best = null
        verifiedIsolated.clear()
        verified = false
        micTrial = false
        passedMicTrial = false
        callId = null
        waitingFor = null
        route = null
        remaining.clear()
        retry = null
        listenAt = Long.MAX_VALUE
        speakAt = Long.MAX_VALUE
        downlink = false
        lateDownlink = false
        uplink = false
    }

    companion object {
        const val LISTEN_SETTLE_MS = 4_000L
        const val SPEAK_AT_MS = 12_000L
        const val UPLINK_CHECK_UNTIL_MS = 34_000L
        // The helper needs time to return its verdict before the relay closes this attempt.
        const val ATTEMPT_MS = UPLINK_CHECK_UNTIL_MS + 1_000L

        fun candidates(media: List<CallMedia>, normalFirst: Boolean, redirect: Boolean,
                       compareModesPerTransport: Boolean = false): List<Route> {
            val paths = media.distinct()
            val modes = if (redirect) listOf(normalFirst, !normalFirst) else listOf(true)
            return if (compareModesPerTransport) paths.flatMap { path -> modes.map { Route(it, path) } }
                else modes.flatMap { normal -> paths.map { Route(normal, it) } }
        }

        fun decode(value: String): Route? {
            val normal = when (value.substringBefore('|')) {
                "normal" -> true
                "redirect" -> false
                else -> return null
            }
            val parts = value.split('|')
            if (parts.size !in 2..4) return null
            val method = if (parts.size == 2) HandsetMethod.DEFAULT else
                HandsetMethod.entries.firstOrNull { it.wire.toString() == parts[2] } ?: return null
            if (!normal && method.reduced) return null
            // WebRTC shares GATT framing. Keep consent for audible playback transport-specific.
            if (parts.getOrNull(3) == "internet") {
                if (method != HandsetMethod.LOW || CallMedia.read(parts[1]) != CallMedia.GATT) return null
                return Route(normal, CallMedia.GATT, method, internet = true)
            }
            val sim = if (parts.size < 4) SimPath.SYSTEM else
                SimPath.entries.firstOrNull { it != SimPath.SYSTEM && it.name.lowercase() == parts[3] } ?: return null
            if (!sim.allowed(normal, method)) return null
            return CallMedia.read(parts[1])?.let { Route(normal, it, method, sim) }
        }
    }
}
