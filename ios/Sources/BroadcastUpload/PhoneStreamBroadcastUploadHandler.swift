// Shramko Goggles Link for iPhone — the broadcast upload extension (issue #14).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later). The system broadcast picker starts
// this extension; it captures the screen with ReplayKit, encodes it to H.264 with VideoToolbox
// and sends it over the local network in the phone-stream protocol v1 (docs/design/phone-stream.md,
// PhoneStreamProtocol.swift) to the computer that runs the test receiver (tools/recv_test.py).
//
// The encoder gives the stream the shape the goggles' decoder takes (docs/design/phone-stream.md,
// "The pictures", and the main project's docs/ARCHITECTURE.md): every access unit starts with an
// access unit delimiter, every keyframe carries its SPS and PPS, and there are no B-frames (the
// encoder is told not to reorder). The keyframe flag on the wire is read from the picture's own
// NAL types, so it can not disagree with the stream.
//
// The pairing code and the computer's address come from the app through an App Group
// (PhoneStreamSettings.swift); the app-side screen that writes them arrives with the streaming UI.
// Until then the extension reads whatever is there and, when a value is missing, finishes with a
// clear message the system shows in the broadcast UI.
//
// A note on the API: the iOS 27 SDK marks all of ReplayKit deprecated ("No longer supported",
// no replacement named). The issue and the design document pin RPBroadcastSampleHandler, and the
// deployment target here is iOS 15.0, so the extension is written against it; a move to
// ScreenCaptureKit is a follow-up decision for the maintainer, not part of this task.

import CoreMedia
import CoreVideo
import Foundation
import ReplayKit
import VideoToolbox

@objc(PhoneStreamBroadcastUploadHandler)
final class PhoneStreamBroadcastUploadHandler: RPBroadcastSampleHandler {
    // The nominal frame rate the HELLO announces. The system picker does not hand the extension
    // the screen's frame rate, and the receiver only records the number (it does not check it);
    // 30 is the shape the design document describes. The real timing rides on the timestamps.
    private static let nominalFps: UInt16 = 30

    // The average bitrate the sender asks VideoToolbox for. The design document does not fix one;
    // 8 Mbps is a comfortable ceiling for 1080p screen content on a local network.
    private static let averageBitRate = 8_000_000

    // A keyframe at least every two seconds, so a receiver that joins late still gets a picture.
    private static let keyFrameInterval = 60

    // Every access unit starts with an access unit delimiter (NAL unit type 9). VideoToolbox does
    // not emit one, so the sender prepends it: 00 00 00 01 followed by the AUD NAL header byte
    // (nal_ref_idc 3, nal_unit_type 9 = 0x69).
    private static let audStartCode: [UInt8] = [0x00, 0x00, 0x00, 0x01, 0x69]

    private var sender: PhoneStreamSender?
    private var encoder: VTCompressionSession?
    private var sendQueue: DispatchQueue?
    private var streamStarted = false
    private var finished = false

    // VideoToolbox calls the output callback on its own thread; the sends are serialised on this
    // queue so the access units reach the computer in the order the encoder produced them.
    private func serialSendQueue() -> DispatchQueue {
        let queue = sendQueue ?? DispatchQueue(label: "org.shramko.goggleslink.phone-stream.send")
        sendQueue = queue
        return queue
    }

    override func broadcastStarted(withSetupInfo setupInfo: [String : NSObject]?) {
        // The pairing code and the host must be present before the first picture; without them the
        // run ends with a message the user can act on, and nothing is sent.
        guard PhoneStreamSettings.pairingCode != nil else {
            fail("The app has not set a pairing code yet. Open the app, start the broadcast and type "
                 + "the code it shows on the computer.")
            return
        }
        guard PhoneStreamSettings.host != nil else {
            fail("The app has not set the computer's address yet. Open the app and enter the address "
                 + "the computer listens on (python tools/recv_test.py prints it).")
            return
        }
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        // Protocol v1 carries pictures only; the audio buffers are ignored.
        guard sampleBufferType == .video else { return }
        guard !finished else { return }
        guard let pixelBuffer = CMSampleBufferGetImageBuffer(sampleBuffer) else {
            fail("The screen sample carried no image buffer.")
            return
        }

        if !streamStarted {
            do {
                try startStream(with: pixelBuffer)
            } catch let error as PhoneStreamError {
                fail(error.errorDescription ?? "The stream could not start.")
                return
            } catch {
                fail("The stream could not start: \(error.localizedDescription)")
                return
            }
        }

        encode(pixelBuffer, presentationTimeStamp: CMSampleBufferGetPresentationTimeStamp(sampleBuffer))
    }

    override func broadcastPaused() {
    }

    override func broadcastResumed() {
    }

    override func broadcastFinished() {
        finishUp()
    }

    // MARK: - stream start

    // The first picture fixes the shape of the stream: the encoder is created for the screen's
    // real size, the HELLO announces it, and the connection is paired before any picture goes out.
    private func startStream(with pixelBuffer: CVPixelBuffer) throws {
        let width = UInt16(CVPixelBufferGetWidth(pixelBuffer))
        let height = UInt16(CVPixelBufferGetHeight(pixelBuffer))
        guard let code = PhoneStreamSettings.pairingCode, let host = PhoneStreamSettings.host else {
            throw PhoneStreamError.noHost
        }

        let sender = PhoneStreamSender(host: host)
        try sender.pair(code: code, width: width, height: height, fps: PhoneStreamBroadcastUploadHandler.nominalFps)
        self.sender = sender

        let encoder = try makeEncoder(width: Int(width), height: Int(height))
        self.encoder = encoder
        streamStarted = true
    }

    private func makeEncoder(width: Int, height: Int) throws -> VTCompressionSession {
        var created: VTCompressionSession?
        let status = VTCompressionSessionCreate(
            allocator: nil,
            width: Int32(width),
            height: Int32(height),
            codecType: kCMVideoCodecType_H264,
            encoderSpecification: nil,
            imageBufferAttributes: nil,
            compressedDataAllocator: nil,
            outputCallback: phoneStreamOutputCallback,
            refcon: Unmanaged.passUnretained(self).toOpaque(),
            compressionSessionOut: &created)
        guard status == noErr, let session = created else {
            throw PhoneStreamError.connectFailed("VideoToolbox could not create an H.264 encoder (status \(status)).")
        }

        // The encoder requirements (docs/design/phone-stream.md, "The pictures"): real-time screen
        // content, and no B-frames — reordering off is what keeps the stream free of them.
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_RealTime, value: kCFBooleanTrue)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AllowFrameReordering, value: kCFBooleanFalse)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_ExpectedFrameRate,
                             value: Int(PhoneStreamBroadcastUploadHandler.nominalFps) as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_MaxKeyFrameInterval,
                             value: PhoneStreamBroadcastUploadHandler.keyFrameInterval as CFNumber)
        VTSessionSetProperty(session, key: kVTCompressionPropertyKey_AverageBitRate,
                             value: PhoneStreamBroadcastUploadHandler.averageBitRate as CFNumber)
        VTCompressionSessionPrepareToEncodeFrames(session)
        return session
    }

    private func encode(_ pixelBuffer: CVPixelBuffer, presentationTimeStamp pts: CMTime) {
        guard let encoder else { return }
        VTCompressionSessionEncodeFrame(encoder,
                                        imageBuffer: pixelBuffer,
                                        presentationTimeStamp: pts,
                                        duration: .invalid,
                                        frameProperties: nil,
                                        sourceFrameRefcon: nil,
                                        infoFlagsOut: nil)
    }

    // MARK: - the encoded picture

    // Called from the VideoToolbox thread for each encoded access unit. The bytes are turned into
    // the Annex-B shape the goggles' decoder takes, given the access unit delimiter and the
    // keyframe's parameter sets, and sent as one VIDEO message.
    fileprivate func handleEncodedSample(_ sampleBuffer: CMSampleBuffer) {
        guard CMSampleBufferDataIsReady(sampleBuffer),
              let dataBuffer = CMSampleBufferGetDataBuffer(sampleBuffer) else {
            return
        }
        let length = CMBlockBufferGetDataLength(dataBuffer)
        var bytes = [UInt8](repeating: 0, count: length)
        guard CMBlockBufferCopyDataBytes(dataBuffer, atOffset: 0, dataLength: length,
                                         destination: &bytes) == kCMBlockBufferNoErr else {
            return
        }

        var accessUnit = PhoneStreamBroadcastUploadHandler.toAnnexB(bytes)
        accessUnit = PhoneStreamBroadcastUploadHandler.withParameterSetsIfNeeded(accessUnit, from: sampleBuffer)
        accessUnit = PhoneStreamBroadcastUploadHandler.audStartCode + accessUnit

        let data = Data(accessUnit)
        let queue = serialSendQueue()
        queue.async { [weak self] in
            guard let self else { return }
            do {
                try self.sender?.send(accessUnit: data)
            } catch {
                self.fail("The connection to the computer broke: \(error.localizedDescription)")
            }
        }
    }

    // VideoToolbox hands the encoded picture over as NAL units with a 4-byte length prefix (the
    // AVCC shape) on some platforms and as Annex-B start codes on others. The decoder takes Annex-B,
    // so a length prefix becomes 00 00 00 01; data that already starts with a start code is passed
    // through untouched. The host test pins the wire shape with synthetic access units either way.
    private static func toAnnexB(_ data: [UInt8]) -> [UInt8] {
        if data.count >= 3, data[0] == 0x00, data[1] == 0x00, data[2] == 0x01 {
            return data
        }
        var out: [UInt8] = []
        var index = 0
        while index + 4 <= data.count {
            let nalLength = (UInt32(data[index]) << 24) | (UInt32(data[index + 1]) << 16)
                | (UInt32(data[index + 2]) << 8) | UInt32(data[index + 3])
            index += 4
            guard nalLength > 0, index + Int(nalLength) <= data.count else { break }
            out.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
            out.append(contentsOf: data[index..<(index + Int(nalLength))])
            index += Int(nalLength)
        }
        return out
    }

    // Every keyframe must carry its SPS and PPS. VideoToolbox reports them with the keyframe's
    // format description; when the encoded bytes do not already carry them in-band, the sender
    // prepends them so the keyframe is self-contained for the decoder.
    private static func withParameterSetsIfNeeded(_ accessUnit: [UInt8], from sampleBuffer: CMSampleBuffer) -> [UInt8] {
        guard !containsNalType(accessUnit, 7) else { return accessUnit }
        guard let format = CMSampleBufferGetFormatDescription(sampleBuffer) else { return accessUnit }
        var prefix: [UInt8] = []
        for parameterSet in h264ParameterSets(from: format) {
            prefix.append(contentsOf: [0x00, 0x00, 0x00, 0x01])
            prefix.append(contentsOf: parameterSet)
        }
        return prefix + accessUnit
    }

    private static func containsNalType(_ accessUnit: [UInt8], _ type: UInt8) -> Bool {
        PhoneStream.nalTypes(Data(accessUnit)).contains(type)
    }

    private static func h264ParameterSets(from format: CMFormatDescription) -> [Data] {
        var count = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            format, parameterSetIndex: 0,
            parameterSetPointerOut: nil, parameterSetSizeOut: nil,
            parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil) == noErr else {
            return []
        }
        var sets: [Data] = []
        sets.reserveCapacity(count)
        for index in 0..<count {
            var pointer: UnsafePointer<UInt8>?
            var size = 0
            if CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                format, parameterSetIndex: index,
                parameterSetPointerOut: &pointer, parameterSetSizeOut: &size,
                parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr,
               let pointer {
                sets.append(Data(bytes: pointer, count: size))
            }
        }
        return sets
    }

    // MARK: - teardown

    // The broadcast ended on its own: flush the frames still in flight so the last pictures reach
    // the computer, then let the encoder and the connection go.
    private func finishUp() {
        guard !finished else { return }
        finished = true
        if let encoder {
            VTCompressionSessionCompleteFrames(encoder, untilPresentationTimeStamp: .invalid)
            VTCompressionSessionInvalidate(encoder)
            self.encoder = nil
        }
        sender?.finish()
        sender = nil
    }

    // The run can not continue (a missing setting, a refused pairing, a broken connection): stop
    // without flushing — the connection is gone — and tell the system why, so the broadcast UI
    // shows the user a message they can act on.
    private func fail(_ message: String) {
        guard !finished else { return }
        finished = true
        if let encoder {
            VTCompressionSessionInvalidate(encoder)
            self.encoder = nil
        }
        sender?.finish()
        sender = nil
        let error = NSError(domain: "PhoneStreamBroadcastUpload", code: 1,
                            userInfo: [NSLocalizedDescriptionKey: message])
        finishBroadcastWithError(error)
    }
}

// The VideoToolbox output callback: a C function pointer, so it is a global closure that recovers
// the handler from the refcon the session was created with.
private let phoneStreamOutputCallback: VTCompressionOutputCallback = { refcon, _, status, _, sampleBuffer in
    guard status == noErr, let sampleBuffer, let refcon else { return }
    let handler = Unmanaged<PhoneStreamBroadcastUploadHandler>.fromOpaque(refcon).takeUnretainedValue()
    handler.handleEncodedSample(sampleBuffer)
}