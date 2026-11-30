# Cloudflare deployment

- Worker: \`lio-audio-signal\`
- Public URL: \`https://lio-audio-signal.botlio-lio.workers.dev\`
- Health endpoint: \`GET /health\`
- Create temporary audio room: \`POST /v1/rooms\`
- WebSocket signalling: \`/v1/rooms/{roomCode}/connect\`
- Pair device token: \`POST /v1/pairings/{pairId}/devices\`
- List paired devices: \`GET /v1/pairings/{pairId}/devices\`
- Send incoming-call push: \`POST /v1/pairings/{pairId}/invite\`

## Durable Objects

The existing \`ROOMS\` binding uses the \`Room\` Durable Object class. Audio rooms use their 64-character room code as the object name. Two-device pairing uses a separate object name prefixed with \`pair-\` and the 32-character pair ID. The feature does not require a new Durable Object binding.

Audio rooms expire after 10 minutes while waiting for the second device. Once two peers connect, the room expiry alarm is removed; if a peer leaves, a 10-minute reconnect window is armed.

Pairing objects store a hash of the 256-bit pairing secret, up to two FCM registration tokens, device labels, and update timestamps. The API never returns FCM tokens. Invitation sends are rate limited per originating device.

## Firebase Cloud Messaging

Before FCM invitation delivery can work, configure a Worker Secret:

- Name: \`FIREBASE_SERVICE_ACCOUNT_JSON\`
- Value: the complete Firebase service-account JSON for project \`audio-lio\`
- Required permission: permission to send Firebase Cloud Messaging HTTP v1 messages.

Never put this service-account JSON in the repository, the Android app, or \`google-services.json\`. Follow \`docs/FCM-SETUP.md\` for setup instructions.

## Network and billing

The deployed service currently acts as signalling only; it does not receive or relay audio. WebRTC attempts direct P2P using Cloudflare's public STUN service. TURN is not configured and may require paid relay bandwidth. Do not enable paid products or billing as part of this project without explicit owner approval.

The Cloudflare Free plan has quotas; requests beyond a free quota can fail. The app must present an understandable connection error rather than silently activating paid services.

## Deployment status

The two-device FCM pairing implementation is on the development branch \`feature/device-pairing-fcm\`. It has not been merged or deployed. The production Worker continues to run the code currently deployed in the Cloudflare account until the owner explicitly approves deployment.
