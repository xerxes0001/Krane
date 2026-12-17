/*
 * Krane relay server.
 *
 * Devices join a room with a short pair code (or connect with just a Krane
 * account) and exchange JSON messages and binary file chunks. The server is
 * deliberately dumb about content: it forwards clipboard/control messages,
 * relays binary frames to other clients, and routes direct messages between
 * linked friends.
 *
 * Endpoints:
 *   GET  /            health/status page
 *   WS   /ws?room=CODE&device=NAME&role=desktop|android[&user=ID&secret=SECRET&name=NAME]
 *
 * Accounts are self-asserted: a 12-character user id (shown as XXXX-XXXX-XXXX)
 * plus a device-generated secret. Links between accounts are stored in
 * server/data/accounts.json (override with KRANE_DATA) so friendships survive
 * restarts. The relay also forwards WebRTC signaling (rtc-offer/answer/ice)
 * between linked friends so phones can connect directly and never send file
 * bytes through the relay. When a direct link fails, phones may fall back to
 * the relay for files up to 2 GB with end-to-end encrypted chunks.
 */

const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = Number(process.env.PORT) || 5210;
const HOST = process.env.HOST || "0.0.0.0";
const DATA_FILE = process.env.KRANE_DATA || path.join(__dirname, "data", "accounts.json");

const MAX_ROOM_SIZE = 8;
const MAX_TEXT_LENGTH = 1024 * 1024; // 1 MB of clipboard text
const MAX_CHUNK_BYTES = 512 * 1024; // clients send 64 KiB chunks
const MAX_FILE_BYTES = 16 * 1024 * 1024 * 1024; // 16 GiB advertised cap
const MAX_DIRECT_FILE_BYTES = 1024 * 1024 * 1024 * 1024; // direct WebRTC transfers: 1 TiB sanity cap
const MAX_SDP_LENGTH = 64 * 1024;
const MAX_ICE_LENGTH = 4096;
const MAX_NAME_LENGTH = 32;
const ROOM_PATTERN = /^[A-Z0-9-]{3,24}$/;
const ID_PATTERN = /^[A-Za-z0-9]{16}$/;
const USER_ID_PATTERN = /^[A-Z0-9]{12}$/;

/** @type {Map<string, Set<WebSocket>>} */
const rooms = new Map();

/** @type {Map<string, Set<WebSocket>>} */
const userSockets = new Map();

// Active direct file transfers: transfer id -> { sender, senderId, targetId, targets }
/** @type {Map<string, { sender: WebSocket, senderId: string, targetId: string, targets: Set<WebSocket> }>} */
const directTransfers = new Map();

// ACCOUNTS
// { id, name, secretHash, platform, friends: [userId], requests: [userId], createdAt }
/** @type {Record<string, { id: string, name: string, secretHash: string, platform?: string, friends: string[], requests: string[], createdAt: number }>} */
const accounts = loadAccounts();

function loadAccounts() {
  try {
    const raw = fs.readFileSync(DATA_FILE, "utf8");
    const parsed = JSON.parse(raw);
    if (parsed && parsed.users && typeof parsed.users === "object") {
      return parsed.users;
    }
  } catch (err) {
    if (err.code !== "ENOENT") {
      console.error(`Could not read ${DATA_FILE}: ${err.message}`);
    }
  }
  return {};
}

function saveAccounts() {
  try {
    fs.mkdirSync(path.dirname(DATA_FILE), { recursive: true });
    fs.writeFileSync(DATA_FILE, JSON.stringify({ users: accounts }, null, 2));
  } catch (err) {
    console.error(`Could not write ${DATA_FILE}: ${err.message}`);
  }
}

function sha256(value) {
  return crypto.createHash("sha256").update(value).digest("hex");
}

function formatCode(id) {
  return `${id.slice(0, 4)}-${id.slice(4, 8)}-${id.slice(8, 12)}`;
}

function normalizeCode(value) {
  if (typeof value !== "string") return "";
  return value.replace(/[^A-Za-z0-9]/g, "").toUpperCase();
}

function cleanName(value) {
  if (typeof value !== "string") return "";
  return value.replace(/[\u0000-\u001f]/g, "").trim().slice(0, MAX_NAME_LENGTH);
}

function roomClients(room) {
  if (!rooms.has(room)) rooms.set(room, new Set());
  return rooms.get(room);
}

function socketsOfUser(userId) {
  return userSockets.get(userId) || new Set();
}

function send(ws, payload) {
  if (ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
}

function sendToUser(userId, payload) {
  for (const socket of socketsOfUser(userId)) send(socket, payload);
}

function isOnline(userId) {
  return socketsOfUser(userId).size > 0;
}

function broadcast(room, payload, except) {
  for (const client of roomClients(room)) {
    if (client !== except) send(client, payload);
  }
}

function broadcastBinary(room, data, except) {
  for (const client of roomClients(room)) {
    if (client !== except && client.readyState === WebSocket.OPEN) {
      client.send(data, { binary: true });
    }
  }
}

function presence(room, message) {
  broadcast(room, { type: "presence", message });
}

function friendsSnapshot(account) {
  return {
    type: "friends",
    friends: account.friends
      .filter((id) => accounts[id])
      .map((id) => ({
        id,
        name: accounts[id].name,
        online: isOnline(id),
        platform: accounts[id].platform || "unknown",
      })),
    incoming: account.requests
      .filter((id) => accounts[id])
      .map((id) => ({ id, name: accounts[id].name })),
  };
}

function pushFriends(userId) {
  const account = accounts[userId];
  if (!account) return;
  sendToUser(userId, friendsSnapshot(account));
}

function linkFriends(a, b) {
  if (!a.friends.includes(b.id)) a.friends.push(b.id);
  if (!b.friends.includes(a.id)) b.friends.push(a.id);
  a.requests = a.requests.filter((id) => id !== b.id);
  b.requests = b.requests.filter((id) => id !== a.id);
  saveAccounts();
  pushFriends(a.id);
  pushFriends(b.id);
  sendToUser(a.id, { type: "presence", message: `You and ${b.name} are now linked.` });
  sendToUser(b.id, { type: "presence", message: `You and ${a.name} are now linked.` });
}

// Resolves the target of a direct message, or reports an error and returns null.
function resolveFriend(ws, rawId) {
  const me = ws.meta && ws.meta.user ? accounts[ws.meta.user] : null;
  if (!me) {
    send(ws, { type: "error", message: "Connect with a Krane account first." });
    return null;
  }

  const targetId = normalizeCode(rawId);
  const target = accounts[targetId];

  if (!target) {
    send(ws, { type: "error", message: "No Krane user with that friend code." });
    return null;
  }

  if (!me.friends.includes(targetId)) {
    send(ws, { type: "error", message: "You can only send to linked friends." });
    return null;
  }

  return target;
}

const server = http.createServer((req, res) => {
  if (req.url === "/" || req.url === "/health") {
    const activeRooms = [...rooms.values()].filter((set) => set.size > 0).length;
    const onlineUsers = [...userSockets.keys()].length;
    res.writeHead(200, { "Content-Type": "text/plain; charset=utf-8" });
    res.end(`Krane relay running. Rooms: ${activeRooms}. Online accounts: ${onlineUsers}.\n`);
    return;
  }
  res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
  res.end("Not found.\n");
});

const wss = new WebSocketServer({
  server,
  path: "/ws",
  maxPayload: 16 + MAX_CHUNK_BYTES,
});

wss.on("connection", (ws, req) => {
  const url = new URL(req.url, `http://${req.headers.host}`);
  const room = (url.searchParams.get("room") || "").trim().toUpperCase();
  const device = (url.searchParams.get("device") || "Unknown device").slice(0, 64);
  const role = url.searchParams.get("role") === "desktop" ? "desktop" : "android";
  const rawUser = normalizeCode(url.searchParams.get("user") || "");
  const secret = (url.searchParams.get("secret") || "").trim();
  const rawName = cleanName(url.searchParams.get("name") || "");

  if (room && !ROOM_PATTERN.test(room)) {
    ws.close(4000, "Invalid room code");
    return;
  }

  // Account registration (optional; required for rooms-less connections and friends).
  let account = null;
  if (rawUser) {
    if (!USER_ID_PATTERN.test(rawUser)) {
      ws.close(4003, "Invalid account id");
      return;
    }
    if (secret.length < 16) {
      ws.close(4003, "Account secret required");
      return;
    }

    const secretHash = sha256(secret);
    account = accounts[rawUser];

    if (!account) {
      account = accounts[rawUser] = {
        id: rawUser,
        name: rawName || device || "Krane user",
        secretHash,
        platform: role,
        friends: [],
        requests: [],
        createdAt: Date.now(),
      };
      saveAccounts();
    } else if (account.secretHash !== secretHash) {
      ws.close(4003, "Account is linked to another device");
      return;
    } else if ((rawName && rawName !== account.name) || account.platform !== role) {
      if (rawName) account.name = rawName;
      account.platform = role;
      saveAccounts();
    }
  }

  if (!room && !account) {
    ws.close(4000, "Invalid room code");
    return;
  }

  if (room) {
    const clients = roomClients(room);
    if (clients.size >= MAX_ROOM_SIZE) {
      ws.close(4001, "Room is full");
      return;
    }
  }

  ws.meta = {
    room: room || null,
    device,
    role,
    user: account ? account.id : null,
    name: account ? account.name : null,
  };
  ws.isAlive = true;

  if (room) {
    const clients = roomClients(room);
    clients.add(ws);
    console.log(`[${room}] ${device} (${role}) joined — ${clients.size} in room`);

    send(ws, {
      type: "presence",
      message: `Joined room ${room}. ${clients.size - 1} other device(s) present.`,
    });
    presence(room, `${device} connected.`);
  }

  if (account) {
    const set = userSockets.get(account.id) || new Set();
    const wasOffline = set.size === 0;
    set.add(ws);
    userSockets.set(account.id, set);

    console.log(`[account ${formatCode(account.id)}] ${account.name} (${role}) online — ${set.size} connection(s)`);

    send(ws, { type: "account", id: account.id, name: account.name, code: formatCode(account.id) });
    send(ws, friendsSnapshot(account));

    if (!room) {
      send(ws, { type: "presence", message: `Online as ${account.name}.` });
    }

    if (wasOffline || rawName) {
      for (const friendId of account.friends) pushFriends(friendId);
    }
  }

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (data, isBinary) => {
    if (!ws.meta) return;

    // Binary frames are file chunks: first 16 bytes are the transfer id.
    if (isBinary) {
      if (data.length <= 16) return;

      const transferId = data.subarray(0, 16).toString("ascii");
      const direct = directTransfers.get(transferId);

      if (direct) {
        if (direct.sender !== ws) return;
        for (const target of direct.targets) {
          if (target.readyState === WebSocket.OPEN) target.send(data, { binary: true });
        }
        return;
      }

      if (ws.meta.room) broadcastBinary(ws.meta.room, data, ws);
      return;
    }

    let message;
    try {
      message = JSON.parse(data.toString());
    } catch {
      return send(ws, { type: "error", message: "Malformed JSON." });
    }

    switch (message.type) {
      case "clipboard": {
        const text = typeof message.text === "string" ? message.text : "";
        if (!text) return;
        if (text.length > MAX_TEXT_LENGTH) {
          return send(ws, { type: "error", message: "Clipboard text too large." });
        }

        if (typeof message.to === "string" && message.to) {
          const target = resolveFriend(ws, message.to);
          if (!target) return;
          if (!isOnline(target.id)) {
            return send(ws, { type: "error", message: `${target.name} is offline.` });
          }
          for (const socket of socketsOfUser(target.id)) {
            send(socket, { type: "clipboard", text, from: ws.meta.name, direct: true });
          }
          return;
        }

        if (!ws.meta.room) return;
        broadcast(ws.meta.room, { type: "clipboard", text, from: device }, ws);
        return;
      }

      case "file-offer": {
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) {
          return send(ws, { type: "error", message: "Invalid transfer id." });
        }
        if (typeof message.name !== "string" || !message.name || message.name.length > 255) {
          return send(ws, { type: "error", message: "Invalid file name." });
        }
        if (
          typeof message.size !== "number" ||
          !Number.isFinite(message.size) ||
          message.size < 0 ||
          message.size > MAX_FILE_BYTES
        ) {
          return send(ws, { type: "error", message: "Invalid file size." });
        }

        if (typeof message.to === "string" && message.to) {
          const target = resolveFriend(ws, message.to);
          if (!target) return;

          const targetSocket = [...socketsOfUser(target.id)].at(-1);
          if (!targetSocket) {
            return send(ws, { type: "error", message: `${target.name} is offline.` });
          }

          directTransfers.set(message.id, {
            sender: ws,
            senderId: ws.meta.user,
            targetId: target.id,
            targets: new Set([targetSocket]),
          });

          send(targetSocket, { ...message, from: ws.meta.name });
          return;
        }

        if (!ws.meta.room) return;
        broadcast(ws.meta.room, message, ws);
        return;
      }

      case "file-accept":
      case "file-complete":
      case "file-cancel": {
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) {
          return send(ws, { type: "error", message: "Invalid transfer id." });
        }

        const direct = directTransfers.get(message.id);
        if (direct) {
          if (ws === direct.sender) {
            for (const target of direct.targets) send(target, message);
          } else if (direct.targets.has(ws)) {
            send(direct.sender, message);
          } else {
            return;
          }

          if (message.type === "file-complete" || message.type === "file-cancel") {
            directTransfers.delete(message.id);
          }
          return;
        }

        if (!ws.meta.room) return;
        broadcast(ws.meta.room, message, ws);
        return;
      }

      case "friend-request": {
        const me = ws.meta.user ? accounts[ws.meta.user] : null;
        if (!me) return send(ws, { type: "error", message: "Connect with a Krane account first." });

        const targetId = normalizeCode(message.to);
        if (!USER_ID_PATTERN.test(targetId)) {
          return send(ws, { type: "error", message: "That friend code doesn't look right." });
        }
        if (targetId === me.id) {
          return send(ws, { type: "error", message: "That's your own friend code." });
        }

        const target = accounts[targetId];
        if (!target) {
          return send(ws, { type: "error", message: "No Krane user with that friend code." });
        }
        if (me.friends.includes(targetId)) {
          return send(ws, { type: "error", message: `You're already linked with ${target.name}.` });
        }

        // They already asked us: link straight away.
        if (me.requests.includes(targetId)) {
          linkFriends(me, target);
          return;
        }

        if (target.requests.includes(me.id)) {
          return send(ws, { type: "error", message: `You already asked ${target.name}.` });
        }

        target.requests.push(me.id);
        saveAccounts();
        sendToUser(targetId, { type: "friend-request", from: { id: me.id, name: me.name } });
        pushFriends(targetId);
        send(ws, { type: "friend-requested", to: { id: targetId, name: target.name } });
        return;
      }

      case "friend-accept": {
        const me = ws.meta.user ? accounts[ws.meta.user] : null;
        if (!me) return send(ws, { type: "error", message: "Connect with a Krane account first." });

        const fromId = normalizeCode(message.from);
        if (!me.requests.includes(fromId)) {
          return send(ws, { type: "error", message: "That request is no longer pending." });
        }

        const from = accounts[fromId];
        if (!from) {
          me.requests = me.requests.filter((id) => id !== fromId);
          saveAccounts();
          pushFriends(me.id);
          return;
        }

        linkFriends(me, from);
        return;
      }

      case "friend-decline": {
        const me = ws.meta.user ? accounts[ws.meta.user] : null;
        if (!me) return send(ws, { type: "error", message: "Connect with a Krane account first." });

        const fromId = normalizeCode(message.from);
        me.requests = me.requests.filter((id) => id !== fromId);
        saveAccounts();
        pushFriends(me.id);
        return;
      }

      case "friend-remove": {
        const me = ws.meta.user ? accounts[ws.meta.user] : null;
        if (!me) return send(ws, { type: "error", message: "Connect with a Krane account first." });

        const otherId = normalizeCode(message.id);
        const other = accounts[otherId];
        me.friends = me.friends.filter((id) => id !== otherId);
        me.requests = me.requests.filter((id) => id !== otherId);
        if (other) {
          other.friends = other.friends.filter((id) => id !== me.id);
          other.requests = other.requests.filter((id) => id !== me.id);
        }
        saveAccounts();
        pushFriends(me.id);
        if (other) pushFriends(other.id);
        return;
      }

      // WebRTC signaling between linked friends. The relay only forwards a
      // handful of JSON messages; file bytes travel over the direct link.
      case "rtc-offer": {
        const target = resolveFriend(ws, message.to);
        if (!target) return;
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) {
          return send(ws, { type: "error", message: "Invalid transfer id." });
        }
        if (typeof message.sdp !== "string" || !message.sdp || message.sdp.length > MAX_SDP_LENGTH) {
          return send(ws, { type: "error", message: "Invalid session description." });
        }
        if (typeof message.name !== "string" || !message.name || message.name.length > 255) {
          return send(ws, { type: "error", message: "Invalid file name." });
        }
        if (
          typeof message.size !== "number" ||
          !Number.isFinite(message.size) ||
          message.size < 0 ||
          message.size > MAX_DIRECT_FILE_BYTES
        ) {
          return send(ws, { type: "error", message: "Invalid file size." });
        }

        const targetSocket = [...socketsOfUser(target.id)].at(-1);
        if (!targetSocket) {
          return send(ws, { type: "error", message: `${target.name} is offline.` });
        }

        send(targetSocket, { ...message, from: ws.meta.user });
        return;
      }

      case "rtc-answer": {
        const target = resolveFriend(ws, message.to);
        if (!target) return;
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) {
          return send(ws, { type: "error", message: "Invalid transfer id." });
        }
        if (typeof message.sdp !== "string" || !message.sdp || message.sdp.length > MAX_SDP_LENGTH) {
          return send(ws, { type: "error", message: "Invalid session description." });
        }
        if (!isOnline(target.id)) {
          return send(ws, { type: "error", message: `${target.name} is offline.` });
        }

        sendToUser(target.id, { ...message, from: ws.meta.user });
        return;
      }

      case "rtc-ice": {
        const target = resolveFriend(ws, message.to);
        if (!target) return;
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) return;
        if (typeof message.candidate !== "string" || message.candidate.length > MAX_ICE_LENGTH) return;
        if (typeof message.sdpMid !== "string" || message.sdpMid.length > 64) return;
        if (!Number.isInteger(message.sdpMLineIndex) || message.sdpMLineIndex < 0 || message.sdpMLineIndex > 64) return;
        if (!isOnline(target.id)) return;

        sendToUser(target.id, { ...message, from: ws.meta.user });
        return;
      }

      case "ping":
        send(ws, { type: "pong" });
        return;

      default:
        return;
    }
  });

  ws.on("close", () => {
    if (ws.meta && ws.meta.room) {
      const clients = roomClients(ws.meta.room);
      clients.delete(ws);
      console.log(`[${ws.meta.room}] ${ws.meta.device} left — ${clients.size} in room`);
      if (clients.size === 0) {
        rooms.delete(ws.meta.room);
      } else {
        presence(ws.meta.room, `${ws.meta.device} disconnected.`);
      }
    }

    if (ws.meta && ws.meta.user) {
      const set = userSockets.get(ws.meta.user);
      if (set) {
        set.delete(ws);
        if (set.size === 0) {
          userSockets.delete(ws.meta.user);
          const account = accounts[ws.meta.user];
          if (account) {
            console.log(`[account ${formatCode(account.id)}] ${account.name} offline`);
            for (const friendId of account.friends) pushFriends(friendId);
          }
        }
      }
    }

    for (const [id, transfer] of directTransfers) {
      if (transfer.sender === ws) {
        directTransfers.delete(id);
        for (const target of transfer.targets) {
          send(target, { type: "file-cancel", id, reason: "Sender disconnected." });
        }
      } else if (transfer.targets.has(ws)) {
        transfer.targets.delete(ws);
        if (transfer.targets.size === 0) {
          directTransfers.delete(id);
          send(transfer.sender, { type: "file-cancel", id, reason: "Receiver disconnected." });
        }
      }
    }
  });

  ws.on("error", (err) => {
    const tag = ws.meta ? ws.meta.room || (ws.meta.user ? `account ${formatCode(ws.meta.user)}` : "?") : "?";
    console.error(`[${tag}] ${ws.meta ? ws.meta.device : "unknown"} error: ${err.message}`);
  });
});

// Keep idle mobile connections alive and drop dead sockets.
const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 30000);

wss.on("close", () => clearInterval(heartbeat));

server.listen(PORT, HOST, () => {
  console.log(`Krane relay listening on http://${HOST}:${PORT}`);
  console.log(`WebSocket endpoint: ws://<this-machine>:${PORT}/ws`);
  console.log(`Accounts file: ${DATA_FILE}`);
});
