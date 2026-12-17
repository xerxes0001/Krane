# Architecture

## Overview

```
┌─────────────────────┐        WebSocket /ws        ┌──────────────────────┐
│ Windows PC          │◄───────────────────────────►│                      │
│ Krane.Desktop (WPF) │                             │  Krane relay (Node)  │
│  RelayClient.cs     │                             │  server/server.js    │
└─────────────────────┘                             │                      │
                                                    │  rooms: Map<code,    │
┌─────────────────────┐        WebSocket /ws        │    Set<WebSocket>>   │
│ Android phone       │◄───────────────────────────►│                      │
│ com.krane.app       │                             └──────────────────────┘
│  RelayClient.kt     │
└─────────────────────┘
```

Three independent pieces:

| Piece | Tech | Role |
| --- | --- | --- |
| Relay (`server/`) | Node.js + `ws` | Dumb broker: rooms keyed by pair code, forwards messages, announces presence |
| Desktop (`desktop/`) | C# / WPF / `net11.0-windows` | Full UI, local Windows clipboard, relay client |
| Android (`android/`) | Kotlin / Jetpack Compose | Full UI, local Android clipboard, relay client |

There is no shared code between desktop and Android: only the JSON protocol
in `docs/PROTOCOL.md` is shared. Both apps intentionally mirror the same
design tokens (near-black `#080808`, cards `#141414`, hairlines `#262626`,
off-white `#F2F2F2`, greys `#858585` / `#686868`) with no accent colour.

## Pairing model (0.1)

1. Desktop generates a 6-character code (alphabet `ABCDEFGHJKMNPQRSTUVWXYZ23456789`,
   no ambiguous 0/O/1/I/L) or accepts one typed by the user.
2. Desktop joins relay room `CODE` and shows the code in the pairing dialog.
3. User types the same code on the phone, plus the relay's address.
4. Both sockets then sit in the same room; the code is effectively a shared secret.

## Text sync flow

```
User clicks "Send to phone"
  → MainWindow.SendToPhone_Click
  → RelayClient.SendClipboardAsync(text)
  → {"type":"clipboard","text":"..."} over WS
  → relay broadcasts to every OTHER socket in the room
  → Android RelayClient.onMessage raises onClipboard(text) on the main thread
  → KraneApp writes text into the editor state + system clipboard
  → status line: "Received from PC — copied to this phone's clipboard."
```

The reverse direction is identical (`ClipboardScreen` → "Send to PC").

## Threading

- **Desktop:** `RelayClient` uses `ClientWebSocket` on a background task.
  Events (`ConnectionChanged`, `ClipboardReceived`, `SystemMessage`) are
  raised on the receive-loop thread; `MainWindow` marshals every handler
  through `Dispatcher.Invoke` before touching WPF controls. Clipboard access
  from the UI thread is required by WPF and happens inside the dispatcher.
- **Android:** `RelayClient` uses OkHttp's `WebSocketListener` on OkHttp's
  dispatcher threads and posts every callback to `Handler(Looper.getMainLooper())`,
  so Compose state is only mutated on the main thread.

## State ownership

- **Android:** all state lives in `KraneApp()` (`connected`, `room`, `serverUrl`,
  `text`, `status`); screens are stateless and receive callbacks. `RelayClient`
  is remembered for the composition lifetime and disconnected on dispose.
- **Desktop:** `MainWindow` owns `_relay`, `_serverUrl`, `_pairCode`; UI state
  is the XAML controls themselves.

## Design decisions and known limits

- **No accounts yet.** Identity is "whatever device joined the room". Pair
  codes are the only secret. Do not use over untrusted networks.
- **Plaintext relay.** `ws://` in dev; `wss://` + payload encryption planned.
- **Explicit send.** 0.1 sends on button press; automatic clipboard watching
  (with echo suppression) is Phase 2 in the roadmap.
- **No queue/persistence.** If the peer is offline when a message is sent the
  relay drops it; the sender is not told.
- **No reconnect.** A dropped socket shows "Not connected"; the user reconnects
  from the same dialog. The existing pair code is preserved on desktop.
- **Single-file UI per app.** Both clients keep all screens in one file
  (`MainActivity.kt`, `MainWindow.xaml(.cs)`) on purpose while the app is small.

## Where to change what

| Task | File |
| --- | --- |
| Add/alter relay behaviour | `server/server.js` |
| Add a relay message type | `docs/PROTOCOL.md`, then both `RelayClient`s, then server |
| Desktop page/nav | `desktop/MainWindow.xaml` + `Navigation_Click` in `.xaml.cs` |
| Desktop pairing dialog | `desktop/PairingWindow.xaml(.cs)` |
| Android screen | `android/app/src/main/java/com/krane/app/MainActivity.kt` |
| Android relay client | `android/app/src/main/java/com/krane/app/RelayClient.kt` |
| Dependencies | `android/gradle/libs.versions.toml`, `server/package.json` |
