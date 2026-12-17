/*
 * Krane relay server.
 *
 * Devices join a room with a short pair code and exchange JSON messages.
 * The server is deliberately dumb: it keeps a room -> clients map and
 * forwards clipboard messages to every other client in the same room.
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
const ROOM_PATTERN = /^[A-Z0-9-]{3,24}$/;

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

const wss = new WebSocketServer({ server, path: "/ws", maxPayload: MAX_TEXT_LENGTH + 4096 });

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
  clients.add(ws);
  console.log(`[${room}] ${device} (${role}) joined — ${clients.size} in room`);

  send(ws, {
    type: "presence",
    message: `Joined room ${room}. ${clients.size - 1} other device(s) present.`,
  });
  presence(room, `${device} connected.`);

  ws.on("message", (data) => {
    let message;
    try {
      message = JSON.parse(data.toString());
    } catch {
      return send(ws, { type: "error", message: "Malformed JSON." });
    }

    if (message.type === "clipboard") {
      const text = typeof message.text === "string" ? message.text : "";
      if (!text) return;
      if (text.length > MAX_TEXT_LENGTH) {
        return send(ws, { type: "error", message: "Clipboard text too large." });
      }
      broadcast(room, { type: "clipboard", text, from: device }, ws);
      return;
    }

    if (message.type === "ping") {
      send(ws, { type: "pong" });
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

// Keep idle mobile connections alive.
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

wss.on("connection", (ws) => {
  ws.isAlive = true;
  ws.on("pong", () => {
    ws.isAlive = true;
  });
});

wss.on("close", () => clearInterval(heartbeat));

server.listen(PORT, HOST, () => {
  console.log(`Krane relay listening on http://${HOST}:${PORT}`);
  console.log(`WebSocket endpoint: ws://<this-machine>:${PORT}/ws`);
});
