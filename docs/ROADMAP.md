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
- [ ] Persist last server URL and pair code on both platforms
- [ ] Unpair / forget device action

## Phase 3 — Identity and privacy

- [ ] Google sign-in on both platforms (as promised in the UI)
- [ ] Device tokens; relay authenticates sockets instead of trusting room codes
- [ ] TLS (`wss://`) with a hosted relay option + self-host docs
- [ ] End-to-end encryption of clipboard payloads (device key exchange)
- [ ] Capability/JOIN_INTERNET review + privacy page

## Phase 4 — Files and screenshots (in progress, 0.2)

- [x] Chunked file transfer over the same WebSocket (`file-offer`,
      `file-accept`, binary chunks, `file-complete`, `file-cancel`)
- [x] Drag-and-drop on desktop
- [x] Desktop + Android file pickers → transfer queue
- [x] Progress UI (transfer rows on the Files page, both platforms)
- [ ] Resume interrupted transfers (chunk offsets / range request)
- [ ] Screenshots page populated from phone screenshots
- [ ] Transfer cards on Overview

## Phase 5 — Friends (in progress, 0.2)

- [x] Friend request/accept/decline/remove flow (`friend-request` /
      `friend-accept` / `friend-decline` / `friend-remove`, linked by friend code)
- [x] Relay account registry with persistent links (`server/data/accounts.json`)
- [x] Send text/files to linked friends (direct clipboard + chunked file routing)
- [x] Presence (online/offline) in the friends list
- [ ] Notification badges / sound for incoming friend messages and requests
- [ ] Block/report and rate limiting
- [ ] Real account auth (Phase 3 Google sign-in) instead of self-asserted ids

## Phase 6 — Ship it

- [ ] Tests: server unit tests (node:test), RelayClient round-trip tests,
      Compose UI tests
- [ ] CI (GitHub Actions): `dotnet build`, `gradlew assembleDebug`,
      `npm test`
- [ ] Desktop installer (MSIX) + code signing
- [ ] Play Store internal track release
- [ ] Settings page fully wired (account, devices, about)

## Phase 7 — Beyond 1.0

- [ ] macOS / Linux desktop client (reuse protocol + RelayClient logic)
- [ ] Web client
- [ ] Clipboard history (opt-in, encrypted at rest)
- [ ] Self-host packaging (Docker image for the relay)
