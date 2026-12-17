# Protocol

Transport: JSON text frames over a WebSocket.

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
| `4000` | Invalid room code |
| `4001` | Room is full (max 8 sockets) |

## Room behaviour

- Joining: the newcomer gets a `presence` message; everyone else in the room
  gets `<device> connected.`
- Clipboard messages are forwarded to **all other** sockets in the room;
  the sender never receives its own message back.
- Leaving/disconnecting: remaining sockets get `<device> disconnected.`
- Empty rooms are deleted. A room with no activity is dropped when the last
  socket closes.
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
```

## Planned for later phases

- `file-offer` / `file-chunk` / `file-complete` — chunked transfers (Phase 4)
- `auth` handshake with device tokens (Phase 3)
- `friend-request` / `friend-accept` (Phase 5)
- `ack` / delivery receipts and offline queue (Phase 2–3)
