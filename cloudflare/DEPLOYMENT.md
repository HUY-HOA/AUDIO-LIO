# Cloudflare deployment

- Worker: `lio-audio-signal`
- Public URL: `https://lio-audio-signal.botlio-lio.workers.dev`
- Health endpoint: `GET /health`
- Create temporary pairing room: `POST /v1/rooms`
- WebSocket signalling: `/v1/rooms/{roomCode}/connect`
- Durable Object class: `Room` (SQLite-backed)
- Worker observability: enabled

This deployment is on the Cloudflare account selected for the Huyhoahaikba2 account. It uses a SQLite-backed Durable Object, which is supported on Workers Free. The Free plan enforces daily quotas; requests beyond a free quota fail rather than automatically changing the account to a paid plan.

The public worker endpoint only exchanges session signalling packets. It does not receive or relay the audio stream. The WebRTC clients use Cloudflare's public STUN service. No TURN relay, FCM credentials, Firebase project, API token, or private key has been configured yet.
