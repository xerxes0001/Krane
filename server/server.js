/*
 * Krane relay server.
 *
 * Devices join a room with a short pair code and exchange JSON messages
 * and binary file chunks. The server is deliberately dumb: it keeps a
 * room -> clients map, forwards clipboard/control messages and relays
 * binary frames to every other client in the same room.
 *
 * Endpoints:
 *   GET  /            health/status page
 *   WS   /ws?room=CODE&device=NAME&role=desktop|android
 *
 * This is an early-build relay: room codes are the only secret. Real
 * authentication and end-to-end encryption come with Google sign-in.
 */

const http = require("http");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = Number(process.env.PORT) || 5210;
const HOST = process.env.HOST || "0.0.0.0";
const MAX_ROOM_SIZE = 8;
const MAX_TEXT_LENGTH = 1024 * 1024; // 1 MB of clipboard text
const MAX_CHUNK_BYTES = 512 * 1024; // clients send 64 KiB chunks
const MAX_FILE_BYTES = 16 * 1024 * 1024 * 1024; // 16 GiB advertised cap
const ROOM_PATTERN = /^[A-Z0-9-]{3,24}$/;
const ID_PATTERN = /^[A-Za-z0-9]{16}$/;

/** @type {Map<string, Set<WebSocket>>} */
const rooms = new Map();

function roomClients(room) {
  if (!rooms.has(room)) rooms.set(room, new Set());
  return rooms.get(room);
}

function send(ws, payload) {
  if (ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(payload));
  }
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

const server = http.createServer((req, res) => {
  if (req.url === "/" || req.url === "/health") {
    const activeRooms = [...rooms.values()].filter((set) => set.size > 0).length;
    res.writeHead(200, { "Content-Type": "text/plain; charset=utf-8" });
    res.end(`Krane relay running. Rooms: ${activeRooms}\n`);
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

  if (!ROOM_PATTERN.test(room)) {
    ws.close(4000, "Invalid room code");
    return;
  }

  const clients = roomClients(room);
  if (clients.size >= MAX_ROOM_SIZE) {
    ws.close(4001, "Room is full");
    return;
  }

  ws.meta = { room, device, role };
  ws.isAlive = true;
  clients.add(ws);
  console.log(`[${room}] ${device} (${role}) joined — ${clients.size} in room`);

  send(ws, {
    type: "presence",
    message: `Joined room ${room}. ${clients.size - 1} other device(s) present.`,
  });
  presence(room, `${device} connected.`);

  ws.on("pong", () => {
    ws.isAlive = true;
  });

  ws.on("message", (data, isBinary) => {
    // Binary frames are file chunks: first 16 bytes are the transfer id.
    if (isBinary) {
      if (!ws.meta) return;
      if (data.length <= 16) return;
      broadcastBinary(ws.meta.room, data, ws);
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
        broadcast(room, { type: "clipboard", text, from: device }, ws);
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
        broadcast(room, message, ws);
        return;
      }

      case "file-accept":
      case "file-complete":
      case "file-cancel": {
        if (typeof message.id !== "string" || !ID_PATTERN.test(message.id)) {
          return send(ws, { type: "error", message: "Invalid transfer id." });
        }
        broadcast(room, message, ws);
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
    clients.delete(ws);
    console.log(`[${room}] ${device} left — ${clients.size} in room`);
    if (clients.size === 0) {
      rooms.delete(room);
    } else {
      presence(room, `${device} disconnected.`);
    }
  });

  ws.on("error", (err) => {
    console.error(`[${room}] ${device} error: ${err.message}`);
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
});
