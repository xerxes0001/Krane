# Roadmap

## Phase 0 — Repo scaffold ✅ (done)

- Monorepo layout: `server/`, `desktop/`, `android/`, `docs/`
- Working build for all three pieces
- Shared monochrome design tokens on both UIs

## Phase 1 — Pair + text sync ✅ (done in 0.1)

- Relay rooms keyed by pair code, presence events, clipboard forwarding ✅
- Desktop pairing dialog (server URL + generated code) ✅
- Android connect dialog (server URL + code + device name) ✅
- Send text both ways; received text lands in editor + system clipboard ✅

## Phase 2 — Make it effortless

- [ ] Desktop: automatic clipboard watching via `AddClipboardFormatListener`
      (Win32) wired into the WPF `HwndSource` hook, with echo suppression
- [ ] Android: foreground service + `ClipboardManager.OnPrimaryClipChangedListener`
      (note: Android 10+ blocks clipboard reads when the app is not the
      default input method or focused — document the limitation clearly)
- [ ] Auto-reconnect with backoff in both `RelayClient`s
- [ ] Delivery feedback: `ack` message type + pending indicator
- [ ] Persist last server URL and pair code on both platforms (Android now keeps the server URL + device name and auto-reconnects; pair code is still per session)
- [ ] Unpair / forget device action

## Phase 3 — Identity and privacy

- [ ] Google sign-in on both platforms (as promised in the UI)
- [ ] Device tokens; relay authenticates sockets instead of trusting room codes
- [x] Public-relay self-host docs + Docker image with TLS (`wss://` via Caddy)
- [ ] Public hosted relay option
- [x] End-to-end encryption of relay-fallback file chunks (ECDH P-256 +
      AES-256-GCM, Android → Android)
- [ ] End-to-end encryption of clipboard payloads (device key exchange)
- [ ] Capability/JOIN_INTERNET review + privacy page

## Phase 4 — Files and screenshots (in progress, 0.3)

- [x] Chunked file transfer over the same WebSocket (`file-offer`,
      `file-accept`, binary chunks, `file-complete`, `file-cancel`)
- [x] Drag-and-drop on desktop
- [x] Desktop + Android file pickers → transfer queue
- [x] Progress UI (transfer rows on the Files page, both platforms)
- [x] Direct phone-to-phone WebRTC data-channel transfers (Android → Android,
      files of 40–50 GB+)
- [x] Encrypted relay fallback for friend files ≤ 2 GB, with a clear error
      above 2 GB and channel badges in the transfer list
- [ ] Resume interrupted transfers (chunk offsets / range request)
- [ ] TURN relay option for direct links on restrictive mobile networks
- [ ] Screenshots page populated from phone screenshots
- [ ] Transfer cards on Overview

## Phase 5 — Friends (in progress, 0.3)

- [x] Friend request/accept/decline/remove flow (`friend-request` /
      `friend-accept` / `friend-decline` / `friend-remove`, linked by friend code)
- [x] Relay account registry with persistent links (`server/data/accounts.json`)
- [x] Send text/files to linked friends (direct clipboard + chunked file routing)
- [x] Presence (online/offline) and platform in the friends list
- [x] Direct WebRTC file transfers + encrypted relay fallback (≤ 2 GB)
- [x] One-time public relay helper (`start-relay-tunnel.bat` + Quick Tunnel)
- [ ] Default relay baked into the app so friend sharing needs no server setup
- [ ] Notification badges / sound for incoming friend messages and requests
- [ ] Block/report and rate limiting
- [ ] Real account auth (Phase 3 Google sign-in) instead of self-asserted ids

## Phase 6 — Ship it

- [ ] Tests: server unit tests (node:test), RelayClient round-trip tests,
      Compose UI tests (no `node:test` suite is in the repo yet)
- [x] CI (GitHub Actions): `gradlew assembleDebug` on every push to `main`,
      with the debug APK attached to the `v0.3` release
      (`.github/workflows/build-apk.yml`)
- [ ] CI for the rest: `dotnet build` and `npm test`
- [ ] Desktop installer (MSIX) + code signing
- [ ] Play Store internal track release
- [ ] Settings page fully wired (account, devices, about)

## Phase 7 — Beyond 1.0

- [ ] macOS / Linux desktop client (reuse protocol + RelayClient logic)
- [ ] Web client
- [ ] Clipboard history (opt-in, encrypted at rest)
- [x] Self-host packaging (Docker image + compose/Caddy recipe for the relay)
