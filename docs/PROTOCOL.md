# Protocol

Transport: JSON text frames and raw binary frames over a WebSocket.

## Endpoint

```
ws://<host>:<port>/ws?room=<CODE>&device=<NAME>&role=desktop|android
```

| Query param | Required | Notes |
| --- | --- | --- |
| `room` | yes | Pair code. Trimmed, uppercased, `/^[A-Z0-9-]{3,24}$/`. |
| `device` | no | Human name, max 64 chars. Default `"Unknown device"`. |
| `role` | no | `desktop` or `android` (anything else becomes `android`). |

HTTP `GET /` or `GET /health` returns `200` with a plain-text status line.

## Close codes

| Code | Reason |
| --- | --- |
| `1000` | Normal close ("bye") |
| `1009` | Frame exceeded the server's max payload (16 + 512 KiB) |
| `4000` | Invalid room code |
| `4001` | Room is full (max 8 sockets) |

## Room behaviour

- Joining: the newcomer gets a `presence` message; everyone else in the room
  gets `<device> connected.`
- Clipboard, file control and binary chunk messages are forwarded to **all
  other** sockets in the room; the sender never receives its own traffic back.
- Leaving/disconnecting: remaining sockets get `<device> disconnected.`
- Empty rooms are deleted.
- Server pings every 30 s; dead sockets are terminated.

## Messages

### clipboard (client → server → other clients)

```json
{ "type": "clipboard", "text": "hello from desktop" }
```

Relayed as:

```json
{ "type": "clipboard", "text": "hello from desktop", "from": "Windows PC" }
```

Limits: non-empty `text`, max 1 MiB (`1048576` chars).

### presence (server → client)

```json
{ "type": "presence", "message": "Joined room TEST01. 1 other device(s) present." }
```

Also used for `Windows PC connected.` / `Windows PC disconnected.`

### ping / pong

```json
{ "type": "ping" }
{ "type": "pong" }
```

Application-level keepalive (optional; WebSocket ping frames are also used).

### error (server → client)

```json
{ "type": "error", "message": "Malformed JSON." }
{ "type": "error", "message": "Clipboard text too large." }
{ "type": "error", "message": "Invalid transfer id." }
```

## File transfer

Flow: **offer → accept → binary chunks → complete** (or `file-cancel` from
either side at any time).

Transfer ids are exactly **16 ASCII alphanumerics** (`[A-Za-z0-9]{16}`).

### file-offer (sender → server → receiver)

```json
{ "type": "file-offer", "id": "a1b2c3d4e5f60718", "name": "holiday.mp4", "size": 123456789 }
```

- `name`: 1–255 chars. Receivers strip any path components and sanitize
  before saving.
- `size`: bytes, `0 <= size <= 16 GiB` (17179869184). `0` means unknown size.

The receiver auto-accepts by replying:

```json
{ "type": "file-accept", "id": "a1b2c3d4e5f60718" }
```

Senders wait up to 15 s for `file-accept` and abort the transfer if none
arrives.

### Binary chunks (sender → server → receiver)

One WebSocket **binary frame** per chunk:

```
+-----------------------------+---------------------------+
| transfer id (16 ASCII bytes)| payload (clients: 64 KiB) |
+-----------------------------+---------------------------+
```

- The server forwards binary frames verbatim to every other socket in the
  room; it does not parse them.
- Frame limit: `16 + 512 KiB` (the WebSocket layer closes with 1009 above it).
- Chunks are sent strictly in order on one WebSocket. The receiver writes
  them to a temporary file and renames it when complete.

### file-complete (sender → server → receiver)

```json
{ "type": "file-complete", "id": "a1b2c3d4e5f60718", "size": 123456789 }
```

`size` is the number of payload bytes actually sent.

### file-cancel (either side)

```json
{ "type": "file-cancel", "id": "a1b2c3d4e5f60718", "reason": "Cannot save file" }
```

## Planned for later phases

- Chunk resume / retry (re-send from a byte offset) — Phase 4 follow-up
- `auth` handshake with device tokens (Phase 3)
- `friend-request` / `friend-accept` (Phase 5)
- `ack` / delivery receipts and offline queue (Phase 2–3)
