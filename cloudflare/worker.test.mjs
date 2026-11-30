import assert from "node:assert/strict";
import { readFile } from "node:fs/promises";
import { Buffer } from "node:buffer";
import { test } from "node:test";

const workerSource = (await readFile(new URL("./worker.js", import.meta.url), "utf8"))
  .replace(
    'import { DurableObject } from "cloudflare:workers";',
    'class DurableObject { constructor(ctx, env) { this.ctx = ctx; this.env = env; } }\nclass WebSocketRequestResponsePair { constructor(request, response) { this.request = request; this.response = response; } }',
  );

assert.notEqual(workerSource, "");
const workerModule = await import(
  "data:text/javascript;base64," + Buffer.from(workerSource).toString("base64")
);
const worker = workerModule.default;

class MemoryStorage {
  values = new Map();

  async get(key) {
    return this.values.get(key);
  }

  async put(key, value) {
    this.values.set(key, value);
  }

  async delete(key) {
    return this.values.delete(key);
  }

  async deleteAll({ prefix }) {
    for (const key of this.values.keys()) {
      if (key.startsWith(prefix)) this.values.delete(key);
    }
  }

  async setAlarm() {}
  async deleteAlarm() {}
}

class FakeRoomsNamespace {
  objects = new Map();

  constructor({ failRateLimiter = false } = {}) {
    this.failRateLimiter = failRateLimiter;
  }

  getByName(name) {
    if (this.failRateLimiter && name.startsWith("rate-")) {
      throw new Error("simulated Durable Object outage");
    }

    let instance = this.objects.get(name);
    if (!instance) {
      const storage = new MemoryStorage();
      const ctx = {
        storage,
        blockConcurrencyWhile: (callback) => callback(),
        setWebSocketAutoResponse() {},
        getWebSockets: () => [],
        acceptWebSocket() {},
      };
      instance = new workerModule.Room(ctx, {});
      this.objects.set(name, instance);
    }

    return {
      fetch: (input, init) => instance.fetch(
        input instanceof Request ? input : new Request(input, init),
      ),
    };
  }
}

function makeEnv(options = {}) {
  const ROOMS = new FakeRoomsNamespace(options);
  return { ROOMS };
}

async function makePairIdentity(secret) {
  const digest = await crypto.subtle.digest(
    "SHA-256",
    new TextEncoder().encode(secret),
  );
  const pairId = Array.from(new Uint8Array(digest), (byte) =>
    byte.toString(16).padStart(2, "0"),
  ).join("").slice(0, 32);
  return { pairId, secret };
}

function device(deviceId, fcmToken = "f".repeat(128)) {
  return {
    deviceId,
    fcmToken,
    label: "Android-" + deviceId.slice(-4),
  };
}

async function pairingRequest(env, identity, endpoint, method, payload) {
  const body = payload === undefined ? undefined : JSON.stringify(payload);
  const request = new Request(
    "https://worker.test/v1/pairings/" + identity.pairId + endpoint,
    {
      method,
      headers: {
        Authorization: "Bearer " + identity.secret,
        ...(body === undefined ? {} : { "content-type": "application/json" }),
      },
      body,
    },
  );
  return worker.fetch(request, env);
}

async function register(env, identity, item) {
  return pairingRequest(env, identity, "/devices", "POST", item);
}

test("pairing API registers at most two devices and never returns FCM tokens", async () => {
  const env = makeEnv();
  const identity = await makePairIdentity("a".repeat(64));

  const first = await register(env, identity, device("1".repeat(32)));
  assert.equal(first.status, 200);
  assert.deepEqual(await first.json(), { registered: true, deviceCount: 1 });

  const second = await register(env, identity, device("2".repeat(32)));
  assert.equal(second.status, 200);
  assert.deepEqual(await second.json(), { registered: true, deviceCount: 2 });

  const third = await register(env, identity, device("3".repeat(32)));
  assert.equal(third.status, 409);
  assert.equal((await third.json()).error, "device_limit_reached");

  const list = await pairingRequest(env, identity, "/devices", "GET");
  assert.equal(list.status, 200);
  const payload = await list.json();
  assert.equal(payload.devices.length, 2);
  assert.deepEqual(
    payload.devices.map((item) => item.deviceId).sort(),
    ["1".repeat(32), "2".repeat(32)],
  );
  for (const item of payload.devices) {
    assert.equal(Object.hasOwn(item, "fcmToken"), false);
    assert.equal(Object.hasOwn(item, "token"), false);
  }
});

test("revoked installation cannot register again with the same pairing code", async () => {
  const env = makeEnv();
  const identity = await makePairIdentity("b".repeat(64));
  const removedId = "4".repeat(32);
  const remainingId = "5".repeat(32);

  assert.equal((await register(env, identity, device(removedId))).status, 200);
  assert.equal((await register(env, identity, device(remainingId))).status, 200);

  const removal = await pairingRequest(
    env,
    identity,
    "/devices",
    "DELETE",
    { deviceId: removedId },
  );
  assert.equal(removal.status, 200);
  assert.deepEqual(await removal.json(), { removed: true, deviceCount: 1 });

  const reRegister = await register(env, identity, device(removedId));
  assert.equal(reRegister.status, 403);
  assert.equal((await reRegister.json()).error, "device_revoked");

  const list = await pairingRequest(env, identity, "/devices", "GET");
  assert.equal(list.status, 200);
  assert.deepEqual(
    (await list.json()).devices.map((item) => item.deviceId),
    [remainingId],
  );
});

test("revoking a pairing code invalidates listing, registration and invitations", async () => {
  const env = makeEnv();
  const identity = await makePairIdentity("c".repeat(64));
  assert.equal((await register(env, identity, device("6".repeat(32)))).status, 200);

  const revoke = await pairingRequest(env, identity, "", "DELETE");
  assert.equal(revoke.status, 200);
  assert.deepEqual(await revoke.json(), { revoked: true });

  const list = await pairingRequest(env, identity, "/devices", "GET");
  assert.equal(list.status, 410);
  assert.equal((await list.json()).error, "pairing_revoked");

  const add = await register(env, identity, device("7".repeat(32)));
  assert.equal(add.status, 410);
  assert.equal((await add.json()).error, "pairing_revoked");
});

test("pairing endpoints reject invalid bearer secrets and unsupported methods", async () => {
  const env = makeEnv();
  const identity = await makePairIdentity("d".repeat(64));

  const invalidAuth = new Request(
    "https://worker.test/v1/pairings/" + identity.pairId + "/devices",
    { method: "GET", headers: { Authorization: "Bearer " + "e".repeat(64) } },
  );
  assert.equal((await worker.fetch(invalidAuth, env)).status, 401);

  const unsupported = await pairingRequest(env, identity, "/invite", "GET");
  assert.equal(unsupported.status, 405);
});

test("room creation rate limit allows ten rooms then rejects the eleventh", async () => {
  const env = makeEnv();
  const createRoom = () =>
    worker.fetch(
      new Request("https://worker.test/v1/rooms", {
        method: "POST",
        headers: {
          "content-type": "application/json",
          "CF-Connecting-IP": "203.0.113.12",
        },
        body: "{}",
      }),
      env,
    );

  for (let index = 0; index < 10; index += 1) {
    const response = await createRoom();
    assert.equal(response.status, 201, "room " + (index + 1) + " should be allowed");
  }

  const blocked = await createRoom();
  assert.equal(blocked.status, 429);
  assert.equal((await blocked.json()).error, "room_creation_rate_limited");
});

test("room creation fails closed when client IP or rate-limit service is unavailable", async () => {
  const noIpResponse = await worker.fetch(
    new Request("https://worker.test/v1/rooms", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: "{}",
    }),
    makeEnv(),
  );
  assert.equal(noIpResponse.status, 503);
  assert.equal((await noIpResponse.json()).error, "client_identity_unavailable");

  const limiterFailureResponse = await worker.fetch(
    new Request("https://worker.test/v1/rooms", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "CF-Connecting-IP": "203.0.113.13",
      },
      body: "{}",
    }),
    makeEnv({ failRateLimiter: true }),
  );
  assert.equal(limiterFailureResponse.status, 503);
  assert.equal((await limiterFailureResponse.json()).error, "rate_limit_unavailable");
});

test("room creation rejects malformed and oversized JSON bodies", async () => {
  const env = makeEnv();
  const malformed = await worker.fetch(
    new Request("https://worker.test/v1/rooms", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "CF-Connecting-IP": "203.0.113.14",
      },
      body: "{not-json}",
    }),
    env,
  );
  assert.equal(malformed.status, 400);

  const oversized = await worker.fetch(
    new Request("https://worker.test/v1/rooms", {
      method: "POST",
      headers: {
        "content-type": "application/json",
        "CF-Connecting-IP": "203.0.113.14",
      },
      body: JSON.stringify({ data: "x".repeat(2048) }),
    }),
    env,
  );
  assert.equal(oversized.status, 413);
});

test("invitation fails explicitly when FCM credentials are not configured", async () => {
  const env = makeEnv();
  const identity = await makePairIdentity("e".repeat(64));
  const senderId = "8".repeat(32);
  const targetId = "9".repeat(32);

  assert.equal((await register(env, identity, device(senderId))).status, 200);
  assert.equal((await register(env, identity, device(targetId))).status, 200);

  const invite = await pairingRequest(env, identity, "/invite", "POST", {
    deviceId: senderId,
    roomCode: "a".repeat(64),
  });
  assert.equal(invite.status, 503);
  assert.equal((await invite.json()).error, "fcm_not_configured");

  const unknownSender = await pairingRequest(env, identity, "/invite", "POST", {
    deviceId: "b".repeat(32),
    roomCode: "c".repeat(64),
  });
  assert.equal(unknownSender.status, 403);
  assert.equal((await unknownSender.json()).error, "device_not_registered");
});

test("closing one peer notifies the remaining signaling socket", async () => {
  const sentPackets = [];
  const survivor = {
    readyState: 1,
    send: (packet) => sentPackets.push(packet),
    close() {},
  };
  const closedSocket = {
    readyState: 3,
    close() {},
  };
  const storage = new MemoryStorage();
  const ctx = {
    storage,
    blockConcurrencyWhile: (callback) => callback(),
    setWebSocketAutoResponse() {},
    getWebSockets: () => [survivor],
    acceptWebSocket() {},
  };
  const room = new workerModule.Room(ctx, {});

  await room.webSocketClose(closedSocket, 1006, "unexpected disconnect");

  assert.equal(sentPackets.length, 1);
  const packet = JSON.parse(sentPackets[0]);
  assert.equal(packet.type, "peer_left");
  assert.equal(Number.isFinite(packet.sentAt), true);
  assert.equal(Number.isFinite(await storage.get("expiresAt")), true);
});
