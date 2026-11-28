# Cloudflare deployment

- Worker: `lio-audio-signal`
- Public URL: `https://lio-audio-signal.botlio-lio.workers.dev`
- Health endpoint: `GET /health`
- Create temporary pairing room: `POST /v1/rooms`
- WebSocket signalling: `/v1/rooms/{roomCode}/connect`
- Pairing room: expires after 10 minutes while waiting for the second device; once two peers are connected, the expiry alarm is removed. If a peer leaves, a 10-minute reconnect window is armed.
- Durable Object class: `Room` (SQLite-backed)
- Worker observability: enabled

This deployment is on the Cloudflare account selected for the Huyhoahaikba2 account. It uses a SQLite-backed Durable Object, which is supported on Workers Free. The Free plan enforces daily quotas; requests beyond a free quota fail rather than automatically changing the account to a paid plan.

The public worker endpoint only exchanges session signalling packets. It does not receive or relay the audio stream. The Android client currently uses Cloudflare's public STUN service and attempts direct P2P audio. No TURN relay, FCM credentials, Firebase project, API token, or private key has been configured yet. The current Android prototype carries microphone audio, not protected internal/system audio.
