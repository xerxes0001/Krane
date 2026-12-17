# Protocol

Transport: JSON text frames and raw binary frames over a WebSocket.

## Endpoint

```
ws://<host>:<port>/ws?room=<CODE>&device=<NAME>&role=desktop|android[&user=<ID>&secret=<SECRET>&name=<DISPLAY>]
```

| Query param | Required | Notes |
| --- | --- | --- |
| `room` | unless `user` is given | Pair code. Trimmed, uppercased, `/^[A-Z0-9-]{3,24}$/`. |
| `device` | no | Human name shown in room presence, max 64 chars. Default `"Unknown device"`. |
| `role` | no | `desktop` or `android` (anything else becomes `android`). |
| `user` | no | 12-character Krane account id (`/^[A-Z0-9]{12}$/`). Shared with friends as `XXXX-XXXX-XXXX`. |
| `secret` | with `user` | Device-generated account secret, min 16 chars. First connection registers the account; later connections must match. |
| `name` | no | Account display name (max 32 chars). Updates the stored name for an existing account. |

A connection with `user` + `secret` and no `room` is an account-only
connection: the client is online for friends but not in any pair room.
Connections without `user` behave exactly like 0.1 (room-only).

HTTP `GET /` or `GET /health` returns `200` with a plain-text status line.

## Close codes

| Code | Reason |
| --- | --- |
| `1000` | Normal close ("bye") |
| `1009` | Frame exceeded the server's max payload (16 + 512 KiB) |
| `4000` | Invalid room code (or no room and no account) |
| `4001` | Room is full (max 8 sockets) |
| `4003` | Invalid account id, missing secret, or secret does not match the registered account |

## Room behaviour

- Joining: the newcomer gets a `presence` message; everyone else in the room
  gets `<device> connected.`
- Clipboard, file control and binary chunk messages **without `to`** are
  forwarded to **all other** sockets in the room; the sender never receives
  its own traffic back.
- Leaving/disconnecting: remaining sockets get `<device> disconnected.`
- Empty rooms are deleted.
- Server pings every 30 s; dead sockets are terminated.

## Accounts and linked friends

Accounts are self-asserted and stored in `server/data/accounts.json`
(override with the `KRANE_DATA` env var): display name, SHA-256 of the secret,
linked friend ids and pending incoming request ids. Friendships survive relay
restarts; online status is live.

### account (server → client, on connect with `user`)

```json
{ "type": "account", "id": "ALICE2345678", "name": "Alice", "code": "ALIC-E234-5678" }
```

Followed immediately by a `friends` snapshot. A connection without `room`
also gets `{"type":"presence","message":"Online as Alice."}`.

### friends (server → client snapshot)

Sent on connect and after every change to the account's friends or pending
requests (including friends going online/offline):

```json
{
  "type": "friends",
  "friends": [ { "id": "BOB234567890", "name": "Bob", "online": true } ],
  "incoming": [ { "id": "EVE234567890", "name": "Eve" } ]
}
```

`friends` = linked accounts; `incoming` = pending requests *to* this account.

### friend-request (client → server)

```json
{ "type": "friend-request", "to": "BOB2-3456-7890" }
```

`to` is the friend code; dashes and spaces are ignored, 12 alphanumerics are
required. On success:

- target's sockets receive `{"type":"friend-request","from":{"id","name"}}`
  plus a fresh `friends` snapshot (request appears in `incoming`);
- requester receives `{"type":"friend-requested","to":{"id","name"}}`;
- if the target had already requested this account, both are linked
  immediately.

Errors (`type: "error"`): `"That friend code doesn't look right."`,
`"That's your own friend code."`, `"No Krane user with that friend code."`,
`"You're already linked with NAME."`, `"You already asked NAME."`.

### friend-accept / friend-decline (client → server)

```json
{ "type": "friend-accept", "from": "ALICE2345678" }
{ "type": "friend-decline", "from": "EVE234567890" }
```

Accept removes the request, links both accounts, pushes fresh `friends`
snapshots to both and sends `presence` `"You and NAME are now linked."` to
both. Decline only clears the pending request (pushes a snapshot to the
decliner). Invalid accept: `"That request is no longer pending."`.

### friend-remove (client → server)

```json
{ "type": "friend-remove", "id": "BOB234567890" }
```

Removes the link (and any pending request) both ways and pushes snapshots to
both accounts.

## Direct messages to friends (`to` field)

`clipboard` and `file-offer` accept an optional `to` = friend user id (12
characters, no dashes needed). The server verifies the two accounts are
linked; otherwise it replies with `error` `"You can only send to linked
friends."` (or `"No Krane user with that friend code."`).

### clipboard to a friend

```json
{ "type": "clipboard", "text": "hello bob", "to": "BOB234567890" }
```

Delivered to every socket of the target account as:

```json
{ "type": "clipboard", "text": "hello bob", "from": "Alice", "direct": true }
```

If the friend has no connection: `error` `"Bob is offline."`.

### file-offer to a friend

```json
{ "type": "file-offer", "id": "a1b2c3d4e5f60718", "name": "holiday.mp4", "size": 123456789, "to": "BOB234567890" }
```

If the friend is offline: `error` `"Bob is offline."`. Otherwise the server
remembers `transfer id → sender + chosen target socket` and forwards the
offer with `"from": "Alice"`. From then on:

- binary chunks for that transfer id are routed only to the target socket
  (not broadcast to any room);
- `file-accept` / `file-complete` / `file-cancel` for that id are routed
  between the sender and target only;
- `file-complete` or `file-cancel` ends the mapping;
- if the sender disconnects, the target gets
  `{"type":"file-cancel","id","reason":"Sender disconnected."}`;
- if the target disconnects, the sender gets
  `{"type":"file-cancel","id","reason":"Receiver disconnected."}`.

Room transfers (without `to`) are unchanged: broadcast to the rest of the room.

## Messages

### clipboard (room)

```json
{ "type": "clipboard", "text": "hello from desktop" }
```

Relayed to the room as:

```json
{ "type": "clipboard", "text": "hello from desktop", "from": "Windows PC" }
```

Limits: non-empty `text`, max 1 MiB (`1048576` chars).

### presence (server → client)

```json
{ "type": "presence", "message": "Joined room TEST01. 1 other device(s) present." }
```

Also used for `Windows PC connected.`, `Windows PC disconnected.`,
`Online as Alice.` and `You and Bob are now linked.`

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

- The server forwards binary frames verbatim; it does not parse the payload.
- Routing: if the 16-byte id belongs to an active direct (friend) transfer it
  goes to that transfer's target socket; otherwise it is broadcast to the
  sender's room.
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
- Real account authentication (Google sign-in / device tokens) (Phase 3)
- End-to-end encryption of clipboard and file payloads (Phase 3)
- `ack` / delivery receipts and offline queue (Phase 2–3)
