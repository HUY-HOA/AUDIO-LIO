# Cloudflare deployment

- Worker: `lio-audio-signal`
- Public URL: `https://lio-audio-signal.botlio-lio.workers.dev`
- Health endpoint: `GET /health`
- Create temporary audio room: `POST /v1/rooms`
- WebSocket signalling: `/v1/rooms/{roomCode}/connect`
- Register/update device token: `POST /v1/pairings/{pairId}/devices`
- List paired devices: `GET /v1/pairings/{pairId}/devices`
- Remove one device installation: `DELETE /v1/pairings/{pairId}/devices`
- Revoke the entire pairing code: `DELETE /v1/pairings/{pairId}`
- Send incoming-call push: `POST /v1/pairings/{pairId}/invite`

## Durable Objects

The existing `ROOMS` binding uses the `Room` Durable Object class. Audio rooms use their 64-character room code as the object name. Two-device pairing uses a separate object name prefixed with `pair-` and the 32-character pair ID. The feature does not require a new Durable Object binding.

Audio rooms expire after 10 minutes while waiting for the second device. Once two peers connect, the room expiry alarm is removed; if a peer leaves, a 10-minute reconnect window is armed.

Pairing objects store a hash of the 256-bit pairing secret, up to two FCM registration tokens, device labels, update timestamps, and revocation tombstones. The API never returns FCM tokens. Removing a device also records its installation ID as revoked so that the same installation cannot re-register with the old shared code. Revoking a pairing code leaves a permanent tombstone and clears its device registrations. Invitation sends are rate limited per originating device.

Room creation requests are limited to 10 per client IP per 10-minute window. The Worker hashes the Cloudflare-provided client address before selecting a rate-limit Durable Object; raw IP values are not stored in rate-limit state. Room-creation JSON bodies are capped at 1 KiB. FCM invitations are rate limited to one per originating device every 10 seconds.

## Firebase Cloud Messaging

Before FCM invitation delivery can work, configure a Worker Secret:

- Name: `FIREBASE_SERVICE_ACCOUNT_JSON`
- Value: the complete Firebase service-account JSON for project `audio-lio`
- Required permission: permission to send Firebase Cloud Messaging HTTP v1 messages.

Never put this service-account JSON in the repository, the Android app, or `google-services.json`. Follow `docs/FCM-SETUP.md` for setup instructions.

## Optional Coturn TURN support

STUN remains the default and no TURN relay is active by default. If a coturn-compatible TURN server is available later, the Worker can issue time-limited REST credentials per room:

- Set the non-secret Worker variable `TURN_SERVER_URLS` to a comma-separated list such as `turn:turn.example.net:3478?transport=udp,turns:turn.example.net:5349?transport=tcp`.
- Add the Worker Secret `TURN_SHARED_SECRET` using the coturn `static-auth-secret` value. Use a randomly generated secret of at least 16 characters.
- The Worker creates a username with a 24-hour expiry and an HMAC-SHA1 credential. The shared secret itself is never sent to Android or Windows.
- The room stores the resulting ICE server list and includes it in the WebSocket `ready` packet so both endpoints use the same short-lived credentials.

Do not set these variables until a TURN server is available and authorized. TURN relays media and may incur bandwidth or hosting costs; this project does not enable Billing or provision a TURN server automatically.
## Network and billing

The deployed service currently acts as signalling only; it does not receive or relay audio. WebRTC attempts direct P2P using Cloudflare's public STUN service. TURN is not configured and may require paid relay bandwidth. Do not enable paid products or billing as part of this project without explicit owner approval.

The Cloudflare Free plan has quotas; requests beyond a free quota can fail. The app must present an understandable connection error rather than silently activating paid services.

## Deployment status

The two-device FCM pairing implementation is on the development branch `feature/device-pairing-fcm`. It has not been merged or deployed. The production Worker continues to run the code currently deployed in the Cloudflare account until the owner explicitly approves deployment.
