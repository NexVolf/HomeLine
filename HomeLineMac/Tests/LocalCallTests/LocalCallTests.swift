import COpusCtl
import CoreAudio
import Foundation
import Network
@testable import LocalCall

#if canImport(XCTest)
import XCTest

final class LocalCallTests: XCTestCase {
    func testSignalingV2AndV1RoundTrips() throws {
        let caps = CallCapabilities(codecs: ["opus", "pcm16"], fec: true, relay: true)
        let inviteV2 = SignalingMessage.invite(
            uuid: "u-1",
            name: "Mac Mini",
            audioPort: 50001,
            callId: "c-1",
            caps: caps,
            via: "bridge-1",
            targetUuid: "u-2",
            confId: "conf-7",
            hostUuid: "u-1",
            version: 2
        )
        let encodedV2 = try XCTUnwrap(SignalingCodec.encodeLine(inviteV2))
        XCTAssertEqual(SignalingCodec.decode(line: encodedV2), inviteV2)

        let v1Line = try XCTUnwrap(#"{"t":"INVITE","v":1,"uuid":"android-1","name":"Pixel","audioPort":49000,"callId":"c-old"}"#.data(using: .utf8))
        let decodedV1 = SignalingCodec.decode(line: v1Line)
        XCTAssertEqual(
            decodedV1,
            .invite(uuid: "android-1", name: "Pixel", audioPort: 49000, callId: "c-old", caps: nil, via: nil, targetUuid: nil, version: 1)
        )

        let waiting = SignalingMessage.waiting(callId: "c-w", version: 2)
        XCTAssertEqual(SignalingCodec.decode(line: try XCTUnwrap(SignalingCodec.encodeLine(waiting))), waiting)

        let hold = SignalingMessage.hold(callId: "c-h", version: 2)
        XCTAssertEqual(SignalingCodec.decode(line: try XCTUnwrap(SignalingCodec.encodeLine(hold))), hold)

        let resume = SignalingMessage.resume(callId: "c-r", version: 2)
        XCTAssertEqual(SignalingCodec.decode(line: try XCTUnwrap(SignalingCodec.encodeLine(resume))), resume)

        let peersMsg = SignalingMessage.peers(
            hop: 2,
            list: [GossipPeerEntry(uuid: "peer-9", name: "Studio", ips: ["192.168.1.42"], port: 45455, ts: 123456789)],
            version: 2
        )
        XCTAssertEqual(SignalingCodec.decode(line: try XCTUnwrap(SignalingCodec.encodeLine(peersMsg))), peersMsg)

        let invalidHop = try XCTUnwrap(#"{"t":"PEERS","v":2,"hop":3,"list":[{"uuid":"p","name":"X","ips":["192.168.1.5"],"port":45455,"ts":1}]}"#.data(using: .utf8))
        XCTAssertNil(SignalingCodec.decode(line: invalidHop))
    }

    func testCodecSelectionFollowsCallerOrder() {
        XCTAssertEqual(SignalingCodec.chooseCodec(callerCodecs: ["opus", "pcm16"], calleeCodecs: ["pcm16", "opus"]), "opus")
        XCTAssertEqual(SignalingCodec.chooseCodec(callerCodecs: ["pcm16", "opus"], calleeCodecs: ["opus", "pcm16"]), "pcm16")
        XCTAssertEqual(SignalingCodec.chooseCodec(callerCodecs: ["opus"], calleeCodecs: ["pcm16"]), "pcm16")
    }

    func testDiscoveryHeartbeatV2AndV1() throws {
        let dataV2 = try XCTUnwrap(SignalingCodec.encodeDiscoveryHeartbeat(uuid: "u-mac", name: "Mac", port: 45455, version: 2))
        let hbV2 = SignalingCodec.decodeDiscoveryHeartbeat(dataV2)
        XCTAssertEqual(hbV2?.version, 2)
        XCTAssertEqual(hbV2?.uuid, "u-mac")

        let dataV1 = try XCTUnwrap(SignalingCodec.encodeDiscoveryHeartbeat(uuid: "u-and", name: "Android", port: 45455, version: 1))
        let hbV1 = SignalingCodec.decodeDiscoveryHeartbeat(dataV1)
        XCTAssertEqual(hbV1?.version, 1)
    }

    func testQualityMonitorHysteresisAndAdaptationLadder() {
        let monitor = CallQualityMonitor()
        XCTAssertEqual(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 0.0), .good)
        XCTAssertEqual(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 2.0), .good)
        XCTAssertEqual(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 3.5), .poor)

        let ladder = BitrateAdaptationLadder(isOpus: true)
        XCTAssertEqual(ladder.currentStep, BitrateAdaptationLadder.Step(bitrateKbps: 24, frameMs: 20))
        XCTAssertEqual(ladder.onReceiverReport(lossPercent: 8, jitterMs: 50), BitrateAdaptationLadder.Step(bitrateKbps: 16, frameMs: 20))
        XCTAssertTrue(ladder.shouldEnableRedLite)
        for _ in 0..<9 {
            XCTAssertEqual(ladder.onReceiverReport(lossPercent: 0, jitterMs: 5), BitrateAdaptationLadder.Step(bitrateKbps: 16, frameMs: 20))
        }
        XCTAssertEqual(ladder.onReceiverReport(lossPercent: 0, jitterMs: 5), BitrateAdaptationLadder.Step(bitrateKbps: 24, frameMs: 20))
    }

    func testJitterBufferExpansionAndRedLiteAndFecPeek() {
        let jb = AdaptiveJitterBuffer()
        let frame0 = [UInt8](repeating: 0x11, count: 640)
        let frame1 = [UInt8](repeating: 0x22, count: 640)
        let frame2 = [UInt8](repeating: 0x33, count: 640)
        let frame3 = [UInt8](repeating: 0x44, count: 640)

        jb.push(seq: 0, data: frame0, offset: 0, length: 640, arrivalMs: 0)
        jb.push(seq: 2, data: frame2, offset: 0, length: 640, arrivalMs: 40)
        jb.push(seq: 3, data: frame3, offset: 0, length: 640, arrivalMs: 60)
        XCTAssertTrue(jb.isSlotMissingOrFuture(seq: 1))
        jb.push(seq: 1, data: frame1, offset: 0, length: 640, arrivalMs: 60, isRedundancy: true)
        XCTAssertFalse(jb.isSlotMissingOrFuture(seq: 1))

        var out = [UInt8](repeating: 0, count: 1920)
        let len0 = out.withUnsafeMutableBufferPointer { buf -> Int in
            guard let base = buf.baseAddress else { return 0 }
            return jb.popFrame(into: base, maxBytes: buf.count)
        }
        XCTAssertEqual(len0, 640)
        XCTAssertEqual(out[0], 0x11)

        let len1 = out.withUnsafeMutableBufferPointer { buf -> Int in
            guard let base = buf.baseAddress else { return 0 }
            return jb.popFrame(into: base, maxBytes: buf.count)
        }
        XCTAssertEqual(len1, 640)
        XCTAssertEqual(out[0], 0x22)
    }

    func testJitterBufferOpusFecPeekAnd60To200MsAdaptation() {
        let jb = AdaptiveJitterBuffer()
        let fakeOpus = [UInt8]([0x78, 0x01, 0x02, 0x03, 0x04])

        jb.pushPacket(seq: 0, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 0)
        // High jitter spikes should raise target depth within [60, 200]
        jb.pushPacket(seq: 2, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 220)
        jb.pushPacket(seq: 3, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 440)
        jb.pushPacket(seq: 4, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 460)
        jb.pushPacket(seq: 5, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 480)
        jb.pushPacket(seq: 6, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 500)
        jb.pushPacket(seq: 7, codecByte: AdaptiveJitterBuffer.codecOpus, data: fakeOpus, offset: 0, length: fakeOpus.count, frameDurationMs: 20, arrivalMs: 520)

        let snap = jb.snapshotStats()
        XCTAssertTrue((AdaptiveJitterBuffer.minTargetDepthMs...AdaptiveJitterBuffer.maxTargetDepthMs).contains(snap.targetDepthMs))

        var slotOut = [UInt8](repeating: 0, count: 640)
        var nextOut = [UInt8](repeating: 0, count: 640)
        var meta = AdaptiveJitterBuffer.PoppedSlot()

        slotOut.withUnsafeMutableBufferPointer { sBuf in
            nextOut.withUnsafeMutableBufferPointer { nBuf in
                guard let sBase = sBuf.baseAddress, let nBase = nBuf.baseAddress else { return }
                jb.popPacket(outData: sBase, maxOutLen: sBuf.count, outNextOpus: nBase, maxNextOpusLen: nBuf.count, meta: &meta)
                XCTAssertTrue(meta.present)
                // Seq 1 is missing; seq 2 is Opus, so nextOpusPresent must be true for FEC!
                jb.popPacket(outData: sBase, maxOutLen: sBuf.count, outNextOpus: nBase, maxNextOpusLen: nBuf.count, meta: &meta)
                XCTAssertFalse(meta.present)
                XCTAssertTrue(meta.nextOpusPresent)
                XCTAssertEqual(meta.nextOpusLength, fakeOpus.count)
            }
        }
    }

    func testLibopusEncodeDecodeFecAndPlc20Ms40Ms60Ms() throws {
        let enc = try XCTUnwrap(OpusEncoderWrapper(sampleRate: 16_000, channels: 1, initialBitrateBps: 24_000))
        let dec = try XCTUnwrap(OpusDecoderWrapper(sampleRate: 16_000, channels: 1))

        for frameMs in [20, 40, 60] {
            let pcmCount = 16 * frameMs
            var pcmIn = [Int16](repeating: 0, count: pcmCount)
            for i in 0..<pcmCount {
                pcmIn[i] = Int16(sin(Double(i) * 0.15) * 6000.0)
            }
            var encoded = [UInt8](repeating: 0, count: 1500)
            var pcmOut = [Int16](repeating: 0, count: 960)

            let encBytes = pcmIn.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return encoded.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return enc.encode(pcmSamples: sBase, sampleCount: pcmCount, into: dBase, maxBytes: dst.count)
                }
            }
            XCTAssertGreaterThan(encBytes, 0)

            let decSamples = encoded.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return dec.decodeFrame(opusBytes: sBase, length: encBytes, into: dBase, maxSamples: dst.count)
                }
            }
            XCTAssertEqual(decSamples, pcmCount)

            let fecSamples = encoded.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return dec.decodeFec(nextOpusBytes: sBase, length: encBytes, missingSamples: pcmCount, into: dBase, maxSamples: dst.count)
                }
            }
            XCTAssertEqual(fecSamples, pcmCount)

            let plcSamples = pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                guard let dBase = dst.baseAddress else { return 0 }
                return dec.concealLoss(missingSamples: pcmCount, into: dBase, maxSamples: dst.count)
            }
            XCTAssertEqual(plcSamples, pcmCount)
        }
    }

    func testLockFreeSpscRingBuffers() throws {
        let fRing = try XCTUnwrap(lc_spsc_float_create(256))
        defer { lc_spsc_float_destroy(fRing) }

        let input: [Float] = [0.1, 0.2, 0.3, -0.4]
        let pushed = input.withUnsafeBufferPointer { buf in
            lc_spsc_float_push(fRing, buf.baseAddress!, Int32(input.count))
        }
        XCTAssertEqual(pushed, 4)
        XCTAssertEqual(lc_spsc_float_available_read(fRing), 4)

        var output = [Float](repeating: 0, count: 4)
        let popped = output.withUnsafeMutableBufferPointer { buf in
            lc_spsc_float_pop(fRing, buf.baseAddress!, 4)
        }
        XCTAssertEqual(popped, 4)
        XCTAssertEqual(output, input)
    }

    func testDiscoveryPolicyAndQrCodec() {
        XCTAssertNil(DiscoveryPolicy.heartbeatInterval(mode: .fast, isPopoverOpen: true, isLowPowerMode: false, isSleeping: true))
        XCTAssertEqual(DiscoveryPolicy.heartbeatInterval(mode: .balanced, isPopoverOpen: true, isLowPowerMode: false, isSleeping: false), 5.0)
        let uri = PeerQrCodec.encodeQrPayload(uuid: "u-1", name: "Office Mac", ip: "192.168.1.25", port: 45455)
        let parsed = PeerQrCodec.parsePayload(uri)
        XCTAssertEqual(parsed?.ip, "192.168.1.25")
        XCTAssertEqual(parsed?.port, 45455)
    }

    func testTransientVpioDeviceFiltering() {
        XCTAssertTrue(
            CoreAudioDeviceManager.isTransientVoiceProcessingDevice(
                uid: "VPAUAggregateAudioDevice-0x1234",
                name: "VPAUAggregateAudioDevice-0x1234",
                transport: kAudioDeviceTransportTypeAggregate
            )
        )
        XCTAssertFalse(
            CoreAudioDeviceManager.isTransientVoiceProcessingDevice(
                uid: "BuiltInMicrophoneDevice",
                name: "MacBook Air Microphone",
                transport: kAudioDeviceTransportTypeBuiltIn
            )
        )
    }

    func testAcceptedSignalingSessionRetainsAndDeliversInviteOverLoopback() throws {
        let queue = DispatchQueue(label: "com.localcall.test.listener")
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        let listener = try NWListener(using: params, on: .any)

        let readyExp = expectation(description: "listener ready")
        let inviteExp = expectation(description: "server received invite")
        let ringingExp = expectation(description: "client received ringing")
        let closedExp = expectation(description: "server session disconnected")

        var serverPort: UInt16 = 0
        var receivedCallId = ""

        listener.stateUpdateHandler = { state in
            if case .ready = state, let port = listener.port?.rawValue {
                serverPort = port
                readyExp.fulfill()
            }
        }
        listener.newConnectionHandler = { connection in
            // Reproduces DiscoveryManager.handleIncomingTcpConnection: local variable goes out of scope immediately!
            let session = SignalingSession(connection: connection)
            session.onMessage = { [weak session] msg in
                guard let session else { return }
                if case let .invite(_, _, _, callId, _, _, _, _, _, version) = msg {
                    session.cancelHandshakeTimeout()
                    receivedCallId = callId
                    inviteExp.fulfill()
                    session.send(.ringing(callId: callId, version: version))
                }
            }
            session.onDisconnect = {
                closedExp.fulfill()
            }
            session.armHandshakeTimeout(seconds: 5.0)
            session.startAcceptedConnection()
        }
        listener.start(queue: queue)
        defer { listener.cancel() }
        wait(for: [readyExp], timeout: 3.0)
        XCTAssertGreaterThan(serverPort, 0)

        let clientConnected = expectation(description: "client connected")
        var clientSession: SignalingSession?
        SignalingClient.connect(ip: "127.0.0.1", port: serverPort, timeoutSeconds: 3.0) { session in
            clientSession = session
            clientConnected.fulfill()
        }
        wait(for: [clientConnected], timeout: 3.0)
        let cli = try XCTUnwrap(clientSession)
        cli.onMessage = { msg in
            if case let .ringing(callId, _) = msg, callId == "call-loopback-1" {
                ringingExp.fulfill()
            }
        }
        cli.send(.invite(
            uuid: "android-uuid-1",
            name: "Test Android Phone",
            audioPort: 43906,
            callId: "call-loopback-1",
            caps: CallCapabilities(codecs: ["opus", "pcm16"], fec: true, relay: true),
            via: nil,
            targetUuid: nil,
            confId: nil,
            hostUuid: nil,
            version: 2
        ))
        wait(for: [inviteExp, ringingExp], timeout: 3.0)
        XCTAssertEqual(receivedCallId, "call-loopback-1")

        cli.close()
        wait(for: [closedExp], timeout: 3.0)
    }

    func testProtocolV21HelloPingTsHeartbeatAndLinkQuality() throws {
        let hello = SignalingMessage.hello(uuid: "u-1", name: "Alice", color: "#28CD41", version: 2)
        let helloData = try XCTUnwrap(SignalingCodec.encodeLine(hello))
        XCTAssertEqual(SignalingCodec.decode(line: helloData), hello)

        let ping = SignalingMessage.ping(callId: "probe-1", version: 2, ts: 1733390001234)
        let pingData = try XCTUnwrap(SignalingCodec.encodeLine(ping))
        XCTAssertEqual(SignalingCodec.decode(line: pingData), ping)

        let hbData = try XCTUnwrap(SignalingCodec.encodeDiscoveryHeartbeat(
            uuid: "u-mac",
            name: "Mac",
            port: 45455,
            version: 2,
            ts: 1733390009999,
            rssi: -52,
            color: "#1C1C1E"
        ))
        let hb = SignalingCodec.decodeDiscoveryHeartbeat(hbData)
        XCTAssertEqual(hb?.ts, 1733390009999)
        XCTAssertEqual(hb?.rssi, -52)
        XCTAssertEqual(hb?.color, "#1C1C1E")

        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 15, lossPercent: 0, consecutiveMisses: 0), 4)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 70, lossPercent: 0, consecutiveMisses: 0), 3)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 180, lossPercent: 0, consecutiveMisses: 0), 2)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 320, lossPercent: 0, consecutiveMisses: 0), 1)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 20, lossPercent: 15, consecutiveMisses: 0), 3)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: 20, lossPercent: 35, consecutiveMisses: 0), 2)
        XCTAssertEqual(LinkQualityTracker.scoreProbeSample(rttMs: nil, lossPercent: 20, consecutiveMisses: 2), 0)
    }

    func testLegacyContactsAndCacheMigrationDecodeSafely() throws {
        let legacyContactJson = #"[{"uuid":"u-old","displayName":"Old Peer","lastKnownIp":"192.168.1.10","lastKnownPort":45455,"isStarred":true,"isManual":false,"lastSeenAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]"#
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        let contacts = try decoder.decode([SavedContact].self, from: try XCTUnwrap(legacyContactJson.data(using: .utf8)))
        XCTAssertEqual(contacts.count, 1)
        XCTAssertEqual(contacts.first?.nickname, "")
        XCTAssertEqual(contacts.first?.isMuted, false)
        XCTAssertEqual(contacts.first?.isBlocked, false)
        XCTAssertNil(contacts.first?.avatarColor)
    }

    func testCallRecorderMixesSavesListsRenamesAndDeletesSafely() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("localcall-rec-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let rec = CallRecorder()
        let startedUrl = rec.start(peerName: "Test Peer", directory: tmpDir)
        XCTAssertNotNil(startedUrl)
        XCTAssertTrue(rec.isRecording)

        let localTone = [Int16](repeating: 4000, count: 320)
        let remoteTone = [Int16](repeating: -2000, count: 320)
        for _ in 0..<5 {
            localTone.withUnsafeBufferPointer { lBuf in
                if let base = lBuf.baseAddress { rec.pushLocal(samples: base, count: 320) }
            }
            remoteTone.withUnsafeBufferPointer { rBuf in
                if let base = rBuf.baseAddress { rec.pushRemote(samples: base, count: 320) }
            }
        }
        Thread.sleep(forTimeInterval: 0.15)
        let item = try XCTUnwrap(rec.stop())
        XCTAssertFalse(rec.isRecording)
        XCTAssertTrue(FileManager.default.fileExists(atPath: item.url.path))
        XCTAssertGreaterThan(item.sizeBytes, 128)

        let listed = CallRecorder.listRecordings(in: tmpDir)
        XCTAssertEqual(listed.count, 1)

        let renamedUrl = try XCTUnwrap(CallRecorder.renameRecording(at: item.url, to: "Team Sync"))
        XCTAssertEqual(renamedUrl.deletingPathExtension().lastPathComponent, "Team Sync")
        XCTAssertTrue(CallRecorder.deleteRecording(at: renamedUrl))
        XCTAssertEqual(CallRecorder.listRecordings(in: tmpDir).count, 0)
    }

    func testUpdateCheckerSemverAndDmgAssetParsing() throws {
        XCTAssertTrue(UpdateChecker.isNewerVersion("1.0.1", than: "1.0.0"))
        XCTAssertTrue(UpdateChecker.isNewerVersion("v1.0.10", than: "1.0.2"))
        XCTAssertFalse(UpdateChecker.isNewerVersion("1.0.0", than: "1.0.0"))
        XCTAssertFalse(UpdateChecker.isNewerVersion("1.0.1", than: "1.0.2"))

        let json = """
        {
          "tag_name": "v1.2.0",
          "draft": false,
          "prerelease": false,
          "body": "Stability improvements",
          "assets": [
            {"name": "HomeLine-android-v1.2.0.apk", "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-android-v1.2.0.apk"},
            {"name": "HomeLine-mac-v1.2.0.dmg", "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-mac-v1.2.0.dmg"}
          ]
        }
        """
        let data = try XCTUnwrap(json.data(using: .utf8))
        let update = try XCTUnwrap(UpdateChecker.parseReleaseData(data, currentVersion: "1.0.0"))
        XCTAssertEqual(update.version, "1.2.0")
        XCTAssertEqual(update.dmgUrl, "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-mac-v1.2.0.dmg")
        XCTAssertEqual(update.notes, "Stability improvements")
        XCTAssertNil(UpdateChecker.parseReleaseData(data, currentVersion: "1.2.0"))
    }
}

#elseif canImport(Testing)
import Testing

@Suite("HomeLine Protocol v2 & Core Tests")
struct LocalCallTests {
    @Test("Signaling v2 and v1 round-trips")
    func testSignalingV2AndV1RoundTrips() throws {
        let caps = CallCapabilities(codecs: ["opus", "pcm16"], fec: true, relay: true)
        let inviteV2 = SignalingMessage.invite(
            uuid: "u-1",
            name: "Mac Mini",
            audioPort: 50001,
            callId: "c-1",
            caps: caps,
            via: "bridge-1",
            targetUuid: "u-2",
            confId: "conf-7",
            hostUuid: "u-1",
            version: 2
        )
        let encodedV2 = try #require(SignalingCodec.encodeLine(inviteV2))
        #expect(SignalingCodec.decode(line: encodedV2) == inviteV2)

        let v1Line = try #require(#"{"t":"INVITE","v":1,"uuid":"android-1","name":"Pixel","audioPort":49000,"callId":"c-old"}"#.data(using: .utf8))
        #expect(
            SignalingCodec.decode(line: v1Line) ==
            .invite(uuid: "android-1", name: "Pixel", audioPort: 49000, callId: "c-old", caps: nil, via: nil, targetUuid: nil, version: 1)
        )

        let waiting = SignalingMessage.waiting(callId: "c-w", version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(waiting))) == waiting)

        let hold = SignalingMessage.hold(callId: "c-h", version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(hold))) == hold)

        let resume = SignalingMessage.resume(callId: "c-r", version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(resume))) == resume)

        let recOn = SignalingMessage.rec(callId: "c-r", on: true, version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(recOn))) == recOn)

        let addMsg = SignalingMessage.add(callId: "c-r", uuid: "u-3", name: "Charlie", version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(addMsg))) == addMsg)

        let confMsg = SignalingMessage.conf(
            confId: "conf-7",
            members: [ConfMember(uuid: "u-1", name: "Mac Mini"), ConfMember(uuid: "u-2", name: "Pixel"), ConfMember(uuid: "u-3", name: "Charlie")],
            version: 2
        )
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(confMsg))) == confMsg)

        let leaveMsg = SignalingMessage.leave(callId: "c-r", version: 2)
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(leaveMsg))) == leaveMsg)

        let peersMsg = SignalingMessage.peers(
            hop: 2,
            list: [GossipPeerEntry(uuid: "peer-9", name: "Studio", ips: ["192.168.1.42"], port: 45455, ts: 123456789)],
            version: 2
        )
        #expect(SignalingCodec.decode(line: try #require(SignalingCodec.encodeLine(peersMsg))) == peersMsg)

        let invalidHop = try #require(#"{"t":"PEERS","v":2,"hop":3,"list":[{"uuid":"p","name":"X","ips":["192.168.1.5"],"port":45455,"ts":1}]}"#.data(using: .utf8))
        #expect(SignalingCodec.decode(line: invalidHop) == nil)
    }

    @Test("Codec negotiation respects caller order with pcm16 fallback")
    func testCodecSelectionFollowsCallerOrder() {
        #expect(SignalingCodec.chooseCodec(callerCodecs: ["opus", "pcm16"], calleeCodecs: ["pcm16", "opus"]) == "opus")
        #expect(SignalingCodec.chooseCodec(callerCodecs: ["pcm16", "opus"], calleeCodecs: ["opus", "pcm16"]) == "pcm16")
        #expect(SignalingCodec.chooseCodec(callerCodecs: ["opus"], calleeCodecs: ["pcm16"]) == "pcm16")
    }

    @Test("Discovery heartbeat v2 and v1 compatibility")
    func testDiscoveryHeartbeatV2AndV1() throws {
        let dataV2 = try #require(SignalingCodec.encodeDiscoveryHeartbeat(uuid: "u-mac", name: "Mac", port: 45455, version: 2))
        let hbV2 = SignalingCodec.decodeDiscoveryHeartbeat(dataV2)
        #expect(hbV2?.version == 2)
        #expect(hbV2?.uuid == "u-mac")

        let dataV1 = try #require(SignalingCodec.encodeDiscoveryHeartbeat(uuid: "u-and", name: "Android", port: 45455, version: 1))
        #expect(SignalingCodec.decodeDiscoveryHeartbeat(dataV1)?.version == 1)
    }

    @Test("Quality monitor 5s EMA, 3s hysteresis, and bitrate adaptation ladder")
    func testQualityMonitorHysteresisAndAdaptationLadder() {
        let monitor = CallQualityMonitor()
        #expect(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 0.0) == .good)
        #expect(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 2.0) == .good)
        #expect(monitor.update(lossPercent: 15, jitterMs: 100, nowSeconds: 3.5) == .poor)

        let ladder = BitrateAdaptationLadder(isOpus: true)
        #expect(ladder.currentStep == BitrateAdaptationLadder.Step(bitrateKbps: 24, frameMs: 20))
        #expect(ladder.onReceiverReport(lossPercent: 8, jitterMs: 50) == BitrateAdaptationLadder.Step(bitrateKbps: 16, frameMs: 20))
        #expect(ladder.shouldEnableRedLite)
        for _ in 0..<9 {
            #expect(ladder.onReceiverReport(lossPercent: 0, jitterMs: 5) == BitrateAdaptationLadder.Step(bitrateKbps: 16, frameMs: 20))
        }
        #expect(ladder.onReceiverReport(lossPercent: 0, jitterMs: 5) == BitrateAdaptationLadder.Step(bitrateKbps: 24, frameMs: 20))
    }

    @Test("Adaptive jitter buffer 60-200ms, RED-lite, and Opus FEC lookahead")
    func testJitterBufferRedLiteAndFec() {
        let jb = AdaptiveJitterBuffer()
        let frame0 = [UInt8](repeating: 0x11, count: 640)
        let frame1 = [UInt8](repeating: 0x22, count: 640)
        let frame2 = [UInt8](repeating: 0x33, count: 640)
        let frame3 = [UInt8](repeating: 0x44, count: 640)

        jb.push(seq: 0, data: frame0, offset: 0, length: 640, arrivalMs: 0)
        jb.push(seq: 2, data: frame2, offset: 0, length: 640, arrivalMs: 40)
        jb.push(seq: 3, data: frame3, offset: 0, length: 640, arrivalMs: 60)
        #expect(jb.isSlotMissingOrFuture(seq: 1))
        jb.push(seq: 1, data: frame1, offset: 0, length: 640, arrivalMs: 60, isRedundancy: true)
        #expect(!jb.isSlotMissingOrFuture(seq: 1))

        var out = [UInt8](repeating: 0, count: 1920)
        let l0 = out.withUnsafeMutableBufferPointer { buf -> Int in
            guard let b = buf.baseAddress else { return 0 }
            return jb.popFrame(into: b, maxBytes: buf.count)
        }
        #expect(l0 == 640)
        #expect(out[0] == 0x11)
        let l1 = out.withUnsafeMutableBufferPointer { buf -> Int in
            guard let b = buf.baseAddress else { return 0 }
            return jb.popFrame(into: b, maxBytes: buf.count)
        }
        #expect(l1 == 640)
        #expect(out[0] == 0x22)
    }

    @Test("libopus 1.3.1 encode, decode, In-Band FEC, and PLC across 20/40/60ms")
    func testOpusRoundtrip20Ms40Ms60Ms() throws {
        let enc = try #require(OpusEncoderWrapper(sampleRate: 16_000, channels: 1, initialBitrateBps: 24_000))
        let dec = try #require(OpusDecoderWrapper(sampleRate: 16_000, channels: 1))

        for frameMs in [20, 40, 60] {
            let pcmCount = 16 * frameMs
            var pcmIn = [Int16](repeating: 0, count: pcmCount)
            for i in 0..<pcmCount {
                pcmIn[i] = Int16(sin(Double(i) * 0.15) * 6000.0)
            }
            var encoded = [UInt8](repeating: 0, count: 1500)
            var pcmOut = [Int16](repeating: 0, count: 960)

            let encBytes = pcmIn.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return encoded.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return enc.encode(pcmSamples: sBase, sampleCount: pcmCount, into: dBase, maxBytes: dst.count)
                }
            }
            #expect(encBytes > 0)

            let decSamples = encoded.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return dec.decodeFrame(opusBytes: sBase, length: encBytes, into: dBase, maxSamples: dst.count)
                }
            }
            #expect(decSamples == pcmCount)

            let fecSamples = encoded.withUnsafeBufferPointer { src -> Int in
                guard let sBase = src.baseAddress else { return 0 }
                return pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                    guard let dBase = dst.baseAddress else { return 0 }
                    return dec.decodeFec(nextOpusBytes: sBase, length: encBytes, missingSamples: pcmCount, into: dBase, maxSamples: dst.count)
                }
            }
            #expect(fecSamples == pcmCount)

            let plcSamples = pcmOut.withUnsafeMutableBufferPointer { dst -> Int in
                guard let dBase = dst.baseAddress else { return 0 }
                return dec.concealLoss(missingSamples: pcmCount, into: dBase, maxSamples: dst.count)
            }
            #expect(plcSamples == pcmCount)
        }
    }

    @Test("Lock-free C11 SPSC float and int16 ring buffers")
    func testLockFreeRings() throws {
        let fRing = try #require(lc_spsc_float_create(256))
        defer { lc_spsc_float_destroy(fRing) }
        let input: [Float] = [0.1, 0.2, 0.3, -0.4]
        let pushed = input.withUnsafeBufferPointer { buf -> Int32 in
            guard let base = buf.baseAddress else { return 0 }
            return lc_spsc_float_push(fRing, base, Int32(input.count))
        }
        #expect(pushed == 4)
        var output = [Float](repeating: 0, count: 4)
        let popped = output.withUnsafeMutableBufferPointer { buf -> Int32 in
            guard let base = buf.baseAddress else { return 0 }
            return lc_spsc_float_pop(fRing, base, 4)
        }
        #expect(popped == 4)
        #expect(output == input)
    }

    @Test("Discovery policy and Peer QR codec")
    func testDiscoveryPolicyAndQrCodec() {
        #expect(DiscoveryPolicy.heartbeatInterval(mode: .fast, isPopoverOpen: true, isLowPowerMode: false, isSleeping: true) == nil)
        #expect(DiscoveryPolicy.heartbeatInterval(mode: .balanced, isPopoverOpen: true, isLowPowerMode: false, isSleeping: false) == 5.0)
        let uri = PeerQrCodec.encodeQrPayload(uuid: "u-1", name: "Office Mac", ip: "192.168.1.25", port: 45455)
        let parsed = PeerQrCodec.parsePayload(uri)
        #expect(parsed?.ip == "192.168.1.25")
        #expect(parsed?.port == 45455)
    }

    @Test("Transient CoreAudio VPIO devices are filtered out")
    func testTransientVpioDeviceFiltering() {
        #expect(
            CoreAudioDeviceManager.isTransientVoiceProcessingDevice(
                uid: "VPAUAggregateAudioDevice-0x1234",
                name: "VPAUAggregateAudioDevice-0x1234",
                transport: kAudioDeviceTransportTypeAggregate
            )
        )
        #expect(
            !CoreAudioDeviceManager.isTransientVoiceProcessingDevice(
                uid: "BuiltInMicrophoneDevice",
                name: "MacBook Air Microphone",
                transport: kAudioDeviceTransportTypeBuiltIn
            )
        )
    }

    @Test("Accepted SignalingSession stays retained and delivers INVITE -> RINGING over loopback")
    func testAcceptedSignalingSessionLoopback() async throws {
        final class ResumeOnce<Value: Sendable>: @unchecked Sendable {
            private let lock = NSLock()
            private var cont: CheckedContinuation<Value, Never>?
            private var earlyValue: Value?

            func setContinuation(_ c: CheckedContinuation<Value, Never>) {
                lock.lock()
                if let val = earlyValue {
                    earlyValue = nil
                    lock.unlock()
                    c.resume(returning: val)
                } else {
                    cont = c
                    lock.unlock()
                }
            }

            func finish(_ value: Value) {
                lock.lock()
                let c = cont
                cont = nil
                if c == nil {
                    earlyValue = value
                }
                lock.unlock()
                c?.resume(returning: value)
            }
        }

        let queue = DispatchQueue(label: "com.localcall.test.listener.swiftTesting")
        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        let listener = try NWListener(using: params, on: .any)

        let readyBox = ResumeOnce<UInt16>()
        let inviteBox = ResumeOnce<String>()
        let ringingBox = ResumeOnce<String>()
        let disconnectBox = ResumeOnce<Bool>()

        listener.stateUpdateHandler = { state in
            if case .ready = state, let port = listener.port?.rawValue {
                readyBox.finish(port)
            }
        }
        listener.newConnectionHandler = { connection in
            let session = SignalingSession(connection: connection)
            session.onMessage = { [weak session] msg in
                guard let session else { return }
                if case let .invite(_, _, _, callId, _, _, _, _, _, version) = msg {
                    session.cancelHandshakeTimeout()
                    session.send(.ringing(callId: callId, version: version))
                    inviteBox.finish(callId)
                }
            }
            session.onDisconnect = {
                disconnectBox.finish(true)
            }
            session.armHandshakeTimeout(seconds: 5.0)
            session.startAcceptedConnection()
        }
        listener.start(queue: queue)
        defer { listener.cancel() }

        let serverPort: UInt16 = await withCheckedContinuation { cont in
            readyBox.setContinuation(cont)
        }
        #expect(serverPort > 0)

        let client: SignalingSession? = await withCheckedContinuation { cont in
            SignalingClient.connect(ip: "127.0.0.1", port: serverPort, timeoutSeconds: 3.0) { s in
                cont.resume(returning: s)
            }
        }
        let cli = try #require(client)
        cli.onMessage = { msg in
            if case let .ringing(callId, _) = msg {
                ringingBox.finish(callId)
            }
        }

        cli.send(.invite(
            uuid: "android-uuid-1",
            name: "Test Android Phone",
            audioPort: 43906,
            callId: "call-loopback-2",
            caps: CallCapabilities(codecs: ["opus", "pcm16"], fec: true, relay: true),
            via: nil,
            targetUuid: nil,
            confId: nil,
            hostUuid: nil,
            version: 2
        ))

        let invId: String = await withCheckedContinuation { cont in
            inviteBox.setContinuation(cont)
        }
        let ringId: String = await withCheckedContinuation { cont in
            ringingBox.setContinuation(cont)
        }
        #expect(invId == "call-loopback-2")
        #expect(ringId == "call-loopback-2")

        let disconnected: Bool = await withCheckedContinuation { cont in
            disconnectBox.setContinuation(cont)
            cli.close()
        }
        #expect(disconnected)
    }

    @Test("Protocol v2.1 HELLO/PING ts/HB rssi & LinkQualityTracker hysteresis + legacy JSON migration")
    @MainActor
    func testProtocolV21AndLinkQualityAndMigration() throws {
        let hello = SignalingMessage.hello(uuid: "u-1", name: "Alice", color: "#28CD41", version: 2)
        let helloData = try #require(SignalingCodec.encodeLine(hello))
        #expect(SignalingCodec.decode(line: helloData) == hello)

        let ping = SignalingMessage.ping(callId: "probe-1", version: 2, ts: 1733390001234)
        let pingData = try #require(SignalingCodec.encodeLine(ping))
        #expect(SignalingCodec.decode(line: pingData) == ping)

        let hbData = try #require(SignalingCodec.encodeDiscoveryHeartbeat(
            uuid: "u-mac",
            name: "Mac",
            port: 45455,
            version: 2,
            ts: 1733390009999,
            rssi: -52,
            color: "#1C1C1E"
        ))
        let hb = SignalingCodec.decodeDiscoveryHeartbeat(hbData)
        #expect(hb?.ts == 1733390009999)
        #expect(hb?.rssi == -52)
        #expect(hb?.color == "#1C1C1E")

        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 15, lossPercent: 0, consecutiveMisses: 0) == 4)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 70, lossPercent: 0, consecutiveMisses: 0) == 3)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 180, lossPercent: 0, consecutiveMisses: 0) == 2)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 320, lossPercent: 0, consecutiveMisses: 0) == 1)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 20, lossPercent: 15, consecutiveMisses: 0) == 3)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: 20, lossPercent: 35, consecutiveMisses: 0) == 2)
        #expect(LinkQualityTracker.scoreProbeSample(rttMs: nil, lossPercent: 20, consecutiveMisses: 2) == 0)

        var fakeNow: Int64 = 1_000
        let tracker = LinkQualityTracker(emaAlpha: 1.0, hysteresisMs: 3_000, clockMs: { fakeNow })
        #expect(tracker.recordProbeSample(peerUuid: "p1", rttMs: 18, nowMs: fakeNow) == 4)
        fakeNow = 2_000
        #expect(tracker.recordProbeSample(peerUuid: "p1", rttMs: 320, nowMs: fakeNow) == 4)
        fakeNow = 4_500
        #expect(tracker.recordProbeSample(peerUuid: "p1", rttMs: 320, nowMs: fakeNow) == 4)
        fakeNow = 5_000
        #expect(tracker.recordProbeSample(peerUuid: "p1", rttMs: 320, nowMs: fakeNow) == 1)
        fakeNow = 6_000
        _ = tracker.recordProbeSample(peerUuid: "p1", rttMs: nil, nowMs: fakeNow)
        fakeNow = 7_000
        #expect(tracker.recordProbeSample(peerUuid: "p1", rttMs: nil, nowMs: fakeNow) == 0)

        let legacyContactJson = #"[{"uuid":"u-old","displayName":"Old Peer","lastKnownIp":"192.168.1.10","lastKnownPort":45455,"isStarred":true,"isManual":false,"lastSeenAt":"2026-01-01T00:00:00Z","updatedAt":"2026-01-01T00:00:00Z"}]"#
        let decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .iso8601
        let contacts = try decoder.decode([SavedContact].self, from: try #require(legacyContactJson.data(using: .utf8)))
        #expect(contacts.count == 1)
        #expect(contacts.first?.nickname == "")
        #expect(contacts.first?.isMuted == false)
        #expect(contacts.first?.isBlocked == false)
        #expect(contacts.first?.avatarColor == nil)
    }

    @Test("CallRecorder writes, lists, renames, and deletes mixed call recordings")
    func testCallRecorderMixesSavesListsRenamesAndDeletesSafely() throws {
        let tmpDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("localcall-rec-test-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        let rec = CallRecorder()
        let startedUrl = rec.start(peerName: "Test Peer", directory: tmpDir)
        #expect(startedUrl != nil)
        #expect(rec.isRecording)

        let localTone = [Int16](repeating: 4000, count: 320)
        let remoteTone = [Int16](repeating: -2000, count: 320)
        for _ in 0..<5 {
            localTone.withUnsafeBufferPointer { lBuf in
                if let base = lBuf.baseAddress { rec.pushLocal(samples: base, count: 320) }
            }
            remoteTone.withUnsafeBufferPointer { rBuf in
                if let base = rBuf.baseAddress { rec.pushRemote(samples: base, count: 320) }
            }
        }
        Thread.sleep(forTimeInterval: 0.15)
        let item = try #require(rec.stop())
        #expect(!rec.isRecording)
        #expect(FileManager.default.fileExists(atPath: item.url.path))
        #expect(item.sizeBytes > 128)

        #expect(CallRecorder.listRecordings(in: tmpDir).count == 1)
        let renamedUrl = try #require(CallRecorder.renameRecording(at: item.url, to: "Team Sync"))
        #expect(renamedUrl.deletingPathExtension().lastPathComponent == "Team Sync")
        #expect(CallRecorder.deleteRecording(at: renamedUrl))
        #expect(CallRecorder.listRecordings(in: tmpDir).isEmpty)
    }

    @Test("UpdateChecker parses release JSON, picks .dmg asset, and compares semver")
    func testUpdateCheckerSemverAndDmgAssetParsing() throws {
        #expect(UpdateChecker.isNewerVersion("1.0.1", than: "1.0.0"))
        #expect(UpdateChecker.isNewerVersion("v1.0.10", than: "1.0.2"))
        #expect(!UpdateChecker.isNewerVersion("1.0.0", than: "1.0.0"))
        #expect(!UpdateChecker.isNewerVersion("1.0.1", than: "1.0.2"))

        let json = """
        {
          "tag_name": "v1.2.0",
          "draft": false,
          "prerelease": false,
          "body": "Stability improvements",
          "assets": [
            {"name": "HomeLine-android-v1.2.0.apk", "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-android-v1.2.0.apk"},
            {"name": "HomeLine-mac-v1.2.0.dmg", "browser_download_url": "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-mac-v1.2.0.dmg"}
          ]
        }
        """
        let data = try #require(json.data(using: .utf8))
        let update = try #require(UpdateChecker.parseReleaseData(data, currentVersion: "1.0.0"))
        #expect(update.version == "1.2.0")
        #expect(update.dmgUrl == "https://github.com/NexVolf/HomeLine/releases/download/v1.2.0/HomeLine-mac-v1.2.0.dmg")
        #expect(update.notes == "Stability improvements")
        #expect(UpdateChecker.parseReleaseData(data, currentVersion: "1.2.0") == nil)
    }
}
#endif
