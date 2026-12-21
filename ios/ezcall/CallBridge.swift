import AVFoundation
import CallKit
import UIKit
import os

/// Shows Android SIM calls in the iOS call interface. Answer, end and dial actions go to Android, which owns the
/// call. Android reports the real call state back.
@MainActor
final class CallBridge: NSObject {
    private struct Entry {
        let outgoing: Bool
        var answered = false
        var connected = false
        var incomingPresented = false
        var appEndAction: UUID?
    }

    weak var relay: RelayController?
    private(set) var audioActive = false
    private let provider: CXProvider
    private let controller = CXCallController()
    private let logger = Logger(subsystem: "app.xcall.relay", category: "CallKit")
    private var entries = [UUID: Entry]()
    private var answering: CXAnswerCallAction?
    private var holds = [UUID: CXSetHeldCallAction]()
    private var reconciling = Set<UUID>()
    private var takeoverActions = Set<UUID>()

    override init() {
        provider = CXProvider(configuration: Self.makeConfiguration())
        super.init()
        provider.setDelegate(self, queue: nil)
        controller.callObserver.setDelegate(self, queue: nil)
    }

    static func makeConfiguration() -> CXProviderConfiguration {
        let configuration = CXProviderConfiguration()
        configuration.supportsVideo = false
        configuration.maximumCallGroups = 2
        configuration.maximumCallsPerCallGroup = 1
        configuration.supportedHandleTypes = [.phoneNumber, .generic]
        configuration.includesCallsInRecents = true
        configuration.iconTemplateImageData = UIImage(named: "CallProviderIcon")?.pngData()
        return configuration
    }

    var hasOngoingCall: Bool {
        audioActive || answering != nil || entries.values.contains { $0.outgoing || $0.connected }
    }

    func has(_ id: UUID) -> Bool { entries[id] != nil }
    func isAnswering(_ id: UUID) -> Bool { answering?.callUUID == id }

    @discardableResult
    private func finishAnswer(_ id: UUID, connectedAt: Date? = nil) -> Bool {
        guard let action = answering, action.callUUID == id else { return false }
        answering = nil
        guard !action.isComplete, action.timeoutDate > Date() else { return false }
        if let connectedAt {
            action.fulfill(withDateConnected: connectedAt)
            return true
        }
        action.fail()
        return false
    }

    func setReconnecting(_ id: UUID, name: String, reconnecting: Bool) {
        guard entries[id] != nil else { return }
        let details = CXCallUpdate()
        details.localizedCallerName = reconnecting ? ezText("%@ · Reconnecting…", name) : name
        details.supportsHolding = false
        provider.reportCall(with: id, updated: details)
    }

    func reportIncoming(_ id: UUID, address: String, name: String, hold: Bool = false,
                        fallback: @escaping @MainActor () -> Void) {
        let details = update(address: address, name: name, hold: hold, dtmf: relay?.enhancedCalls == true)
        if let entry = entries[id] {
            provider.reportCall(with: id, updated: details)
            if entry.incomingPresented { relay?.ringPresented(id) }
            return
        }
        entries[id] = Entry(outgoing: false)
        provider.reportNewIncomingCall(with: id, update: details) { [weak self] error in
            Task { @MainActor in
                guard let self, self.entries[id] != nil else { return }
                if error == nil {
                    self.entries[id]?.incomingPresented = true
                    self.relay?.ringPresented(id)
                } else {
                    self.entries[id] = nil
                    fallback()
                }
            }
        }
    }

    private func pushUpdate() -> CXCallUpdate {
        let label = ezText("Incoming call on Android")
        let details = CXCallUpdate()
        details.remoteHandle = CXHandle(type: .generic, value: label)
        details.localizedCallerName = label
        details.hasVideo = false
        details.supportsHolding = false
        details.supportsGrouping = false
        details.supportsUngrouping = false
        details.supportsDTMF = false
        return details
    }

    /// Presents an authenticated call wake-up until Android reports the call over Bluetooth.
    func reportPush(_ id: UUID, completion: @escaping () -> Void) {
        let details = pushUpdate()
        let logger = self.logger
        let wasReported = entries[id] != nil
        if !wasReported { entries[id] = Entry(outgoing: false) }
        provider.reportNewIncomingCall(with: id, update: details) { [weak self] error in
            if let error {
                logger.error("Could not report VoIP push to CallKit code=\((error as NSError).code, privacy: .public)")
            }
            Task { @MainActor in
                if !wasReported {
                    if error == nil {
                        self?.entries[id]?.incomingPresented = true
                        self?.relay?.ringPresented(id)
                    } else { self?.entries[id] = nil }
                }
                completion()
            }
        }
    }

    /// End mandatory reports immediately. CallKit controls any brief UI and Recents entry.
    func reportEndedPush(_ id: UUID, reason: CXCallEndedReason, completion: @escaping () -> Void) {
        let details = pushUpdate()
        let logger = self.logger
        let provider = self.provider
        provider.reportNewIncomingCall(with: id, update: details) { error in
            if error == nil {
                provider.reportCall(with: id, endedAt: nil, reason: reason)
            } else {
                logger.error("Could not report ended VoIP push to CallKit code=\((error as NSError).code, privacy: .public)")
            }
            Task { @MainActor in completion() }
        }
    }

    func requestOutgoingCall(_ action: CXStartCallAction, takeover: Bool = false,
                             onRejection: @escaping @MainActor () -> Void) {
        let actionID = action.uuid
        if takeover { takeoverActions.insert(actionID) }
        controller.request(CXTransaction(action: action)) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                self?.takeoverActions.remove(actionID)
                onRejection()
            }
        }
    }

    /// Android reports that the SIM call is connected.
    func connected(_ id: UUID) {
        guard var entry = entries[id], !entry.connected else { return }
        let connectedAt = Date()
        if isAnswering(id) {
            entry.answered = finishAnswer(id, connectedAt: connectedAt)
        }
        if entry.outgoing || entry.answered {
            entry.connected = true
            entries[id] = entry
            logger.notice("Android reports an active SIM call (CallKit audio active=\(self.audioActive, privacy: .public))")
            relay?.phoneCallConnected(id, at: connectedAt)
            if entry.outgoing { provider.reportOutgoingCall(with: id, connectedAt: connectedAt) }
        } else {
            // Answered on the Android phone itself. Its audio stays there.
            entries[id] = nil
            relay?.phoneCallEnded(id)
            provider.reportCall(with: id, endedAt: nil, reason: .answeredElsewhere)
        }
    }

    func ended(_ id: UUID, reason: CXCallEndedReason) {
        let entry = entries.removeValue(forKey: id)
        finishHold(id, with: nil)
        finishAnswer(id)
        relay?.phoneCallEnded(id)
        guard let entry else { return }
        let missed = reason == .remoteEnded && !entry.outgoing && !entry.answered
        provider.reportCall(with: id, endedAt: nil, reason: missed ? .unanswered : reason)
    }

    func endAll(reason: CXCallEndedReason) {
        for id in Array(entries.keys) { ended(id, reason: reason) }
    }

    func requestMute(_ id: UUID, muted: Bool) {
        guard has(id) else { return }
        controller.request(CXTransaction(action: CXSetMutedCallAction(call: id, muted: muted))) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                guard self?.has(id) == true else { return }
                self?.relay?.callFailed("Couldn’t change the microphone state.")
            }
        }
    }

    func requestEnd(_ id: UUID) {
        guard var entry = entries[id], entry.appEndAction == nil else { return }
        let action = CXEndCallAction(call: id)
        let actionID = action.uuid
        entry.appEndAction = actionID
        entries[id] = entry
        controller.request(CXTransaction(action: action)) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in
                guard let self, self.entries[id]?.appEndAction == actionID else { return }
                self.entries[id]?.appEndAction = nil
                self.logger.info("EasyCall end transaction rejected")
                self.relay?.phoneCallEndFailed(id)
            }
        }
    }

    func requestHold(_ id: UUID, held: Bool) {
        guard has(id) else { return }
        controller.request(CXTransaction(action: CXSetHeldCallAction(call: id, onHold: held))) { [weak self] error in
            guard error != nil else { return }
            Task { @MainActor in self?.relay?.callFailed("Couldn’t change the hold state.") }
        }
    }

    func finishHold(_ id: UUID, with state: Bool?) {
        guard let action = holds[id], state == nil || state == action.isOnHold else { return }
        holds[id] = nil
        if let state, state == action.isOnHold { action.fulfill() }
        else { action.fail() }
    }

    func reconcileHold(_ id: UUID, held: Bool) {
        guard has(id), holds[id] == nil,
              let call = controller.callObserver.calls.first(where: { $0.uuid == id }),
              call.isOnHold != held, reconciling.insert(id).inserted else { return }
        controller.request(CXTransaction(action: CXSetHeldCallAction(call: id, onHold: held))) { [weak self] _ in
            Task { @MainActor in self?.reconciling.remove(id) }
        }
    }

    func updateManaged(_ id: UUID, address: String, name: String, hold: Bool) {
        guard has(id) else { return }
        provider.reportCall(with: id, updated: update(address: address, name: name, hold: hold, dtmf: true))
    }

    private func update(address: String, name: String, hold: Bool = false, dtmf: Bool = false) -> CXCallUpdate {
        let update = CXCallUpdate()
        update.remoteHandle = address.isEmpty ? CXHandle(type: .generic, value: name) : CXHandle(type: .phoneNumber, value: address)
        if !name.isEmpty { update.localizedCallerName = name }
        update.hasVideo = false
        update.supportsHolding = hold
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = dtmf
        return update
    }

    private func prepareAudioSession() {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
        } catch {
            logger.error("Could not configure CallKit voice audio session")
        }
        try? session.setPreferredSampleRate(CallAudio.sampleRate)
        try? session.setPreferredIOBufferDuration(0.01)
        try? session.setAllowHapticsAndSystemSoundsDuringRecording(true)
    }
}

extension CallBridge: @preconcurrency CXCallObserverDelegate {
    func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        guard entries[call.uuid] != nil else { return }
        if call.hasEnded {
            let otherCall = callObserver.calls.contains { $0.uuid != call.uuid && !$0.hasEnded }
            logger.notice("CallKit observer reports local end (audio active=\(self.audioActive, privacy: .public), another call=\(otherCall, privacy: .public))")
            entries[call.uuid] = nil
            finishHold(call.uuid, with: nil)
            finishAnswer(call.uuid)
            relay?.callPresentationEnded(call.uuid)
            relay?.phoneCallEnded(call.uuid)
        } else if call.hasConnected {
            logger.info("iOS reports an active ezcall call")
        }
    }
}

extension CallBridge: @preconcurrency CXProviderDelegate {
    func providerDidReset(_ provider: CXProvider) {
        logger.notice("CallKit provider reset")
        answering = nil
        holds.removeAll()
        reconciling.removeAll()
        entries.removeAll()
        audioActive = false
        relay?.callsReset()
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        guard entries[action.callUUID] != nil, answering == nil else {
            action.fail()
            return
        }
        relay?.callMuted(false)
        prepareAudioSession()
        answering = action
        if relay?.callAnswer(action.callUUID) != true { finishAnswer(action.callUUID) }
    }

    func provider(_ provider: CXProvider, timedOutPerforming action: CXAction) {
        if let end = action as? CXEndCallAction, entries[end.callUUID]?.appEndAction == end.uuid {
            entries[end.callUUID]?.appEndAction = nil
            logger.info("EasyCall end transaction timed out")
            relay?.phoneCallEndFailed(end.callUUID)
        }
        if let held = action as? CXSetHeldCallAction, holds[held.callUUID] === held {
            holds[held.callUUID] = nil
            relay?.callFailed("Couldn’t change the hold state.")
        }
        guard let answer = action as? CXAnswerCallAction else { return }
        logger.notice("CallKit answer action timed out")
        guard answering === answer else { return }
        answering = nil
        relay?.callPresentationEnded(answer.callUUID)
        ended(answer.callUUID, reason: .failed)
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        let id = action.callUUID
        if relay?.canEndRelayCall(id) == false {
            // Android doesn't let this iPhone end calls, but a failed end action leaves a ringing call that can't
            // be declined on the Lock Screen. Only the iPhone presentation ends; the call continues on Android.
            if let entry = entries.removeValue(forKey: id) {
                finishHold(id, with: nil)
                finishAnswer(id)
                relay?.endPresentationOnly(id, ringing: !entry.outgoing && !entry.answered && !entry.connected)
                relay?.phoneCallEnded(id)
            }
            action.fulfill()
            return
        }
        if let entry = entries.removeValue(forKey: id) {
            finishHold(id, with: nil)
            let fromApp = entry.appEndAction == action.uuid
            let answerExpired = answering.map { $0.callUUID == id && $0.timeoutDate <= Date() } ?? false
            finishAnswer(id)
            if answerExpired && !fromApp {
                logger.notice("CallKit end action arrived after the answer deadline")
                relay?.callPresentationEnded(id)
            } else {
                let otherCall = controller.callObserver.calls.contains { $0.uuid != id && !$0.hasEnded }
                logger.notice("Forwarding end action (requested in EasyCall=\(fromApp, privacy: .public), another call=\(otherCall, privacy: .public))")
                relay?.callHangUp(id)
            }
            relay?.phoneCallEnded(id)
        } else {
            logger.debug("CallKit end action has no live EasyCall entry")
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        let id = action.callUUID
        let number = action.handle.value
        entries[id] = Entry(outgoing: true)
        guard let relay else { entries[id] = nil; action.fail(); return }
        let taking = takeoverActions.remove(action.uuid) != nil
        guard taking ? (relay.isTakingCall(id) && relay.controlManagedCall(id, action: "take"))
                     : relay.callDial(id, number: number) else {
            if taking { relay.takeoverFailed(id) }
            entries[id] = nil
            action.fail()
            return
        }
        relay.callMuted(false)
        prepareAudioSession()
        let name = relay.name(for: number)
        provider.reportOutgoingCall(with: id, startedConnectingAt: nil)
        provider.reportCall(with: id, updated: update(address: number, name: name == number ? "" : name))
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        let id = action.callUUID
        guard has(id), let current = relay?.managedHoldState(id) else { action.fail(); return }
        if current == action.isOnHold { action.fulfill(); return }
        guard holds[id] == nil, relay?.setManagedHold(id, onHold: action.isOnHold) == true else {
            action.fail()
            return
        }
        holds[id] = action
    }

    func provider(_ provider: CXProvider, perform action: CXPlayDTMFCallAction) {
        guard has(action.callUUID), let digit = action.digits.first, action.digits.count == 1,
              relay?.canSendSystemTone(action.callUUID) == true,
              relay?.sendCallTone(digit, for: action.callUUID) == true else { action.fail(); return }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        relay?.callMuted(action.isMuted)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        logger.notice("CallKit activated audio session")
        audioActive = true
        relay?.callAudioSession(true)
    }

    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        logger.notice("CallKit deactivated audio session")
        audioActive = false
        relay?.callAudioSession(false)
    }
}
