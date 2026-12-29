# Shramko Goggles Link for Android — the app shell

This is the Android app shell from issue #7 (stage M2 of the route in
[`docs/plan.md`](../docs/plan.md)). It shows the shared UI from [`ui/`](../ui)
in a full-screen WebView, and it hosts the AOA live view from issue #19 step 3:
a receiver that shows the goggles' picture on the phone over a USB accessory
connection and records it losslessly.

> **Prototype: does not stream yet.** The banner lives in `ui/` and stays until
> the stream is wired into the page itself; the AOA live view streams into its
> own activity ([`AoaLiveActivity`](app/src/main/java/com/shramko/goggleslink/mobile/AoaLiveActivity.kt)).

## What it does

- Serves the shared `ui/` folder from the app's assets through
  `androidx.webkit.WebViewAssetLoader`, on the reserved
  `appassets.androidplatform.net` domain, so the page's `fetch()` of the i18n and
  `ecosystem.json` files works exactly as it does in a browser.
- Opens external links (the ones a person presses) in the phone's browser through
  an `ACTION_VIEW` intent — they never open inside the app.
- Has **no** `INTERNET` permission: the UI is offline from the assets, and the
  browser handles the outside links.
- Runs the AOA live view (below): USB accessory discovery, the permission
  dialog, a hardware H.264 preview and a lossless MP4 record-copy, all through
  the [`aoa-recv`](aoa-recv) module.

## The AOA live view (#19 step 3)

`AoaLiveActivity` is the piece the `aoa-recv` facade (`AoaLiveView`) is built to
be driven by: it owns the SurfaceView, the USB permission dialog and the record
button. It opens two ways:

- **Plug the goggles in.** The system launches the activity through the
  `USB_ACCESSORY_ATTACHED` intent filter (the accessory filter matches the
  manufacturer broadly, `res/xml/accessory_filter.xml`; the runtime identity
  check in `AoaLiveView.isGoggles` still applies before anything opens).
- **Open the app with the goggles already connected.** The shell checks the bus
  at startup and opens the live view on top of the UI.

After the permission dialog the picture appears in the SurfaceView; the **Record**
button starts a lossless MP4 record-copy (MediaMuxer stream copy) into the app's
own files directory. The protocol facts and the prior art are in
[`docs/research/goggles3-aoa-liveview-protocol.md`](../docs/research/goggles3-aoa-liveview-protocol.md).

The app floor is **API 33** because the `aoa-recv` module sets its floor there
for the USB accessory APIs it uses.

## What it does not do (yet)

- No screen capture, no encoder (#9).
- No OSD, no telemetry, no bitrate control in the live view — the record-copy is
  a stream copy by default (the plan's BitrateController decision,
  `work/_40_mobile19_phone_side_plan.md`).
- No signing keys, no binaries from other projects, nothing written to the
  goggles.

The `ui/` folder is the single source of truth for the interface: it is copied
into the build output at build time (the `copyUiAssets` Gradle task in
`app/build.gradle.kts`) and is **not** duplicated in git.

## Building it locally

There is no Gradle wrapper jar committed (issue #7 forbids committed binaries),
so the build uses a matching Gradle you provide. The versions are pinned in
`build.gradle.kts`: Android Gradle Plugin **8.5.2**, Kotlin **1.9.24**, which
need Gradle **8.7+** and JDK **17**.

1. Point the build at your Android SDK (API 34) — either set `ANDROID_HOME`, or
   create `android/local.properties` (git-ignored) with:

   ```
   sdk.dir=/path/to/your/android-sdk
   ```

2. From this `android/` folder, run (with Gradle 8.7+ on your path, or via its
   full path):

   ```
   gradle :app:assembleDebug
   ```

   The debug APK lands in `app/build/outputs/apk/debug/app-debug.apk`.

   The receiver's pure-Kotlin core has JVM unit tests (no device needed):

   ```
   gradle :aoa-recv:test
   ```

## Installing it on a phone

With [ADB](https://developer.android.com/tools/adb) and USB debugging on:

```
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then open **Shramko Goggles Link for Android** from the launcher. You should see
the six screens of the prototype (Connect, Stream, Projects, Build, Help, About)
with the "Prototype: does not stream yet" banner.

## The CI workflow (deferred)

Issue #7 also asks for `.github/workflows/android.yml` that builds the debug APK
in CI. That file is **not** in this PR on purpose: this repository's pull-request
rule keeps `.github/` changes in a separate PR, and pushing a workflow file needs
the GitHub `workflow` token scope, which the contributor token does not have yet
(one `gh auth refresh -s workflow`). The workflow follows as its own PR; the
shell above is what it would build.