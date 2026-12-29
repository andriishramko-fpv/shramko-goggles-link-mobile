// Shramko Goggles Link for iPhone — the TCP side of the phone-stream protocol v1 (issue #14).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later). The sender connects to the computer
// that runs the test receiver (tools/recv_test.py), sends the HELLO with the pairing code, waits
// for the ACK, and then sends one VIDEO message per access unit. The wire format is
// PhoneStreamProtocol.swift; the handshake is docs/design/phone-stream.md. The connection is
// synchronous on purpose: the broadcast extension processes one sample buffer at a time on its
// own queue, and a blocked queue simply delays the next picture — it never mixes two streams.

import Foundation
import Network

enum PhoneStreamError: Error, LocalizedError {
    case noPairingCode
    case noHost
    case connectTimeout
    case connectFailed(String)
    case rejected
    case unexpectedHandshake
    case sendFailed(String)

    var errorDescription: String? {
        switch self {
        case .noPairingCode:
            return "The app has not set a pairing code yet. Open the app, start the broadcast and type "
                + "the code it shows on the computer."
        case .noHost:
            return "The app has not set the computer's address yet. Open the app and enter the address "
                + "the computer listens on."
        case .connectTimeout:
            return "The computer did not answer. Check that the computer runs the receiver "
                + "(python tools/recv_test.py) and that both devices are on the same local network."
        case .connectFailed(let reason):
            return "Could not reach the computer: \(reason)"
        case .rejected:
            return "The pairing code does not match the one on the computer. The computer answered "
                + "REJECT and closed; nothing was sent."
        case .unexpectedHandshake:
            return "The computer did not answer the HELLO with an ACK."
        case .sendFailed(let reason):
            return "The connection to the computer broke: \(reason)"
        }
    }
}

final class PhoneStreamSender {
    private let connection: NWConnection
    private let host: String
    private var paired = false

    init(host: String, port: UInt16 = PhoneStream.port) {
        self.host = host
        connection = NWConnection(host: NWEndpoint.Host(host), port: NWEndpoint.Port(rawValue: port)!,
                                  using: .tcp)
    }

    // Connect, send the HELLO with the pairing code and wait for the ACK. A REJECT is an error:
    // the code did not match, the stream may not start and nothing is written on the computer.
    func pair(code: UInt32, width: UInt16, height: UInt16, fps: UInt16,
              timeout: TimeInterval = 10) throws {
        let connected = DispatchSemaphore(value: 0)
        var connectError: Error?
        connection.stateUpdateHandler = { state in
            switch state {
            case .ready:
                connected.signal()
            case .failed(let error):
                connectError = error
                connected.signal()
            default:
                break
            }
        }
        connection.start(queue: .global(qos: .userInitiated))
        if connected.wait(timeout: .now() + timeout) == .timedOut {
            connection.cancel()
            throw PhoneStreamError.connectTimeout
        }
        if let connectError {
            connection.cancel()
            throw PhoneStreamError.connectFailed(connectError.localizedDescription)
        }

        try send(PhoneStream.hello(code: code, width: width, height: height, fps: fps))
        let answer = try receiveHeader(timeout: timeout)
        guard answer.type == PhoneStream.ackType else {
            connection.cancel()
            throw answer.type == PhoneStream.rejectType ? .rejected : .unexpectedHandshake
        }
        paired = true
    }

    // One VIDEO message per access unit. The keyframe flag comes from the picture itself
    // (PhoneStream.isKeyframe), so it can not disagree with the stream.
    func send(accessUnit: Data) throws {
        guard paired else { throw PhoneStreamError.unexpectedHandshake }
        try send(PhoneStream.video(accessUnit: accessUnit, keyframe: PhoneStream.isKeyframe(accessUnit)))
    }

    func finish() {
        connection.cancel()
    }

    private func send(_ data: Data) throws {
        let sent = DispatchSemaphore(value: 0)
        var sendError: Error?
        connection.send(content: data, completion: .contentProcessed { error in
            sendError = error
            sent.signal()
        })
        if sent.wait(timeout: .now() + 10) == .timedOut {
            throw PhoneStreamError.sendFailed("the send timed out")
        }
        if let sendError {
            throw PhoneStreamError.sendFailed(sendError.localizedDescription)
        }
    }

    // The receiver's answer is the 8-byte header only (ACK or REJECT carry no payload).
    private func receiveHeader(timeout: TimeInterval) throws -> (type: UInt8, flags: UInt8) {
        let received = DispatchSemaphore(value: 0)
        var headerData: Data?
        connection.receive(minimumIncompleteLength: 8, maximumLength: 8) { data, _, _, error in
            headerData = data
            received.signal()
            _ = error
        }
        if received.wait(timeout: .now() + timeout) == .timedOut {
            throw PhoneStreamError.connectTimeout
        }
        guard var bytes = headerData, bytes.count == 8 else {
            throw PhoneStreamError.unexpectedHandshake
        }
        guard bytes[0] == 0x47, bytes[1] == 0x50 else {
            throw PhoneStreamError.unexpectedHandshake
        }
        return (bytes[2], bytes[3])
    }
}