// Shramko Goggles Link for iPhone — the app side of the phone-stream pairing (issue #14).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later). The design document
// (docs/design/phone-stream.md, "Pairing") has the app show a pairing code that the user types on
// the computer, and the computer's address is what the phone connects to on the local network. This
// screen writes both into the App Group (PhoneStreamSettings.set) so the broadcast upload
// extension — which runs in its own process and has no access to the app's memory — can read them,
// and it carries the system broadcast button (RPSystemBroadcastPickerView) that starts the
// extension. The two values live in ios/Sources/Shared/PhoneStreamSettings.swift, compiled into
// both targets, so the App Group id and the keys have a single source of truth.

import ReplayKit
import SwiftUI

struct PhoneStreamSettingsView: View {
    // The broadcast upload extension's bundle identifier (ios/project.yml: bundleIdPrefix + target
    // name). With preferredExtension set, the system broadcast button starts this extension.
    private let extensionBundleID = "org.shramko.goggleslink.PhoneStreamBroadcastUpload"

    @State private var pairingCode: UInt32 = PhoneStreamSettingsView.newCode()
    @State private var host: String = ""
    @State private var status: String?
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationView {
            Form {
                Section {
                    // The code the user types on the computer (recv_test.py --code N). Shown large so
                    // it can be read across the room and typed on the keyboard.
                    Text(verbatim: "\(pairingCode)")
                        .font(.system(size: 40, weight: .semibold, design: .monospaced))
                        .frame(maxWidth: .infinity, alignment: .center)
                        .padding(.vertical, 8)
                    Button("New code") {
                        pairingCode = PhoneStreamSettingsView.newCode()
                        status = nil
                    }
                } header: {
                    Text("Pairing code")
                } footer: {
                    Text(verbatim: "Type this code on the computer: python tools/recv_test.py --code \(pairingCode)")
                }

                Section {
                    TextField("192.168.1.50", text: $host)
                        .keyboardType(.numbersAndPunctuation)
                        .textInputAutocapitalization(.never)
                } header: {
                    Text("Computer address")
                } footer: {
                    Text("The computer listens on port 42421 on your local network.")
                }

                Section {
                    Button("Save") {
                        PhoneStreamSettings.set(pairingCode: pairingCode, host: host)
                        status = "Saved. Tap the broadcast button below to start the stream."
                    }
                    // The system broadcast button. Tapping it starts the phone-stream broadcast
                    // upload extension, which reads the two values from the App Group.
                    BroadcastPickerButton(extensionBundleID: extensionBundleID)
                        .frame(height: 44)
                } footer: {
                    Text(verbatim: status ?? "Save the code and the address first, then tap the broadcast button.")
                }
            }
            .navigationTitle("Stream to computer")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
        .onAppear {
            // Show what is already set, so the screen is not blank on a second visit.
            if let saved = PhoneStreamSettings.pairingCode {
                pairingCode = saved
            }
            host = PhoneStreamSettings.host ?? ""
        }
    }

    // A pairing code up to six digits (docs/design/phone-stream.md, "Pairing"), never zero, so the
    // extension's "is a code set?" check (code > 0) passes.
    private static func newCode() -> UInt32 {
        UInt32(Int.random(in: 1...999_999))
    }
}

// The system broadcast button. RPSystemBroadcastPickerView is a UIView, so it is hosted here; with
// preferredExtension set it starts the phone-stream broadcast upload extension directly.
struct BroadcastPickerButton: UIViewRepresentable {
    let extensionBundleID: String

    func makeUIView(context: Context) -> RPSystemBroadcastPickerView {
        let picker = RPSystemBroadcastPickerView(frame: .zero)
        picker.preferredExtension = extensionBundleID
        picker.translatesAutoresizingMaskIntoConstraints = false
        return picker
    }

    func updateUIView(_ uiView: RPSystemBroadcastPickerView, context: Context) {}
}