# Krane

Krane sends text and files between your own devices, and between you and people you've linked. One Android phone talks to one Windows PC through a small relay you host yourself, or two phones talk straight to each other over a WebRTC data channel when the network allows it.

It's for people who'd rather run a 700-line Node relay on their own box than put their files through someone else's cloud. It's an early build, and this README is honest about which parts are finished.

## Screenshot

<!-- Drop the capture in, then delete this comment and the quote block below. -->

> **Add the capture here.** Save it as `docs/screenshot-files.png`, 1600 px wide, the app's own dark theme, no device frame or drop shadow. What to capture: the Android **Files** page with a transfer in progress, so the row reads something like `Sending 62% · direct` with the progress bar under it, and one completed row above it. That's the whole point of the project in one image, and it shows the channel badge doing its job.
>
> Then replace this block with:
>
> `![Android Files page sending a file over a direct link](docs/screenshot-files.png)`
>
> Two more are worth having later: the desktop **Files** page with the drop zone and a finished transfer, and the **Friends** page showing a friend code and an online friend. Same rules: `docs/screenshot-desktop.png`, `docs/screenshot-friends.png`.

## How it works

Three pieces, no shared code between the two clients. They agree only on the WebSocket protocol in [docs/PROTOCOL.md](docs/PROTOCOL.md).

```
Android (Kotlin, Compose) ──┐
                            ├── WebSocket /ws ──→ relay (Node + ws)
Windows (C#, WPF) ──────────┘

Android phone ───── WebRTC data channel (DTLS) ─────→ other Android phone
                     (the relay carries the signaling, not the file bytes)
```

### Pairing a phone with a PC

The desktop app generates a 6-character pair code from `ABCDEFGHJKMNPQRSTUVWXYZ23456789`, deliberately without `0`, `O`, `1`, `I` or `L`, and joins relay room `CODE`. You type the same code plus the relay address on the phone, and both sockets end up in the same room. The code is the only thing authenticating that pair, so it's a shared secret with six characters and a room cap of 8 sockets. The server accepts room codes of 3 to 24 characters of `A-Z`, `0-9` and `-`; the desktop dialog requires at least 4.

The phone remembers the server address and device name in `krane_settings` and reconnects on launch. It does not remember the pair code, so a fresh launch puts you online for friends but not in a PC room until you enter the code again.

### Accounts: friend code and device secret

Every install creates a local account on first launch, with no sign-up:

- **id**: 12 characters from the same alphabet, shown to people as `XXXX-XXXX-XXXX`. This is the friend code.
- **secret**: 32 characters from a 62-character alphanumeric alphabet, generated on the device and sent with every connection. The relay stores only its SHA-256.
- **name**: a display name, `Windows PC` on desktop, the device model on Android.

Desktop keeps it in `%APPDATA%\Krane\account.json`; Android in SharedPreferences under `krane_account`. Both travel as `user`, `secret` and `name` query parameters on the normal WebSocket connection, so one socket is both the pair-room member and the account. A wrong secret closes the connection with code `4003`.

The relay keeps `server/data/accounts.json` (git-ignored, override with `KRANE_DATA`): display name, secret hash, platform, linked friend ids and pending requests. Links survive relay restarts; online state comes from live sockets.

Linking:

```
A sends friend-request with B's code
  → relay stores A in B.requests, pushes B a friend-request and a fresh friends snapshot
B accepts
  → mutual link, both get a snapshot and "You and B are now linked."
```

If A and B both requested each other, the relay links them on the second request instead of leaving two pending requests. `friend-remove` clears the link in both directions. Nothing is queued for offline accounts: sending text or a file to an offline friend returns an error like `Bob is offline.`

### The relay path: chunked binary frames

Used for every PC transfer, for Android to desktop friend transfers, and for phone-to-phone files when no direct link can be made.

```
sender                          relay                        receiver
file-offer {id,name,size} ────►  route / broadcast  ────►    create temp file
                                                            file-accept {id}
                    ◄──────────  route  ◄───────────────
binary frame × N  ────────────►  forward verbatim ─────►    write, emit progress
file-complete {id,size} ──────►  route  ───────────────►    flush, rename
```

- The transfer id is exactly 16 ASCII alphanumerics. Every binary frame is 16 bytes of ASCII id followed by the payload, one frame per chunk, 64 KiB payloads from both clients. The server forwards the frame without parsing it and never buffers a whole file.
- The receiver auto-accepts. The sender waits 15 s for `file-accept` and gives up if it doesn't arrive.
- `file-cancel` works from either side at any time. A disconnect cancels too: the target gets `Sender disconnected.`, the sender gets `Receiver disconnected.`
- Routing without a `to` field is a broadcast to the rest of the room. With `to` (a friend id) the server checks the link exists, remembers the transfer id against that target socket, and sends the chunks there only.
- The WebSocket payload cap is `16 + 512 KiB`, so a frame above that closes the connection with code `1009`.
- Backpressure: Android pauses while OkHttp reports more than 4 MiB queued; desktop serialises every send behind a `SemaphoreSlim` and awaits each frame.

### The direct path: WebRTC data channel

Two Android phones that are linked friends try this first, but only when the friend's `platform` is `android`.

```
sender                                   relay                        receiver
rtc-offer {id,name,size,sdp} ─────────►  route to friend  ────────►  setRemote, createAnswer
                    ◄──────────────────  route  ◄──────────────────  rtc-answer {id,sdp}
rtc-ice (both ways, trickled)  ◄───────►  route  ◄────────────────►  rtc-ice
════════ WebRTC data channel, DTLS, 16 KiB messages ══════════════════►
{"type":"done"} as a text message ───────────────────────────────────►  rename temp file
```

- Only the offer, answer and ICE candidates go through the relay. No file bytes do.
- The data channel is labelled `krane-file`, sends 16 KiB messages, and pauses while `bufferedAmount()` is over 4 MiB. Files are streamed, never held in memory.
- The sender waits 5 s to get the offer out and 12 s for the channel to open. The receiver gives up after 25 s.
- STUN is Google's public servers (`stun.l.google.com:19302`, `stun1.l.google.com:19302`). **There is no TURN server**, on purpose. On symmetric NAT or a restrictive carrier network the ICE gathering never finds a working pair, the 12 s expires, and the transfer falls back to the relay.

That fallback decision is in `FileTransferManager.sendOne`:

| Direct link | File size | Result |
| --- | --- | --- |
| opened | any | sent over the data channel, relay untouched |
| failed | ≤ 2 GB | sent through the relay, end-to-end encrypted |
| failed | > 2 GB | refused, with a message suggesting the same Wi-Fi or another network |
| opened, then dropped | any | failed. It does not silently restart over the relay |

The 2 GB limit is a client policy for the fallback only. The relay's own `file-offer` cap is 16 GiB, and the `rtc-offer` sanity cap is 1 TiB, so the real limit on a direct transfer is free space on the receiving phone. The roadmap talks about 40 to 50 GB files.

### What the relay-fallback encryption actually is

Android to Android friend files that fall back to the relay:

1. Each side generates an ephemeral P-256 key pair for the transfer.
2. The sender puts `"e2e": "p256"` and its public key (`"pub"`, base64 X.509 SPKI) in `file-offer`. The receiver answers with its own in `file-accept`.
3. Both derive the same AES-256-GCM key with ECDH, then HKDF-SHA256 with the ASCII string `krane-e2e-v1` as salt and the transfer id as `info`.
4. Each 64 KiB chunk goes out as `IV (12 bytes) || ciphertext + tag (128-bit)`, fresh random IV per chunk, transfer id as AAD.

`file-complete.size` and `file-offer.size` stay plaintext sizes. The relay sees ciphertext and the metadata around it.

## Security and limits

Stated plainly, because the honest version matters more than a badge.

**What is encrypted**

- Phone-to-phone direct transfers: DTLS, provided by WebRTC.
- Phone-to-phone relay fallback: ECDH P-256 + AES-256-GCM as above. Android only.

**What is not**

- Clipboard text, in both directions, including to friends. It crosses the relay as a JSON string.
- PC transfers and room file transfers: raw 64 KiB chunks.
- Android → Windows friend file transfers. The desktop client has no encryption code, so it stays plaintext even though the Android side can encrypt.
- The `ws://` transport itself. Put Caddy in front for `wss://`, or the bytes are readable on the wire. The Android manifest sets `usesCleartextTraffic="true"`, so nothing stops a plain `ws://` connection.

**What the relay can see**

For plaintext traffic, everything: the text, the file names, the bytes. For encrypted fallback chunks, the file name, size, transfer id, sender and receiver ids, and who is online. It does not store files: transfers are streamed and dropped, and there's no message queue.

**What the encryption does not protect against**

The key exchange rides through the relay, and neither side checks the other's key out of band. A relay that passively forwards traffic learns nothing, but one that rewrote `pub` in the offer and the accept could sit in the middle. Same for the DTLS fingerprints in the SDP, which also arrive through the relay. So this protects you from a passive observer, a shared network, or a relay operator who isn't targeting you. It does not make the relay untrusted.

**Accounts are self-asserted.** Whoever connects first with an id registers it and picks the secret. There's no Google sign-in, no email check, no recovery. A friend code is an address, not a secret: knowing it lets someone send you a request, not read your files. The relay stores names and links in plaintext JSON.

**Size caps**

| Thing | Cap | Where |
| --- | --- | --- |
| Clipboard text | 1 MiB | `server.js` |
| File size in `file-offer` | 16 GiB (`0` = unknown) | `server.js` |
| Friend file over the relay | 2 GB | Android `FileTransferManager` |
| File size in `rtc-offer` | 1 TiB (sanity) | `server.js` |
| Binary frame | 16 + 512 KiB | `server.js` `maxPayload` |
| File name | 255 chars | `server.js` |
| Room size | 8 sockets | `server.js` |

**Other limits worth knowing**

- No resume. An interrupted transfer starts from zero, direct or relayed.
- No reconnect with backoff. A dropped socket shows "Not connected" and you reconnect from the same dialog.
- No delivery receipts. The relay drops messages for an offline peer and the sender is only told when it's a friend send.
- Android checks free space before accepting, with a 64 MiB margin.
- Receiving: Android 10+ writes through MediaStore into `Downloads/Krane` with `IS_PENDING` until the last chunk; Android 8–9 and desktop write a `.krane-part` file and rename it on completion, so a half-file never looks finished.

## Install and run

### 1. Relay

Node 20 or newer.

```bash
cd server
npm install
npm start        # 0.0.0.0:5210
```

`GET /` or `GET /health` returns `Krane relay running. Rooms: N. Online accounts: N.` `npm run dev` runs it under `node --watch`.

### 2. Windows desktop

Needs the .NET 11 SDK on Windows (the project targets `net11.0-windows`, WPF).

```powershell
dotnet run --project desktop/Krane.Desktop.csproj
```

Or run `desktop/bin/Debug/net11.0-windows/Krane.exe`. The server field defaults to `ws://localhost:5210`, so with the relay on the same machine you can press **Connect your phone** straight away. Received files land in `%USERPROFILE%\Downloads\Krane`.

### 3. Android

Open `android/` in Android Studio, or build from a terminal:

```powershell
cd android
.\gradlew.bat :app:assembleDebug     # macOS/Linux: ./gradlew :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

`minSdk` 26 (Android 8.0), `targetSdk` 37, version 0.3.1. The WebRTC dependency bundles native libraries, which is why the debug APK is large.

CI builds it for you. `.github/workflows/build-apk.yml` runs `:app:assembleDebug` on every push to `main` and on manual dispatch, uploads the APK as a build artifact kept for 30 days, then creates the `v0.3` release if it doesn't exist and uploads `app-debug.apk` to it with `--clobber`. So you can install it from [Releases](https://github.com/xerxes0001/Krane/releases) without a local toolchain. Only the Android app is built in CI; the desktop and the relay are not.

### 4. Pair and send

1. Windows: **Connect your phone**. A 6-character code is in the dialog. The server field is prefilled.
2. Android: **Home → Connect** (or **Go online** on Files/Friends). Server `ws://<PC-LAN-IP>:5210`, or `ws://10.0.2.2:5210` from the emulator. Typing `192.168.1.5:5210` works too, `ws://` gets added. Enter the pair code to join the PC room, or leave it empty to be online for friends only.
3. Text: type in **Clipboard** on either side and press **Send to PC** or **Send to phone**. It lands in the other device's editor and its system clipboard.
4. Files: Windows **Files** → drop files on the zone or **Choose files**. Android **Files** → **Choose files** → **Send N**. Live progress under **Transfers**.
5. The PC firewall has to allow inbound TCP 5210 for a phone to reach a relay running on it.

### 5. Link a friend

1. Both people connect to the same relay. On Android, **Friends → Go online** and enter the address, pair code empty.
2. One shares their friend code (**Copy code** on Windows, **Copy** on Android). The other types it into **Link a friend** and presses **Send request**.
3. The receiver sees it under **Requests** and accepts or declines. Both then show each other under **Linked friends** with online state.
4. Send text with the friend chip in **Clipboard**, or files with **Files → Send to → Choose files**.

### 6. Hosting the relay so it works across the internet

Every device must reach the same relay, and a friend code only exists on the relay where it was registered.

- **One-time relay for a quick session (no account).** On a Windows PC run `start-relay-tunnel.bat` in the repo root (or `powershell -File scripts\start-relay-tunnel.ps1`). It starts the relay and a free Cloudflare Quick Tunnel, prints a temporary `wss://….trycloudflare.com` address, and stops both when you press Ctrl+C. Enter that address on both phones with the pair code empty. The address changes every run and the PC must stay awake for the whole session.
- **VPS with a domain (the intended setup).** Point DNS at the box, copy `server/` over, then:

  ```bash
  cd server
  echo "KRANE_DOMAIN=relay.example.com" > .env
  docker compose up -d --build
  ```

  Caddy gets the certificate and proxies HTTPS and WebSocket to the relay container. Open 80 and 443, enter `wss://relay.example.com` everywhere. Links live in the `krane-data` volume and survive restarts.
- **A managed platform.** Deploy `server/` as a Docker service. The image listens on `$PORT`, stores accounts at `/data/accounts.json` (`KRANE_DATA` overrides) and answers `/health`. Mount a persistent disk at `/data` or friendships die on redeploy.
- **Home PC plus port forwarding.** `npm start`, allow TCP 5210, forward it on the router, enter `ws://<public-ip>:5210`. Plaintext, and the address changes with your IP unless you use DDNS. Prefer `wss://`.

## Project layout

```
Krane/
├── README.md
├── docs/
│   ├── ARCHITECTURE.md     # components, data flow, threading, design decisions
│   ├── PROTOCOL.md         # every WebSocket message, frame layout, close codes
│   └── ROADMAP.md          # phases 0 to 7, ticked against reality
├── .github/workflows/
│   └── build-apk.yml       # debug APK on push to main, attached to the v0.3 release
├── scripts/
│   └── start-relay-tunnel.ps1  # one-time relay + Cloudflare Quick Tunnel
├── start-relay-tunnel.bat      # double-click wrapper for Windows
├── server/                 # Node relay, ~680 lines in one file
│   ├── server.js           # rooms, accounts, friends, chunk routing, WebRTC signaling
│   ├── Dockerfile          # node:lts-alpine, /data volume, /health check
│   ├── docker-compose.yml  # relay + Caddy
│   ├── Caddyfile           # one reverse_proxy line
│   └── .env.example        # KRANE_DOMAIN
├── desktop/                # Krane for Windows, WPF on net11.0-windows
│   ├── MainWindow.xaml(.cs)    # all pages, nav, clipboard, friends, transfer UI
│   ├── PairingWindow.xaml(.cs) # server address + pair code
│   └── Services/
│       ├── RelayClient.cs      # ClientWebSocket client, JSON + binary frames
│       ├── FileTransferService.cs
│       └── AccountStore.cs     # %APPDATA%\Krane\account.json
└── android/                # Krane for Android, Kotlin + Compose
    ├── gradle/libs.versions.toml   # every dependency version
    └── app/src/main/java/com/krane/app/
        ├── MainActivity.kt          # all four tabs, dialogs, theme
        ├── RelayClient.kt           # OkHttp WebSocket client
        ├── FileTransferManager.kt   # send/receive, fallback policy, progress
        ├── DirectTransferManager.kt # WebRTC peer connection and data channel
        ├── TransferCrypto.kt        # ECDH P-256 + AES-256-GCM fallback
        └── AccountStore.kt          # SharedPreferences account
```

Both clients keep every screen in one file on purpose. Neither has code shared with the other; only the protocol document is common. Where to change what is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md#where-to-change-what).

## What works and what doesn't

Built, in the code as it stands:

| | Windows | Android |
| --- | --- | --- |
| Local clipboard copy / paste / clear | yes | yes |
| Pair with a PC through the relay | yes | yes |
| Send text to the paired device, auto-copy on arrival | yes | yes |
| Krane account with a friend code | yes | yes |
| Link friends: request, accept, decline, remove | yes | yes |
| Friend presence and platform | yes | yes |
| Send text to a linked friend | yes | yes |
| Send files to the paired device (picker, drag and drop on desktop) | yes | yes |
| Send files to a linked friend | yes | yes |
| Direct phone-to-phone transfer over WebRTC | no | yes (Android to Android) |
| Encrypted relay fallback, ≤ 2 GB | no | yes (Android to Android) |
| Channel badge on transfer rows | no | yes |
| Receive into `Downloads/Krane` | yes | yes |
| Transfer progress | yes | yes |

Not built yet, from `docs/ROADMAP.md`:

- Automatic clipboard watching. Every send is a button press today.
- Auto-reconnect with backoff, `ack` receipts, an offline queue.
- Real account authentication: Google sign-in, device tokens, anything better than a self-asserted id.
- End-to-end encryption for clipboard text.
- Resume for interrupted transfers; TURN for direct links on bad networks.
- Notification badges, block and report, rate limiting.
- A desktop client that can do direct or encrypted transfers.
- Desktop installer and code signing, Play Store release.
- Tests. The only test files are the two Android Studio templates, and `server/package.json` has no test script.
- macOS, Linux or a web client.

Placeholders you'll run into: the desktop **Screenshots** page is an empty state, **My devices** and **Settings** are static, and the Android settings icon shows a "coming next" toast.

## Status

Early build, version 0.3.1. It works end to end for what it does: pair, text both ways, files both ways, friend codes, links, direct phone-to-phone transfers, and the encrypted relay fallback. It is not audited, not hardened, and not something to trust with anything you'd mind a relay operator reading. Treat `ws://` as plaintext and `wss://` as the baseline for anything outside your own network.

Commit history, newest first:

```
7004173  Add Docker/Caddy public relay hosting and docs
f413847  Fix Android offline state and friend-request feedback
288227d  Docs: exact HKDF parameters in PROTOCOL; tick the APK CI step in ROADMAP
a7d3972  Add direct WebRTC transfers with encrypted relay fallback
caf8386  Add linked friends: accounts, friend codes, direct text and file sharing
06b1cd1  Add chunked file transfer over the relay (Krane 0.2)
```

## Licence

Licensed under the MIT License. Copyright (c) 2026 Indraneel Rananaware. See [LICENSE](LICENSE).

## Toolchain it was built against

- .NET SDK 11.0.101, WPF, `net11.0-windows`
- Node 26, `ws` 8.x
- Gradle 9.6.0, AGP 9.5.3, Kotlin 2.2.10, Compose BOM 2026.02.01, compileSdk 37
- `io.getstream:stream-webrtc-android` 1.3.10
- Android SDK platforms `android-35` and `android-37.0`
