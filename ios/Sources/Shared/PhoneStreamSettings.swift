// Shramko Goggles Link for iPhone — where the broadcast extension gets the pairing code and
// the computer's address (issue #14).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later). The app shows a pairing code and
// the user types the same code on the computer (docs/design/phone-stream.md, "Pairing"); the
// computer's address is what the phone connects to on the local network. Both travel from the
// app to the broadcast extension through an App Group, because an extension runs in its own
// process and has no access to the app's memory. This file lives in ios/Sources/Shared and is
// compiled into both targets (the app writes the values from PhoneStreamSettingsView.swift, the
// extension reads them), so the App Group id and the two keys have a single source of truth.
// When a value is missing the extension finishes with a clear message the system shows in the
// broadcast UI.

import Foundation

enum PhoneStreamSettings {
    // The App Group both targets are entitled to (ios/Entitlements/PhoneStreamBroadcastUpload.entitlements).
    static let appGroupId = "group.org.shramko.goggleslink.phone-stream"

    static let pairingCodeKey = "phoneStream.pairingCode"
    static let hostKey = "phoneStream.host"

    private static var sharedDefaults: UserDefaults? {
        UserDefaults(suiteName: appGroupId)
    }

    // The pairing code the app shows and the user types on the computer, or nil when the app
    // has not set one yet.
    static var pairingCode: UInt32? {
        guard let value = sharedDefaults?.object(forKey: pairingCodeKey) as? NSNumber else { return nil }
        let code = value.uint32Value
        return code > 0 ? code : nil
    }

    // The computer's address on the local network (docs/design/phone-stream.md: the computer
    // listens on port 42421 and never on a public address), or nil when not set yet.
    static var host: String? {
        sharedDefaults?.string(forKey: hostKey)?.trimmingCharacters(in: .whitespaces)
            .nilIfEmpty
    }

    // The app-side screen writes the two values (PhoneStreamSettingsView.swift); the extension
    // reads them in broadcastStarted. Both targets compile this one file (ios/Sources/Shared), so
    // the App Group id and the two keys can not drift apart. A nil clears the value, which makes
    // the extension finish with its "not set yet" message rather than send a half-configured run.
    static func set(pairingCode: UInt32?, host: String?) {
        let defaults = sharedDefaults
        if let pairingCode {
            defaults?.set(NSNumber(value: pairingCode), forKey: pairingCodeKey)
        } else {
            defaults?.removeObject(forKey: pairingCodeKey)
        }
        if let host, !host.trimmingCharacters(in: .whitespaces).isEmpty {
            defaults?.set(host.trimmingCharacters(in: .whitespaces), forKey: hostKey)
        } else {
            defaults?.removeObject(forKey: hostKey)
        }
    }
}

private extension String {
    var nilIfEmpty: String? {
        isEmpty ? nil : self
    }
}