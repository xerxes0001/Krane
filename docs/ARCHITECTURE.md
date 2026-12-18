# Architecture

## Overview

```
┌─────────────────────┐        WebSocket /ws        ┌──────────────────────┐
│ Windows PC          │◄───────────────────────────►│                      │
│ Krane.Desktop (WPF) │                             │  Krane relay (Node)  │
│  RelayClient.cs     │                             │  server/server.js    │
└─────────────────────┘                             │                      │
                                                    │  rooms: Map<code,    │
┌─────────────────────┐   WebSocket /ws (control)   │    Set<WebSocket>>   │
│ Android phone       │◄───────────────────────────►│  accounts, friends,  │
│ com.krane.app       │                             │  rtc signaling       │
│  RelayClient.kt     │                             └──────────────────────┘
│  DirectTransfer...  │
└─────────┬───────────┘
          │  WebRTC data channel (DTLS, phone → phone)
          ▼
┌─────────────────────┐
│ Android phone       │
│ (linked friend)     │
└─────────────────────┘
```

Three independent pieces:

| Piece | Tech | Role |
| --- | --- | --- |
| Relay (`server/`) | Node.js + `ws` | Broker: rooms keyed by pair code, account registry with persistent friend links, forwards JSON control messages and binary file chunks, routes direct messages between linked friends, relays WebRTC signaling, announces presence |
| Desktop (`desktop/`) | C# / WPF / `net11.0-windows` | Full UI, local Windows clipboard, relay client, file transfers, local account |
| Android (`android/`) | Kotlin / Jetpack Compose | Full UI, local Android clipboard, relay client, WebRTC direct transfers, encrypted relay fallback, local account |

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

## Accounts and linked friends (0.2)

Every install owns a **local Krane account** created on first launch:

- **id**: 12 random characters from `ABCDEFGHJKMNPQRSTUVWXYZ23456789` (no
  0/O/1/I/L), shown to friends as `XXXX-XXXX-XXXX` (the friend code).
- **secret**: 32 random characters generated on the device and sent with each
  connection; the relay stores only its SHA-256.
- **name**: display name (desktop defaults to `Windows PC`, Android to the
  device model).

Desktop stores it in `%APPDATA%\Krane\account.json`
(`desktop/Services/AccountStore.cs`); Android in SharedPreferences
`krane_account` (`android/.../AccountStore.kt`). The account travels as
`user`, `secret` and `name` query parameters on the normal WebSocket
connection, so the same socket serves the pair room and the account.

The relay keeps `server/data/accounts.json` (git-ignored, override with
`KRANE_DATA`): name, secret hash, linked friend ids and pending incoming
request ids. Links therefore survive relay restarts; online state is derived
from live sockets (`userSockets`).

```
Add friend:   A enters B's friend code → friend-request
              relay stores A in B.requests, pushes friends snapshot + friend-request to B
Accept:       B → friend-accept(from A) → mutual link, both get a fresh
              friends snapshot and "You and B are now linked."
Direct send:  clipboard / file-offer with "to": <friend id>
              relay verifies the link and delivers to the friend's sockets
```

- If A requests B while B has already requested A, the relay links them
  immediately.
- Friends go online/offline as their sockets connect/disconnect; the relay
  pushes fresh `friends` snapshots to every linked friend.
- Direct file transfers: the offer includes `to`, the relay records
  `directTransfers[id] = { sender, targets }` and routes the binary chunks
  (which carry only the 16-byte transfer id) plus accept/complete/cancel
  between sender and the friend's newest socket. Disconnects cancel the
  transfer and notify the other side.
- Without a linked friend a connection with a room behaves exactly like 0.1.

## Direct transfers and encrypted fallback (0.3)

Android → Android friend transfers try a direct link before using the relay:

```
Sender                                   Relay                          Receiver
  │ rtc-offer {id,name,size,sdp} ───────► route to friend ───────────► │
  │                                                                     │ setRemote(offer)
  │ ◄──────────────── rtc-answer {id,sdp} ◄─────────────────────────── │ createAnswer
  │ ◄─────── rtc-ice (trickle, both ways) ────────────────────────────► │
  │                                                                     │
  │ ══════════ WebRTC data channel (DTLS, 16 KiB messages) ═══════════► │
  │                         (no relay involvement)                      │
  │ {"type":"done"} ───────────────────────────────────────────────────► │ rename file
```

- `DirectTransferManager` owns `PeerConnection`/`DataChannel`; the factory is
  created lazily and initialized once. STUN: Google's public servers. There is
  no TURN server by design, so CGNAT/symmetric NAT often fails — the caller
  then falls back to the relay.
- The sender waits up to 12 s for the data channel to open. On failure,
  files ≤ 2 GiB use the relay path; larger files show an error and are not
  sent. On mid-transfer failure the transfer fails (no silent restart).
- Direct transfers support very large files (40–50 GB+); backpressure uses
  `DataChannel.bufferedAmount()` (pause above 4 MiB) and chunks are 16 KiB.
  Incoming transfers check free space first.
- Relay fallback encryption: each side generates an ephemeral P-256 key pair,
  swaps public keys in `file-offer`/`file-accept`, derives an AES-256-GCM key
  with ECDH + HKDF-SHA256 (salt = the ASCII string `krane-e2e-v1`, info = transfer id), and
  sends `IV (12 B) || ciphertext+tag` chunks with the transfer id as AAD. The
  relay forwards ciphertext only. Desktop clients do not implement the
  fallback encryption yet, so Android → desktop friend transfers stay
  plaintext over the relay.
- Transfer rows carry a `Channel` (`DIRECT`, `RELAY`, `RELAY_ENCRYPTED`) that
  the UI renders as `direct`, `relay` or `relay · encrypted`.

## File transfer flow (0.2)

```
Sender (e.g. desktop Files page)
  → FileTransferService.SendFilesAsync(paths)
  → creates 16-char transfer id, sends {"type":"file-offer","id","name","size"}
  → relay forwards offer to the other socket
Receiver
  → FileTransferService/FileTransferManager creates temp file (.krane-part)
  → sends {"type":"file-accept","id"} (auto-accept)
Sender
  → waits up to 15 s for accept, then reads 64 KiB chunks
  → RelayClient.SendFileChunkAsync: binary frame = 16-byte id + payload
  → relay broadcasts binary frame verbatim to every OTHER socket in the room
  → receiver writes chunk to the temp file, emits throttled progress
  → after last chunk: {"type":"file-complete","id","size"}
  → receiver flushes, renames temp file to a unique name, emits Completed
Sender
  → file-complete sent → transfer marked Completed
```

- Desktop sends each chunk with an awaited `ClientWebSocket.SendAsync`; a
  `SemaphoreSlim` in `RelayClient` serializes sends so clipboard messages and
  file chunks cannot interleave on the same socket.
- Android's `RelayClient.queuedBytes()` reports OkHttp's pending queue; the
  sender pauses above 4 MiB queued to bound memory.
- Receive destinations: desktop `%USERPROFILE%\Downloads\Krane`; Android 10+
  MediaStore `Downloads/Krane`; Android 8–9 app-specific external Downloads.
- A dropped connection aborts all active transfers on both sides; a peer can
  also send `file-cancel` at any time.

## Threading

- **Desktop:** `RelayClient` uses `ClientWebSocket` on a background task.
  Events (`ConnectionChanged`, `ClipboardReceived`, `FileOffered`,
  `FileAccepted`, `FileChunkReceived`, `FileCompleted`, `FileCanceled`,
  `SystemMessage`) are raised on the receive-loop thread; `MainWindow`
  marshals every handler through `Dispatcher.Invoke` before touching WPF
  controls or `FileTransferService`. Chunks are written synchronously on the
  receive loop, which preserves order without locks.
- **Android:** `RelayClient` uses OkHttp's `WebSocketListener` on OkHttp's
  dispatcher threads and posts every callback to `Handler(Looper.getMainLooper())`,
  so Compose state is only mutated on the main thread. `FileTransferManager`
  runs all disk I/O on a dedicated single-thread executor (ordering for
  chunks) and re-posts progress/state emissions to the main thread.
  `DirectTransferManager` receives signaling on the main thread and WebRTC
  callbacks on WebRTC threads; it serializes session state with
  `CompletableDeferred`, `ConcurrentHashMap` and a synchronized ICE queue,
  and routes all file writes through `FileTransferManager` (same single-thread
  executor). Cleanup is posted to the main looper so channels are never
  disposed inside their own callbacks.

## State ownership

- **Android:** shared state lives in `KraneApp()` (`connected`, `room`,
  `serverUrl`, `text`, `status`, `transfers`); screens are stateless and
  receive callbacks. `RelayClient` and `FileTransferManager` are remembered
  for the composition lifetime and shut down on dispose.
- **Desktop:** `MainWindow` owns `_relay`, `_fileTransfers`, `_account`
  (`KraneAccount`), `_serverUrl`, `_pairCode`, the friends/requests
  collections and UI state. `FileTransferService` owns active transfers and
  raises `Updated` events with `INotifyPropertyChanged` items bound to the
  Files page list.
- **Android:** `KraneApp()` remembers the `AccountStore` and holds
  `connected`, `room`, `serverUrl`, `text`, `status`, the latest
  `FriendsSnapshot` (`friends`) and the `transfers` list; screens are
  stateless and receive callbacks.

## Design decisions and known limits

- **No verified identity yet.** Accounts are self-asserted: whoever first
  connects with an id registers it and picks the secret; there is no Google
  sign-in or email check. The relay stores names and friend links in plaintext
  in `server/data/accounts.json`. A friend code is an address, not a secret;
  linking still requires the other person to accept.
- **Mixed encryption.** Direct WebRTC transfers use DTLS. Friend file
  transfers that fall back to the relay are E2E encrypted (ECDH P-256 +
  AES-256-GCM). Clipboard, room/PC file transfers and the `ws://` transport
  are still plaintext; `wss://` and clipboard encryption are planned.
- **No TURN.** Direct links fail on symmetric NAT / restrictive carrier
  networks (common on mobile data); those transfers need the ≤ 2 GB encrypted
  relay fallback or a different network. A TURN server is a Phase 5+ option.
- **No resume.** Interrupted transfers (direct or relay) restart from zero.
- **WebRTC cost.** The bundled native library grows the APK to ~56 MB and is
  Android-only; desktop does not implement direct transfers.
- **Explicit send.** 0.1 sends on button press; automatic clipboard watching
  (with echo suppression) is Phase 2 in the roadmap.
- **No queue/persistence.** If the peer is offline when a message is sent the
  relay drops it; the sender is not told. Direct messages to an offline friend
  are rejected with `error` (`"NAME is offline."`) instead of queued. Files
  are streamed, not stored, by the relay.
- **No resume.** An interrupted file transfer must be restarted from the
  beginning; chunk offsets are not negotiated yet.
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
| Desktop file transfer | `desktop/Services/FileTransferService.cs` |
| Android file transfer / fallback policy | `android/app/src/main/java/com/krane/app/FileTransferManager.kt` |
| Direct WebRTC transfers | `android/app/src/main/java/com/krane/app/DirectTransferManager.kt` |
| Relay-fallback encryption | `android/app/src/main/java/com/krane/app/TransferCrypto.kt` |
| Desktop account storage | `desktop/Services/AccountStore.cs` |
| Android account storage | `android/app/src/main/java/com/krane/app/AccountStore.kt` |
| Accounts / friends on relay | `server/server.js` (`accounts`, `linkFriends`, `resolveFriend`, `directTransfers`) |
| WebRTC signaling on relay | `server/server.js` (`rtc-offer`, `rtc-answer`, `rtc-ice`) |
| Dependencies | `android/gradle/libs.versions.toml`, `server/package.json` |

