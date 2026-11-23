# Pairing screencast

`pairing.mp4` (37 s, 1080×2600) follows the first-run pairing once on a stock
Android 16 emulator, with every tap and swipe drawn in.

[![The pairing dialog, with the code and port marked](pairing-poster.jpg)](pairing.mp4)

What it shows:

1. the notification permission — the pairing reply arrives as a notification
2. *Set up*: without a key the app lands on the pairing steps
3. Developer options → Wireless debugging
4. *Pair device with pairing code* — the code and port stay in Android's dialog,
   marked while the reply is prepared
5. the reply from the shade, `code:port`, so the dialog stays open
6. the deploy: the app starts its own `adbd`, verifies the listeners and turns
   Android's wireless debugging off again
7. the result card: the developer endpoint the VPN address exposes, and the
   `adb connect` line for the computer

## How it is produced

`make screencast` on a booted emulator records and renders it; `make help` lists
the targets and the variables. The two halves are
`scripts/screencast-pairing.py record` and `… render`:

- **record** reinstalls the app, drives the flow with `adb shell input`, reads the
  pairing code out of the dialog with `uiautomator dump`, and captures the display
  with the emulator console's `screenrecord`. That recorder runs at a fixed frame
  rate and survives the adbd restarts the flow triggers; `adb shell screenrecord`
  does not. A stub VPN (`scripts/screencast-vpn`) is started first, so the app has
  a VPN address to bind to instead of ending on "not available yet".
- **render** cuts the dead time (a `uiautomator` dump blocks for seconds), draws
  the caption band, the tap dot with its two rings and the swipe dot with its
  trailing smear from the event log, and stamps out the emulator's own pointer dot
  over the status bar.

Touch indicators are drawn in post because Android only paints `show_touches` for
a real finger, not for injected events.

The same take yields two smaller cuts, which `make screencast` writes too:

- `docs/tutorial/pairing-clip.gif` — 12 s, 400 px, the dialog, the reply and the
  result; what the README shows.
- `app/src/main/res/raw/pairing_walkthrough.webm` — 20 s, VP9 1080×2600, 1.3 MB,
  what the app plays from *Watch how it works* on the pairing card. It starts on
  the Developer options row, because the permission and *Set up* steps are already
  done by the time that card is on screen. Full resolution on purpose: the dialog
  shows it at 1:1 on a 1080p phone, and a 720p clip blurs the thin tap rings once
  the player scales it up.

## The VPN in the take

The app binds its developer listener to the VPN address and falls back to
loopback only, so without a VPN the card says "not available yet". No real tunnel
is needed for the recording: `scripts/screencast-vpn` is a 13 KB `VpnService`
that assigns itself `100.88.42.7/32` (a carrier-grade NAT address, the shape a
Tailscale or WireGuard peer has), carries no traffic and no routes, and lets the
daemon bind the address. Android asks for the VPN permission once; the harness
accepts it, and the address is live for every take after that.

## Why this runs on a playstore image

Only `ro.adb.secure=1` makes the app ask for a pairing at all, so the take needs a
user build. `google_apis_playstore` is one, and it refuses `adb root`, which is
fine: pairing is exactly the path that authorizes the app's key.

That image also keeps Android's plain 5555 listener open, which the app reports in
its security card and in one notification during the video. On a phone the port is
closed unless someone ran `adb tcpip`, so the card stays quiet there.

Android may also ask to allow wireless debugging on the current network; that
emulator had already allowed it, so the take goes straight to the switch.

The captions are English because the app's UI is.
