// Shramko Goggles Link for iPhone — the app shell (issue #8).
//
// Part of Shramko Goggles Link Mobile (AGPL-3.0-or-later), the sibling of
// Shramko Goggles Link. This is the first iPhone shell: it shows the shared
// ui/ prototype in a WKWebView. It does nothing with the screen yet — finding
// the goggles, screen capture and streaming arrive in later tasks (#9, #14)
// through a small native bridge. The page itself never talks to a device.
//
// The "Stream" button (issue #14) opens the native phone-stream screen, where
// the pairing code and the computer's address are set and the system broadcast
// button starts the broadcast upload extension. It is native on purpose: the
// web page never talks to a device, and the extension runs in its own process.

import SwiftUI

@main
struct ShramkoGogglesLinkiPhoneApp: App {
    @State private var showingStreamSettings = false

    var body: some Scene {
        WindowGroup {
            ZStack(alignment: .topTrailing) {
                PrototypeWebView()
                    .ignoresSafeArea()
                Button {
                    showingStreamSettings = true
                } label: {
                    Text("Stream")
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(.white)
                        .padding(.horizontal, 14)
                        .padding(.vertical, 8)
                        .background(Color.black.opacity(0.55))
                        .clipShape(Capsule())
                        .padding(.top, 8)
                        .padding(.trailing, 16)
                }
            }
            .sheet(isPresented: $showingStreamSettings) {
                PhoneStreamSettingsView()
            }
        }
    }
}