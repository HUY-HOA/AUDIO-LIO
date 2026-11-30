import { DurableObject } from "cloudflare:workers";

const ROOM_TTL_MS = 10 * 60 * 1000;
const ROOM_CREATION_WINDOW_MS = 10 * 60 * 1000;
const MAX_ROOM_CREATIONS_PER_CLIENT = 10;
const MAX_SIGNAL_BYTES = 64 * 1024;
const ALLOWED_SIGNAL_TYPES = new Set(["offer", "answer", "ice", "restart-ice", "hangup"]);
const MAX_PAIR_BODY_BYTES = 8 * 1024;
const PAIR_ID_PATTERN = /^[a-f0-9]{32}$/;
const PAIR_SECRET_PATTERN = /^[a-f0-9]{64}$/;
const DEVICE_ID_PATTERN = /^[a-f0-9]{32}$/;
const ROOM_CODE_PATTERN = /^[a-f0-9]{64}$/;
const MAX_PAIRED_DEVICES = 2;
let cachedFcmAccessToken = null;
let cachedFcmAccessTokenExpiry = 0;

function bytesToHex(bytes) {
  return Array.from(bytes, (value) => value.toString(16).padStart(2, "0")).join("");
}

async function sha256Hex(value) {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return bytesToHex(new Uint8Array(digest));
}

function constantTimeEqual(left, right) {
  if (typeof left !== "string" || typeof right !== "string" || left.length !== right.length) return false;
  let difference = 0;
  for (let index = 0; index < left.length; index += 1) {
    difference |= left.charCodeAt(index) ^ right.charCodeAt(index);
  }
  return difference === 0;
}

async function readJsonLimited(request, maxBytes = MAX_PAIR_BODY_BYTES) {
  const declaredLength = Number(request.headers.get("content-length") || 0);
  if (declaredLength > maxBytes) throw new Error("body_too_large");

  const reader = request.body?.getReader();
  if (!reader) return {};
  const chunks = [];
  let totalBytes = 0;

  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    totalBytes += value.byteLength;
    if (totalBytes > maxBytes) {
      await reader.cancel();
      throw new Error("body_too_large");
    }
    chunks.push(value);
  }

  const bytes = new Uint8Array(totalBytes);
  let offset = 0;
  for (const chunk of chunks) {
    bytes.set(chunk, offset);
    offset += chunk.byteLength;
  }
  try {
    const parsed = JSON.parse(new TextDecoder().decode(bytes));
    if (!parsed || typeof parsed !== "object" || Array.isArray(parsed)) throw new Error("invalid_json");
    return parsed;
  } catch {
    throw new Error("invalid_json");
  }
}

function base64Url(value) {
  const bytes = new TextEncoder().encode(value);
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replaceAll("=", "").replaceAll("+", "-").replaceAll("/", "_");
}

function bytesToBase64Url(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replaceAll("=", "").replaceAll("+", "-").replaceAll("/", "_");
}

async function buildIceServers(env, roomCode) {
  const iceServers = [{ urls: "stun:stun.cloudflare.com:3478" }];
  const urls = (env.TURN_SERVER_URLS || "")
    .split(",")
    .map((value) => value.trim())
    .filter((value) => /^turns?:/i.test(value));
  const sharedSecret = env.TURN_SHARED_SECRET;

  // TURN is opt-in only. Without both settings the Worker stays on public STUN.
  if (urls.length === 0 || typeof sharedSecret !== "string" || sharedSecret.length < 16) {
    return iceServers;
  }

  const expiry = Math.floor(Date.now() / 1000) + 24 * 60 * 60;
  const username = String(expiry) + ":LIO-AUDIO-" + roomCode.slice(0, 12);
  const signingKey = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(sharedSecret),
    { name: "HMAC", hash: "SHA-1" },
    false,
    ["sign"],
  );
  const signature = await crypto.subtle.sign("HMAC", signingKey, new TextEncoder().encode(username));
  let binary = "";
  for (const byte of new Uint8Array(signature)) binary += String.fromCharCode(byte);
  const credential = btoa(binary);

  for (const url of urls) {
    iceServers.push({ urls: url, username, credential });
  }
  return iceServers;
}

async function getFcmAccessToken(serviceAccountJson) {
  if (cachedFcmAccessToken && Date.now() < cachedFcmAccessTokenExpiry) return cachedFcmAccessToken;

  let account;
  try {
    account = JSON.parse(serviceAccountJson);
  } catch {
    throw new Error("invalid_firebase_service_account_secret");
  }
  if (!account.client_email || !account.private_key || !account.project_id) {
    throw new Error("incomplete_firebase_service_account_secret");
  }

  const now = Math.floor(Date.now() / 1000);
  const header = base64Url(JSON.stringify({ alg: "RS256", typ: "JWT" }));
  const claims = base64Url(JSON.stringify({
    iss: account.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  }));
  const unsignedJwt = `${header}.${claims}`;

  const pem = account.private_key.replace(/\\n/g, "\n");
  const encodedKey = pem
    .replace("-----BEGIN PRIVATE KEY-----", "")
    .replace("-----END PRIVATE KEY-----", "")
    .replaceAll("\n", "").replaceAll("\r", "").replaceAll(" ", "").replaceAll("\t", "");
  let keyBytes;
  try {
    const binary = atob(encodedKey);
    keyBytes = Uint8Array.from(binary, (character) => character.charCodeAt(0));
  } catch {
    throw new Error("invalid_firebase_private_key");
  }

  const signingKey = await crypto.subtle.importKey(
    "pkcs8",
    keyBytes,
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const signature = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    signingKey,
    new TextEncoder().encode(unsignedJwt),
  );
  const assertion = `${unsignedJwt}.${bytesToBase64Url(new Uint8Array(signature))}`;

  const response = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion,
    }),
  });
  if (!response.ok) throw new Error("firebase_oauth_failed");

  const tokenPayload = await response.json();
  if (typeof tokenPayload.access_token !== "string" || !Number.isFinite(tokenPayload.expires_in)) {
    throw new Error("invalid_firebase_oauth_response");
  }

  cachedFcmAccessToken = tokenPayload.access_token;
  cachedFcmAccessTokenExpiry = Date.now() + Math.max(60, tokenPayload.expires_in - 60) * 1000;
  return cachedFcmAccessToken;
}

async function sendFcmInvite(env, targetToken, roomCode, callerLabel) {
  if (!env.FIREBASE_SERVICE_ACCOUNT_JSON) throw new Error("fcm_not_configured");
  const account = JSON.parse(env.FIREBASE_SERVICE_ACCOUNT_JSON);
  const accessToken = await getFcmAccessToken(env.FIREBASE_SERVICE_ACCOUNT_JSON);
  const response = await fetch(
    `https://fcm.googleapis.com/v1/projects/${encodeURIComponent(account.project_id)}/messages:send`,
    {
      method: "POST",
      headers: {
        authorization: `Bearer ${accessToken}`,
        "content-type": "application/json",
      },
      body: JSON.stringify({
        message: {
          token: targetToken,
          data: {
            type: "incoming_call",
            roomCode,
            callerLabel: callerLabel.slice(0, 48),
          },
          android: {
            priority: "HIGH",
            ttl: "60s",
          },
        },
      }),
    },
  );

  if (response.ok) return { sent: true };
  let payload = {};
  try { payload = await response.json(); } catch { /* ignore provider response parse errors */ }
  const details = payload.error?.details ?? [];
  const unregistered = details.some((detail) => detail.errorCode === "UNREGISTERED");
  return { sent: false, unregistered, status: response.status };
}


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
          "access-control-allow-methods": "GET, POST, DELETE, OPTIONS",
          "access-control-allow-headers": "Content-Type, Authorization",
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


    const pairMatch = url.pathname.match(/^\/v1\/pairings\/([a-f0-9]{32})(?:\/(devices|invite))?$/);
    if (pairMatch) {
      const pairId = pairMatch[1];
      const endpoint = pairMatch[2] || "pairing";
      let action;
      if (endpoint === "pairing") {
        if (request.method !== "DELETE") {
          return json({ error: "method_not_allowed" }, 405, { allow: "DELETE" });
        }
        action = "revoke";
      } else if (endpoint === "invite") {
        if (request.method !== "POST") {
          return json({ error: "method_not_allowed" }, 405, { allow: "POST" });
        }
        action = "invite";
      } else {
        if (!["GET", "POST", "DELETE"].includes(request.method)) {
          return json({ error: "method_not_allowed" }, 405, { allow: "GET, POST, DELETE" });
        }
        action = request.method === "GET" ? "list" : request.method === "DELETE" ? "remove" : "register";
      }

      const authorization = request.headers.get("authorization") || "";
      const secret = authorization.startsWith("Bearer ") ? authorization.slice(7).trim() : "";
      if (!PAIR_SECRET_PATTERN.test(secret)) return json({ error: "unauthorized" }, 401);
      const authHash = await sha256Hex(secret);
      if (authHash.slice(0, 32) !== pairId) return json({ error: "unauthorized" }, 401);

      let payload = {};
      if (request.method !== "GET") {
        try {
          payload = await readJsonLimited(request);
        } catch (error) {
          return json({ error: error.message === "body_too_large" ? "body_too_large" : "invalid_json" },
            error.message === "body_too_large" ? 413 : 400);
        }
      }

      const pairingObject = env.ROOMS.getByName(`pair-${pairId}`);
      return pairingObject.fetch(new Request(`https://pair.internal/pair/${action}`, {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ ...payload, authHash }),
      }));
    }

    if (request.method === "POST" && url.pathname === "/v1/rooms") {
      try {
        await readJsonLimited(request, 1024);
      } catch (error) {
        return json(
          { error: error.message === "body_too_large" ? "body_too_large" : "invalid_json" },
          error.message === "body_too_large" ? 413 : 400,
        );
      }

      const clientAddress = String(request.headers.get("CF-Connecting-IP") || "").trim();
      if (!clientAddress || clientAddress.length > 128) {
        return json({ error: "client_identity_unavailable" }, 503);
      }
      const clientHash = await sha256Hex(clientAddress);
      let limitResponse;
      try {
        const limiter = env.ROOMS.getByName("rate-" + clientHash);
        limitResponse = await limiter.fetch("https://rate.internal/consume", {
          method: "POST",
          headers: { "content-type": "application/json" },
          body: "{}",
        });
      } catch {
        return json({ error: "rate_limit_unavailable" }, 503);
      }
      if (limitResponse.status === 429) {
        const retryAfter = limitResponse.headers.get("retry-after") || "60";
        return json({ error: "room_creation_rate_limited", retryAfterSeconds: Number(retryAfter) },
          429, { "retry-after": retryAfter });
      }
      if (!limitResponse.ok) return json({ error: "rate_limit_unavailable" }, 503);

      const roomCode = createRoomCode();
      const expiresAt = Date.now() + ROOM_TTL_MS;
      const iceServers = await buildIceServers(env, roomCode);
      const room = env.ROOMS.getByName(roomCode);
      const initialized = await room.fetch("https://room.internal/init", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ expiresAt, iceServers }),
      });

      if (!initialized.ok) {
        return json({ error: "room_initialization_failed" }, 503);
      }

      return json({
        roomCode,
        expiresAt,
        websocketPath: `/v1/rooms/${roomCode}/connect`,
        iceServers,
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
    this.env = env;
    this.ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === "/consume" && request.method === "POST") {
      return this.consumeRoomCreation();
    }
    if (url.pathname.startsWith("/pair/")) return this.handlePairingRequest(request, url);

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
      const iceServers = Array.isArray(body.iceServers) ? body.iceServers : [{ urls: "stun:stun.cloudflare.com:3478" }];
      await this.ctx.storage.put("iceServers", iceServers);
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

    const iceServers = (await this.ctx.storage.get("iceServers")) ||
      [{ urls: "stun:stun.cloudflare.com:3478" }];
    server.send(JSON.stringify({ type: "ready", role, expiresAt, iceServers }));
    return new Response(null, { status: 101, webSocket: client });
  }


  async consumeRoomCreation() {
    let limited = false;
    let retryAfterSeconds = 0;

    await this.ctx.blockConcurrencyWhile(async () => {
      const now = Date.now();
      const stored = (await this.ctx.storage.get("roomCreationTimestamps")) || [];
      const recent = stored.filter((timestamp) =>
        Number.isFinite(timestamp) && now - timestamp < ROOM_CREATION_WINDOW_MS
      );

      if (recent.length >= MAX_ROOM_CREATIONS_PER_CLIENT) {
        limited = true;
        retryAfterSeconds = Math.max(
          1,
          Math.ceil((recent[0] + ROOM_CREATION_WINDOW_MS - now) / 1000),
        );
      } else {
        recent.push(now);
        await this.ctx.storage.put("roomCreationTimestamps", recent);
        await this.ctx.storage.setAlarm(recent[0] + ROOM_CREATION_WINDOW_MS);
      }
    });

    if (limited) {
      return json(
        { error: "room_creation_rate_limited", retryAfterSeconds },
        429,
        { "retry-after": String(retryAfterSeconds) },
      );
    }
    return json({ allowed: true });
  }

  async handlePairingRequest(request, url) {
    let body;
    try {
      body = await request.json();
    } catch {
      return json({ error: "invalid_internal_json" }, 400);
    }

    const authHash = typeof body.authHash === "string" ? body.authHash : "";
    if (!/^[a-f0-9]{64}$/.test(authHash)) return json({ error: "unauthorized" }, 401);

    if (url.pathname === "/pair/register") {
      const deviceId = typeof body.deviceId === "string" ? body.deviceId : "";
      const token = typeof body.fcmToken === "string" ? body.fcmToken : "";
      const label = typeof body.label === "string" ? body.label.trim().slice(0, 48) : "";
      const hasControlCharacters = [...label].some((character) => {
        const code = character.charCodeAt(0);
        return code < 32 || code === 127;
      });
      if (!DEVICE_ID_PATTERN.test(deviceId) || token.length < 20 || token.length > 4096 ||
          !label || hasControlCharacters) {
        return json({ error: "invalid_device_registration" }, 400);
      }

      let registrationError = null;
      let deviceCount = 0;
      await this.ctx.blockConcurrencyWhile(async () => {
        if (await this.ctx.storage.get("pairingRevokedAt")) {
          registrationError = "pairing_revoked";
          return;
        }
        const storedHash = await this.ctx.storage.get("pairSecretHash");
        if (!storedHash) {
          await this.ctx.storage.put("pairSecretHash", authHash);
        } else if (!constantTimeEqual(storedHash, authHash)) {
          registrationError = "unauthorized";
          return;
        }

        const revokedDeviceIds = (await this.ctx.storage.get("revokedDeviceIds")) || [];
        if (revokedDeviceIds.includes(deviceId)) {
          registrationError = "device_revoked";
          return;
        }
        const devices = (await this.ctx.storage.get("pairedDevices")) || {};
        if (!devices[deviceId] && Object.keys(devices).length >= MAX_PAIRED_DEVICES) {
          registrationError = "device_limit_reached";
          return;
        }

        devices[deviceId] = { deviceId, token, label, updatedAt: Date.now() };
        await this.ctx.storage.put("pairedDevices", devices);
        deviceCount = Object.keys(devices).length;
      });

      if (registrationError === "unauthorized") return json({ error: "unauthorized" }, 401);
      if (registrationError === "pairing_revoked") return json({ error: "pairing_revoked" }, 410);
      if (registrationError === "device_revoked") return json({ error: "device_revoked" }, 403);
      if (registrationError === "device_limit_reached") {
        return json({ error: "device_limit_reached", maxDevices: MAX_PAIRED_DEVICES }, 409);
      }
      return json({ registered: true, deviceCount });
    }

    if (url.pathname === "/pair/revoke") {
      let revokeError = null;
      await this.ctx.blockConcurrencyWhile(async () => {
        const currentHash = await this.ctx.storage.get("pairSecretHash");
        if (currentHash && !constantTimeEqual(currentHash, authHash)) {
          revokeError = "unauthorized";
          return;
        }
        if (await this.ctx.storage.get("pairingRevokedAt")) return;
        if (!currentHash) await this.ctx.storage.put("pairSecretHash", authHash);
        await this.ctx.storage.put("pairingRevokedAt", Date.now());
        await this.ctx.storage.delete("pairedDevices");
      });
      if (revokeError) return json({ error: revokeError }, 401);
      return json({ revoked: true });
    }

    const storedHash = await this.ctx.storage.get("pairSecretHash");
    if (!storedHash || !constantTimeEqual(storedHash, authHash)) {
      return json({ error: "unauthorized" }, 401);
    }
    if (await this.ctx.storage.get("pairingRevokedAt")) {
      return json({ error: "pairing_revoked" }, 410);
    }

    if (url.pathname === "/pair/list") {
      const devices = (await this.ctx.storage.get("pairedDevices")) || {};
      const safeDevices = Object.values(devices).map((device) => ({
        deviceId: device.deviceId,
        label: device.label,
        updatedAt: device.updatedAt,
      }));
      return json({ devices: safeDevices, maxDevices: MAX_PAIRED_DEVICES });
    }

    if (url.pathname === "/pair/remove") {
      const deviceId = typeof body.deviceId === "string" ? body.deviceId : "";
      if (!DEVICE_ID_PATTERN.test(deviceId)) return json({ error: "invalid_device_id" }, 400);
      let removal = { removed: false, deviceCount: 0, error: null };
      await this.ctx.blockConcurrencyWhile(async () => {
        const currentHash = await this.ctx.storage.get("pairSecretHash");
        if (!currentHash || !constantTimeEqual(currentHash, authHash)) {
          removal.error = "unauthorized";
          return;
        }
        if (await this.ctx.storage.get("pairingRevokedAt")) {
          removal.error = "pairing_revoked";
          return;
        }
        const currentDevices = (await this.ctx.storage.get("pairedDevices")) || {};
        removal.removed = Object.hasOwn(currentDevices, deviceId);
        if (removal.removed) {
          delete currentDevices[deviceId];
          await this.ctx.storage.put("pairedDevices", currentDevices);
          const revokedDeviceIds = (await this.ctx.storage.get("revokedDeviceIds")) || [];
          if (!revokedDeviceIds.includes(deviceId)) {
            revokedDeviceIds.push(deviceId);
            await this.ctx.storage.put("revokedDeviceIds", revokedDeviceIds);
          }
        }
        removal.deviceCount = Object.keys(currentDevices).length;
      });
      if (removal.error === "unauthorized") return json({ error: "unauthorized" }, 401);
      if (removal.error === "pairing_revoked") return json({ error: "pairing_revoked" }, 410);
      if (!removal.removed) return json({ error: "device_not_found" }, 404);
      return json({ removed: true, deviceCount: removal.deviceCount });
    }

    if (url.pathname === "/pair/invite") {
      const bodyDeviceId = typeof body.deviceId === "string" ? body.deviceId : "";
      const roomCode = typeof body.roomCode === "string" ? body.roomCode : "";
      if (!DEVICE_ID_PATTERN.test(bodyDeviceId) || !ROOM_CODE_PATTERN.test(roomCode)) {
        return json({ error: "invalid_invitation" }, 400);
      }

      const devices = (await this.ctx.storage.get("pairedDevices")) || {};
      const sender = devices[bodyDeviceId];
      if (!sender) return json({ error: "device_not_registered" }, 403);
      const targets = Object.values(devices).filter((device) => device.deviceId !== bodyDeviceId);
      if (targets.length === 0) return json({ error: "no_paired_peer" }, 404);
      if (!this.env.FIREBASE_SERVICE_ACCOUNT_JSON) return json({ error: "fcm_not_configured" }, 503);

      const now = Date.now();
      const lastInviteAt = await this.ctx.storage.get(`lastInviteAt:${bodyDeviceId}`) || 0;
      if (now - lastInviteAt < 10000) return json({ error: "invite_rate_limited" }, 429);
      await this.ctx.storage.put(`lastInviteAt:${bodyDeviceId}`, now);

      let sentCount = 0;
      let removedStale = false;
      for (const target of targets) {
        try {
          const result = await sendFcmInvite(
            this.env,
            target.token,
            roomCode,
            sender.label || "LIO-AUDIO",
          );
          if (result.sent) {
            sentCount += 1;
          } else if (result.unregistered) {
            delete devices[target.deviceId];
            removedStale = true;
          } else {
            return json({ error: "fcm_delivery_failed", providerStatus: result.status }, 502);
          }
        } catch (error) {
          const allowedErrors = new Set([
            "fcm_not_configured",
            "invalid_firebase_service_account_secret",
            "incomplete_firebase_service_account_secret",
            "invalid_firebase_private_key",
            "firebase_oauth_failed",
            "invalid_firebase_oauth_response",
          ]);
          return json({
            error: allowedErrors.has(error.message) ? error.message : "fcm_delivery_failed",
          }, 502);
        }
      }

      if (removedStale) await this.ctx.storage.put("pairedDevices", devices);
      if (sentCount === 0) return json({ error: "no_valid_paired_peer" }, 410);
      return json({ sent: true, recipientCount: sentCount });
    }

    return json({ error: "not_found" }, 404);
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
    if (remainingOpenSockets.length === 1) {
      // Notify the surviving peer when the other app disappears without an
      // explicit hangup packet (for example, process termination or network loss).
      try {
        remainingOpenSockets[0].send(JSON.stringify({ type: "peer_left", sentAt: Date.now() }));
      } catch {
        // The peer may be closing at the same time.
      }
    }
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
    await this.ctx.storage.delete("iceServers");

    const now = Date.now();
    const stored = (await this.ctx.storage.get("roomCreationTimestamps")) || [];
    const recent = stored.filter((timestamp) =>
      Number.isFinite(timestamp) && now - timestamp < ROOM_CREATION_WINDOW_MS
    );
    if (recent.length > 0) {
      await this.ctx.storage.put("roomCreationTimestamps", recent);
      await this.ctx.storage.setAlarm(recent[0] + ROOM_CREATION_WINDOW_MS);
    } else {
      await this.ctx.storage.delete("roomCreationTimestamps");
    }
  }
}
