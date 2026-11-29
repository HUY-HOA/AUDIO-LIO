import { DurableObject } from "cloudflare:workers";

const ROOM_TTL_MS = 10 * 60 * 1000;
const ROOM_CREATE_WINDOW_MS = 10 * 60 * 1000;
const ROOM_CREATE_LIMIT = 10;
const MAX_ROOM_CREATE_BUCKETS = 4096;
const MAX_SIGNAL_BYTES = 64 * 1024;
const ALLOWED_SIGNAL_TYPES = new Set(["offer", "answer", "ice", "restart-ice", "hangup"]);

function json(data, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(data), {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      ...extraHeaders,
    },
  });
}

async function hashClientAddress(request) {
  const address = String(request.headers.get("CF-Connecting-IP") || "").trim();
  if (!address || address.length > 128) return null;
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(address));
  return Array.from(new Uint8Array(digest), (value) => value.toString(16).padStart(2, "0")).join("");
}

function createRoomCode() {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return Array.from(bytes, (value) => value.toString(16).padStart(2, "0")).join("");
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);

    if (request.method === "OPTIONS") {
      return new Response(null, {
        status: 204,
        headers: {
          "access-control-allow-origin": "*",
          "access-control-allow-methods": "GET, POST, OPTIONS",
          "access-control-allow-headers": "Content-Type",
          "access-control-max-age": "86400",
        },
      });
    }

    if (request.method === "GET" && url.pathname === "/health") {
      return json({
        ok: true,
        service: "LIO-AUDIO signaling",
        role: "signaling-only",
        mediaRelay: false,
      });
    }

    if (request.method === "POST" && url.pathname === "/v1/rooms") {
      const clientKey = await hashClientAddress(request);
      if (!clientKey) return json({ error: "client_identity_unavailable" }, 503);

      let rateResponse;
      try {
        const limiter = env.ROOMS.getByName("__room_creation_rate_limiter_v1");
        rateResponse = await limiter.fetch("https://room.internal/rate-limit", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: JSON.stringify({ key: clientKey }),
        });
      } catch {
        return json({ error: "rate_limit_unavailable" }, 503);
      }
      if (rateResponse.status === 429) {
        return json({ error: "room_creation_rate_limited" }, 429);
      }
      if (!rateResponse.ok) {
        return json({ error: "rate_limit_unavailable" }, 503);
      }

      const roomCode = createRoomCode();
      const expiresAt = Date.now() + ROOM_TTL_MS;
      const room = env.ROOMS.getByName(roomCode);
      const initialized = await room.fetch("https://room.internal/init", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ expiresAt }),
      });

      if (!initialized.ok) {
        return json({ error: "room_initialization_failed" }, 503);
      }

      return json({
        roomCode,
        expiresAt,
        websocketPath: `/v1/rooms/${roomCode}/connect`,
        iceServers: [{ urls: ["stun:stun.cloudflare.com:3478"] }],
      }, 201, { "access-control-allow-origin": "*" });
    }

    const match = url.pathname.match(/^\/v1\/rooms\/([a-f0-9]{64})\/connect$/);
    if (match && request.method === "GET") {
      if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
        return json({ error: "websocket_upgrade_required" }, 426);
      }
      const room = env.ROOMS.getByName(match[1]);
      return room.fetch(request);
    }

    return json({ error: "not_found" }, 404);
  },
};

export class Room extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async fetch(request) {
    const url = new URL(request.url);

    if (url.pathname === "/rate-limit" && request.method === "POST") {
      let body;
      try {
        body = await request.json();
      } catch {
        return new Response("invalid_json", { status: 400 });
      }
      const key = typeof body?.key === "string" ? body.key : "";
      if (!/^[a-f0-9]{64}$/.test(key)) {
        return new Response("invalid_rate_limit_key", { status: 400 });
      }

      const now = Date.now();
      let decision;
      try {
        decision = await this.ctx.storage.transaction(async (transaction) => {
          const stored = await transaction.get("roomCreateBuckets");
          const buckets = stored && typeof stored === "object" && !Array.isArray(stored)
            ? stored
            : {};
          const cutoff = now - ROOM_CREATE_WINDOW_MS;

          for (const [storedKey, timestamps] of Object.entries(buckets)) {
            if (!/^[a-f0-9]{64}$/.test(storedKey) || !Array.isArray(timestamps)) {
              delete buckets[storedKey];
              continue;
            }
            const recent = timestamps.filter((timestamp) =>
              Number.isSafeInteger(timestamp) && timestamp > cutoff && timestamp <= now
            );
            if (recent.length > 0) buckets[storedKey] = recent;
            else delete buckets[storedKey];
          }

          const current = Array.isArray(buckets[key]) ? buckets[key] : [];
          if (current.length >= ROOM_CREATE_LIMIT) {
            await transaction.put("roomCreateBuckets", buckets);
            return "limited";
          }
          if (!buckets[key] && Object.keys(buckets).length >= MAX_ROOM_CREATE_BUCKETS) {
            await transaction.put("roomCreateBuckets", buckets);
            return "capacity";
          }

          current.push(now);
          buckets[key] = current;
          await transaction.put("roomCreateBuckets", buckets);
          return "allowed";
        });
      } catch {
        return new Response("rate_limit_storage_unavailable", { status: 503 });
      }

      if (decision === "limited") return new Response("rate_limited", { status: 429 });
      if (decision !== "allowed") return new Response("rate_limit_capacity_reached", { status: 503 });
      return new Response("ok");
    }

    if (url.pathname === "/init" && request.method === "POST") {
      const currentExpiry = await this.ctx.storage.get("expiresAt");
      if (currentExpiry) {
        return new Response("room_already_initialized", { status: 409 });
      }

      let body;
      try {
        body = await request.json();
      } catch {
        return new Response("invalid_json", { status: 400 });
      }

      if (!Number.isFinite(body.expiresAt) || body.expiresAt <= Date.now()) {
        return new Response("invalid_expiry", { status: 400 });
      }

      await this.ctx.storage.put("expiresAt", body.expiresAt);
      await this.ctx.storage.setAlarm(body.expiresAt);
      return new Response("ok");
    }

    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") {
      return new Response("websocket_upgrade_required", { status: 426 });
    }

    const expiresAt = await this.ctx.storage.get("expiresAt");
    if (!expiresAt || expiresAt <= Date.now()) {
      return new Response("room_expired_or_unknown", { status: 410 });
    }

    const activeSockets = this.ctx.getWebSockets();
    if (activeSockets.length >= 2) {
      return new Response("room_full", { status: 409 });
    }

    const role = activeSockets.length === 0 ? "offerer" : "answerer";
    const pair = new WebSocketPair();
    const client = pair[0];
    const server = pair[1];

    this.ctx.acceptWebSocket(server);
    server.serializeAttachment({ role });

    if (activeSockets.length === 1) {
      // Once both peers are connected, the signalling room must not expire
      // during a long audio session. It is re-armed after either peer leaves.
      await this.ctx.storage.deleteAlarm();
      await this.ctx.storage.delete("expiresAt");

      // Do not let the offerer send SDP/ICE before the answerer is connected.
      // This prevents early trickle ICE packets from being dropped.
      const firstPeer = activeSockets[0];
      if (firstPeer.readyState === WebSocket.OPEN) {
        firstPeer.send(JSON.stringify({ type: "peer_joined" }));
      }
    }

    server.send(JSON.stringify({ type: "ready", role, expiresAt }));
    return new Response(null, { status: 101, webSocket: client });
  }

  async webSocketMessage(socket, message) {
    if (typeof message !== "string" || new TextEncoder().encode(message).byteLength > MAX_SIGNAL_BYTES) {
      socket.close(1009, "Signal message too large or unsupported");
      return;
    }

    let packet;
    try {
      packet = JSON.parse(message);
    } catch {
      socket.close(1007, "Invalid JSON");
      return;
    }

    if (!packet || typeof packet !== "object" || !ALLOWED_SIGNAL_TYPES.has(packet.type)) {
      socket.close(1008, "Unsupported signal type");
      return;
    }

    const safePacket = JSON.stringify({
      type: packet.type,
      data: packet.data ?? null,
      sentAt: Date.now(),
    });

    for (const peer of this.ctx.getWebSockets()) {
      if (peer !== socket && peer.readyState === WebSocket.OPEN) {
        try {
          peer.send(safePacket);
        } catch {
          peer.close(1011, "Peer send failed");
        }
      }
    }
  }

  async webSocketClose(socket, code, reason) {
    try {
      socket.close(code, reason);
    } catch {
      // The socket may already be closed.
    }

    const remainingOpenSockets = this.ctx.getWebSockets()
      .filter((candidate) => candidate.readyState === WebSocket.OPEN);
    if (remainingOpenSockets.length < 2) {
      const expiresAt = Date.now() + ROOM_TTL_MS;
      await this.ctx.storage.put("expiresAt", expiresAt);
      await this.ctx.storage.setAlarm(expiresAt);
    }
  }

  async alarm() {
    for (const socket of this.ctx.getWebSockets()) {
      try {
        socket.close(4000, "Pairing room expired");
      } catch {
        // Ignore already-closed sockets.
      }
    }
    await this.ctx.storage.delete("expiresAt");
  }
}
