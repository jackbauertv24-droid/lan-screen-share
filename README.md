# LAN Screen Share

Show an Android phone's screen in a browser on the same Wi-Fi. No account, cloud server or
PC software: the phone serves the page itself and the video goes straight to the browser.

## Use

1. Connect the phone and PC to the same Wi-Fi (or connect the PC to the phone's hotspot).
2. Tap **Start sharing** and allow screen capture.
3. Open the link shown on the phone in a PC browser.
4. Check that the PC and phone show the same number, then tap **Allow** on the phone.

Requires Android 8.0 or newer. Up to four viewers can watch at once.

## Security

- **Two steps to watch.** A viewer needs the random 8-character code for this session *and*
  approval on the phone. Nothing is captured for, or sent to, a PC you have not allowed.
- **Guessing is limited.** Five wrong codes block that address for a minute.
- **You stay in control.** The app lists who is watching; each viewer can be disconnected.
- **Video is encrypted** between phone and browser (WebRTC, DTLS-SRTP).
- **Little is exposed.** The server listens only on the Wi-Fi address, only while sharing, and
  limits connections, message sizes and time. Only the phone's LAN address is sent to viewers.

**Known limit:** the page itself is plain HTTP, because browsers accept no certificate for a
local address without a warning. Someone who can actively *modify* traffic on your network could
tamper with it. On a network you do not trust, use the phone's hotspot instead.

Viewers see everything on the shared screen, including notifications and passwords as you type.

## Troubleshooting

| Problem | Try |
| --- | --- |
| The link does not open | Same Wi-Fi on both? Guest, office and hotel networks often stop devices from reaching each other. Use a home network or the phone's hotspot. |
| Approved, but no video | A firewall or the network is blocking direct UDP traffic between the two devices. |
| Problems with a VPN on | Allow local network access in the VPN app, or turn the VPN off. |
| Some apps appear black | They block screen capture; this cannot be bypassed. |
| Link changed | The phone changed networks. Open the new link and allow the PC again. |

There is no audio, and it does not work across the internet.

## Development

Everything is built and tested by [GitHub Actions](.github/workflows/ci.yml); no local setup is needed.

- **Unit tests** run the real server over sockets, including as a hostile client.
- **End-to-end tests** run the app on Android emulators and watch it from Chromium.
- **APKs** are attached to each run. Pushing a tag such as `v1.0.0` publishes a release once all
  tests pass.

| Path | Purpose |
| --- | --- |
| `net/` | Bounded HTTP and WebSocket server |
| `signal/ViewerHub.kt` | Who may watch: code, approval, limits |
| `ScreenStreamer.kt` | Screen capture and WebRTC |
| `ShareSession.kt` | Ties one session together and follows network changes |
| `ShareService.kt` | Foreground service and notifications |
| `assets/viewer/` | The page shown on the PC |

Third-party libraries: [WebRTC](https://github.com/webrtc-sdk/android) (BSD-3-Clause),
[ZXing](https://github.com/zxing/zxing), AndroidX, Jetpack Compose and Kotlin (Apache-2.0).

## License

[MIT](LICENSE)
