# Cloudflare signalling service

This Worker is a signalling relay only. It does not carry microphone or speaker audio.

## Endpoints

- `GET /health` — health and service role.
- `POST /v1/rooms` — creates a cryptographically random, short-lived pairing room (10 minutes).
- `GET /v1/rooms/{64-hex-code}/connect` — WebSocket signalling endpoint for two peers.

The room relays only WebRTC `offer`, `answer`, `ice`, `restart-ice`, and `hangup` packets between peers. It sends `ready` and `peer_joined` setup events, and sends `peer_left` to the surviving peer when the other signaling socket closes unexpectedly. The first peer is designated offerer, the second answerer. A third peer is rejected.

## Network behavior

The Worker returns Cloudflare's free STUN endpoint. Audio is intended to flow directly between the two clients over WebRTC. STUN cannot guarantee a direct path on every NAT/firewall. No TURN relay is enabled in this initial version, so some networks will fail to establish peer-to-peer media.

## Security and deployment notes

- Pairing codes are generated from 256 bits of cryptographic randomness.
- Rooms expire after 10 minutes.
- Signalling message size is capped at 64 KiB.
- Do not add FCM service credentials, Cloudflare API tokens, or private signing keys to this repository.
- Before public release, add Firebase App Check / device authentication and abuse controls. A pairing code is a temporary bearer secret, not a full user identity system.

## Paired-device management

- `POST /v1/pairings/{pairId}/devices` registers or refreshes a device token.
- `GET /v1/pairings/{pairId}/devices` returns pseudonymous labels and installation IDs only.
- `DELETE /v1/pairings/{pairId}/devices` revokes one registered installation ID and records a tombstone to prevent that installation from re-registering with the same code.
- `DELETE /v1/pairings/{pairId}` revokes the full pairing group; the old code remains invalid.
- All pairing routes require the 256-bit bearer secret over HTTPS. FCM tokens and the service-account private key are never returned to clients.

## Free-tier guardrails

The implementation uses a SQLite-backed Durable Object for room coordination, which is available on Workers Free. Free-tier quotas are enforced by Cloudflare; when quotas are exceeded, further requests can fail rather than silently enabling a paid plan.
