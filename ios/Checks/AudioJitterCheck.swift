import Foundation

@main
struct AudioJitterCheck {
    static let frame = CallAudio.frameLength

    static func push(_ buffer: inout Jitter, frames: Int, level: Float = 0.5) {
        Array(repeating: level, count: frames * frame).withUnsafeBufferPointer { buffer.push($0) }
    }

    static func pull(_ buffer: inout Jitter, frames: Int = 1) -> [Float] {
        var output = Array(repeating: Float.zero, count: frames * frame)
        output.withUnsafeMutableBufferPointer { buffer.pull($0.baseAddress!, $0.count) }
        return output
    }

    static func main() {
        let firstInput = UUID()
        let secondInput = UUID()
        let audioStarted = ContinuousClock.now
        var microphone = MicrophoneReadiness()
        let deadline = microphone.arm(firstInput, now: audioStarted)
        microphone.cancel(keepingDeadline: true)
        precondition(microphone.arm(secondInput, now: audioStarted.advanced(by: .milliseconds(700))) == deadline)
        precondition(!microphone.verify(firstInput) && !microphone.expire(firstInput, now: deadline))
        precondition(!microphone.expire(secondInput, now: deadline.advanced(by: .milliseconds(-1))))
        precondition(microphone.expire(secondInput, now: deadline))
        precondition(microphone.verify(secondInput) && !microphone.verify(secondInput))
        precondition(microphone.arm(firstInput, now: deadline) > deadline)
        microphone.cancel(keepingDeadline: false)
        precondition(!microphone.verify(firstInput))

        precondition(CallAudio.captureAge(now: 2, firstSample: 1.99, duration: 0.02) == .zero)
        precondition(CallAudio.captureAge(now: 2, firstSample: 1.5, duration: 0.02) >= CallAudio.microphoneBudget)
        precondition(CallAudio.frequencies("5")?.0 == 770 && CallAudio.frequencies("5")?.1 == 1336)
        precondition(CallAudio.toneSamples("A") == nil)
        let raw = Data([0, 128, 0, 192, 0, 0, 0, 64, 255, 127, 0, 0]) +
            Data(repeating: 0, count: LANPCM.frameBytes - 12)
        precondition(raw.count == 960 && raw.count <= AudioSeal.maxPayload)
        precondition(LANPCM.decode(raw)?.prefix(6).map { $0 } == [-1, -0.5, 0, 0.5, Float(32_767) / 32_768, 0])
        precondition(LANPCM.decode(raw.dropLast()) == nil)
        let cycle = (0..<LANPCM.frameSamples).map { Float(sin(Double($0) * Double.pi / 100)) }
        var resumed = Array(repeating: Float.zero, count: LANPCM.frameSamples)
        let silence = resumed
        precondition(LANPCM.bridge(silence, into: &resumed) == nil)
        let repaired = LANPCM.bridge(cycle, into: &resumed)
        precondition(repaired?.count == cycle.count && resumed[96] == 0)
        var wifi = Jitter()
        push(&wifi, frames: 2, level: -0.5)
        wifi.setLowLatency(true)
        precondition(pull(&wifi).allSatisfy { $0 == 0 })
        push(&wifi, frames: 1)
        precondition(pull(&wifi).allSatisfy { $0 == 0 })
        push(&wifi, frames: 1)
        precondition(pull(&wifi).last == 0.5)
        wifi.setLowLatency(false)
        push(&wifi, frames: 2)
        precondition(pull(&wifi).allSatisfy { $0 == 0 })
        for digit in "123456789*0#" {
            let samples = CallAudio.toneSamples(digit)!
            precondition(samples.count == frame * 12)
            let peak = samples.prefix(frame * 8).map { abs($0) }.max()!
            precondition((0.105...0.111).contains(peak))
            precondition(samples.suffix(frame * 4).allSatisfy { $0 == 0 })
        }
        var buffer = Jitter()
        push(&buffer, frames: 2)
        precondition(pull(&buffer).allSatisfy { $0 == 0 })
        push(&buffer, frames: 1)
        let first = pull(&buffer, frames: 3)
        precondition(first[0] < 0.01 && first.last == 0.5 && buffer.underruns == 0)

        let gap = pull(&buffer)
        precondition(gap[0] > 0.49 && gap[239] == 0 && gap.last == 0)
        push(&buffer, frames: 3)
        precondition(pull(&buffer).allSatisfy { $0 == 0 })
        push(&buffer, frames: 1)
        precondition(pull(&buffer, frames: 4).last == 0.5 && buffer.underruns == 1)

        _ = pull(&buffer)
        for target in [5, 6, 6] {
            push(&buffer, frames: target - 1)
            precondition(pull(&buffer).allSatisfy { $0 == 0 })
            push(&buffer, frames: 1)
            precondition(pull(&buffer, frames: target).last == 0.5)
            _ = pull(&buffer)
        }
        precondition(buffer.underruns == 5)

        var coc = Jitter(coc: true)
        push(&coc, frames: 2)
        precondition(pull(&coc).allSatisfy { $0 == 0 })
        push(&coc, frames: 2)
        precondition(pull(&coc, frames: 4).last == 0.5 && coc.underruns == 0)
        _ = pull(&coc)
        for target in [5, 6, 7, 7] {
            push(&coc, frames: target)
            precondition(pull(&coc, frames: target).last == 0.5)
            _ = pull(&coc)
        }
        push(&coc, frames: 3, level: -0.5)
        push(&coc, frames: 7)
        let recovered = pull(&coc, frames: 7)
        precondition(coc.trims == 1 && recovered.dropFirst(240).allSatisfy { $0 == 0.5 })
        coc.reset()
        push(&coc, frames: 3)
        precondition(pull(&coc).allSatisfy { $0 == 0 })

        var burst = Jitter()
        push(&burst, frames: 3)
        _ = pull(&burst)
        push(&burst, frames: 8, level: -0.5)
        let trimmed = pull(&burst, frames: 3)
        precondition(burst.trims == 1 && trimmed[0] > 0.49 && trimmed.last == -0.5)
        _ = pull(&burst)
        precondition(burst.underruns == 1)

        var drift = Jitter()
        push(&drift, frames: 3)
        for _ in 0..<15 {
            _ = pull(&drift)
            push(&drift, frames: 1)
        }
        push(&drift, frames: 1, level: 0.02)
        precondition(drift.trims == 0)
        push(&drift, frames: 1, level: 0)
        precondition(drift.quietTrims == 1)
        push(&drift, frames: 1, level: 0)
        precondition(drift.quietTrims == 1)
        precondition(pull(&drift, frames: 4).last == 0.02)

        var variable = Jitter(coc: true)
        push(&variable, frames: 4)
        for index in 0..<18 {
            variable.observeArrival(ms: UInt64(index * 40), paired: true, lost: false)
            _ = pull(&variable)
            push(&variable, frames: 1)
        }
        precondition(variable.jitterMs == 0)
        variable.observeArrival(ms: 760, paired: true, lost: false)
        push(&variable, frames: 1, level: 0)
        precondition(variable.jitterMs == 40 && variable.quietTrims == 0)
        for index in 1...14 { variable.observeArrival(ms: 760 + UInt64(index * 40), paired: true, lost: false) }
        push(&variable, frames: 1, level: 0)
        precondition(variable.quietTrims == 1)
        variable.observeArrival(ms: 1_400, paired: true, lost: true)
        precondition(variable.jitterMs == 80)

        var longCall = Jitter()
        push(&longCall, frames: 3)
        _ = pull(&longCall, frames: 3)
        _ = pull(&longCall)
        push(&longCall, frames: 4)
        for _ in 0..<(12 * 60 * 50) {
            precondition(pull(&longCall).last == 0.5)
            push(&longCall, frames: 1)
        }
        precondition(longCall.underruns == 1)
        _ = pull(&longCall, frames: 5)
        push(&longCall, frames: 4)
        precondition(pull(&longCall).last == 0.5)

        let start = ContinuousClock.now
        var report = CallAudioReport(timestamp: Date(timeIntervalSince1970: 0), started: start)
        report.bluetoothBlocked(at: start)
        report.bluetoothBlocked(at: start.advanced(by: .milliseconds(30)))
        report.bluetoothWritable(at: start.advanced(by: .milliseconds(620)))
        report.bluetoothWritable(at: start.advanced(by: .milliseconds(900)))
        report.add(.microphoneTapStarted, at: start.advanced(by: .milliseconds(10)))
        report.encoded = 4
        report.submitted = 3
        report.expired = 1
        let payload = report.diagnostics
        let events = payload["events"] as! [[String: Any]]
        let uplink = payload["uplink"] as! [String: Any]
        precondition(payload["started_at_ms"] as? Int64 == 0)
        precondition(events.compactMap { $0["code"] as? String } == ["microphone_tap_started", "bluetooth_write_paused"])
        precondition(events.compactMap { $0["elapsed_ms"] as? Int } == [10, 620])
        precondition(events[1]["duration_ms"] as? Int == 620)
        precondition(uplink["encoded"] as? Int == 4 && uplink["submitted"] as? Int == 3 && uplink["expired"] as? Int == 1)
        precondition(JSONSerialization.isValidJSONObject(payload))

        report.recordDownlink(1, transport: .l2cap, packetMs: 40, at: start)
        report.recordDownlink(3, transport: .l2cap, packetMs: 40,
                              at: start.advanced(by: .milliseconds(90)))
        report.beginRecovery(at: start.advanced(by: .milliseconds(100)))
        report.beginRecovery(at: start.advanced(by: .milliseconds(250)))
        report.recordDownlink(10, transport: .gatt, packetMs: 20,
                              at: start.advanced(by: .milliseconds(500)))
        report.finishDownlink(at: start.advanced(by: .milliseconds(520)))
        let recoveryEvents = (report.diagnostics["events"] as! [[String: Any]])
            .filter { $0["transport"] != nil }
        precondition(recoveryEvents.compactMap { $0["transport"] as? String } == ["l2cap", "gatt", "gatt"])
        precondition(recoveryEvents[0]["missing_audio_ms"] as? Int == 40)
        precondition(recoveryEvents[0]["max_arrival_gap_ms"] as? Int == 90)
        precondition(recoveryEvents[1]["code"] as? String == "audio_resumed")
        precondition(recoveryEvents[1]["duration_ms"] as? Int == 400)
        precondition(recoveryEvents[2]["received"] as? Int == 1 && recoveryEvents[2]["missing"] as? Int == 0)

        for _ in 0..<55 { report.add(.routeChanged) }
        precondition((report.diagnostics["events"] as? [[String: Any]])?.count == 50)

        print("Audio jitter checks passed")
    }
}
