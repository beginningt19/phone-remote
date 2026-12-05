# Phone Remote

A small private Android app to see and control one phone from another, as an alternative to AnyDesk.

- **Share this phone** — on the phone to be controlled. Shows a permanent 9-digit ID and a new 4-digit PIN each time sharing starts. Someone on that phone must tap **Start** on Android's screen-sharing prompt.
- **Control another phone** — on your phone. Enter the ID + PIN to see the screen and use it (tap, long-press, swipe/scroll, Back/Home/Apps/notifications, typing into the focused text box).

## How it works

- Screen capture: Android MediaProjection → WebRTC video (peer-to-peer, encrypted with DTLS-SRTP).
- Input: an Accessibility service on the shared phone performs the gestures (must be switched on once in Settings → Accessibility → Installed apps → Phone Remote).
- Introductions between the phones: a PeerJS meeting server (default `0.peerjs.com`). Only setup messages pass through it.
- Optional TURN relay in *Connection settings* for networks where a direct link isn't possible.

## Limits

- Banking/password screens and some streaming apps show black (Android blocks capturing them).
- One finger only (no pinch-zoom).
- Android asks for permission on the shared phone every time sharing starts.

## Build

Every push to `main` builds `PhoneRemote.apk` with GitHub Actions and attaches it to the `latest` release.
