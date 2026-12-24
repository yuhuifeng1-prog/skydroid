# Third-party notices

The root MIT license covers Skyphone's own code. Third-party code, artwork,
marks and other materials retain their respective terms. These notices cover
selected components across platforms. A given build may use only a subset.

## Media

- Opus.txt contains the libopus notice from audiopus_sys 0.2.2. See also
  audiopus_sys.txt and opus-rs.txt for the bindings and opus 0.3.1.
  System installations may supply a different libopus version.
- OpenH264.txt covers Cisco source at commit
  [1bca623](https://github.com/cisco/openh264/tree/1bca62311e447fd9c39fc93de2c4b96cd5ce971c)
  built by openh264-sys2 0.9.10 for desktop and CLI builds with the ios feature.
  Review [Cisco's FAQ](https://www.openh264.org/faq.html) before distributing
  H.264 builds. Cisco's binary distribution terms concern Cisco's binaries.
- [scrcpy-server v5.1](https://github.com/Genymobile/scrcpy/blob/v5.1/LICENSE)
  is obtained separately at runtime under Apache-2.0.
  Copyright (C) 2018 Genymobile. Copyright (C) 2018-2026 Romain Vimont.

## Desktop

Desktop-UI.txt collects production dependency notices from app/package-lock.json.
See also Lucide.txt, Feather.txt and shadcn-ui.txt for icons and UI components.

The following unmodified packages in the desktop dependency graph are licensed
under MPL-2.0 (see MPL-2.0.txt). Corresponding source archives are available here,
including dependencies used during compilation:

- [option-ext 0.2.0](https://crates.io/api/v1/crates/option-ext/0.2.0/download)
- [cssparser 0.38.0](https://crates.io/api/v1/crates/cssparser/0.38.0/download)
- [cssparser-macros 0.7.1](https://crates.io/api/v1/crates/cssparser-macros/0.7.1/download)
- [dtoa-short 0.3.5](https://crates.io/api/v1/crates/dtoa-short/0.3.5/download)
- [selectors 0.41.0](https://crates.io/api/v1/crates/selectors/0.41.0/download)

## Android overlay

Apache-2.0.txt applies to the Gradle wrapper scripts and wrapper JAR, AndroidX
Core and Browser, Kotlin coroutines, OkHttp, Nimbus JOSE + JWT (including
Gson and stephenc JCIP annotations) and the Stream WebRTC Android package.
WebRTC.txt contains the upstream WebRTC license for the Android media stack.
The Rust webrtc crate used by the CLI and desktop is a separate implementation.

## Additional distribution notices

Rust.txt indexes the 463 distinct external crate versions in the normal
dependency trees for the two Cargo lockfiles across the release platforms.
The index retains upstream license expressions, including the historical
slash syntax. It includes optional platform dependencies and some compile-time
tools. The same notices ship across platforms for ease of redistribution.

The macOS arm64 builds reviewed here link libopus 1.6.1 statically. See
Opus-1.6.1.txt for that version and Opus.txt for the bundled fallback source.
Magic-UI.txt preserves the [Magic UI license](https://github.com/magicuidesign/magicui/blob/1b6ac353c02eaff318a263b5a1a8dedd2f2c4b40/LICENSE.md)
for the shimmer and border effects referenced in the desktop stylesheet.

### Stream WebRTC Android 1.3.10

Copyright 2023 Stream.IO, Inc. All Rights Reserved.

See Apache-2.0.txt for Stream's package and patches from
[sora-android-sdk](https://github.com/shiguredo/sora-android-sdk) and
[shiguredo-webrtc-build](https://github.com/shiguredo-webrtc-build/webrtc-build).
See WebRTC.txt for WebRTC and changes from
[webrtc-sdk/webrtc](https://github.com/webrtc-sdk/webrtc).
These credits follow the [Android package](https://github.com/GetStream/webrtc-android/tree/1.3.10)
and [Stream's native fork](https://github.com/GetStream/webrtc/tree/m125.4).

Android-WebRTC.txt includes WebRTC's PATENTS file, codec and library notices,
and Android toolchain notices. It covers the license paths listed by the
[m125.4 generator](https://github.com/GetStream/webrtc/blob/m125.4/tools_webrtc/libs/generate_licenses.py)
using its [pinned dependencies](https://github.com/GetStream/webrtc/blob/m125.4/DEPS).
This conservative collection includes build tools and optional components.
The AAR does not supply a per-ABI dependency manifest.

### Native dependencies

OpenH264-codec.txt retains additional file-level notices from Cisco's codec
tree, including architecture-specific code. The [Rust wrapper](https://github.com/ralfbiedert/openh264-rs/tree/8c6f1ccd38525d00afe9321c0c5cd90576f14cba)
credits Ralf Biedert under BSD-2-Clause. The [Cisco FAQ](https://www.openh264.org/faq.html)
distinguishes self-built distributions from Cisco-provided binaries. Distributors
must evaluate any applicable patent licensing obligations independently.

WebView2-LICENSE.txt and WebView2-NOTICE.txt accompany the Windows loader in
webview2-com-sys 0.39.1. The x64 static loader matches
[Microsoft.Web.WebView2 1.0.3800.47](https://www.nuget.org/packages/Microsoft.Web.WebView2/1.0.3800.47).
