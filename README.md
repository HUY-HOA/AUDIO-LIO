# LIO-AUDIO

Android-first private audio link project.

## Current status

The main branch contains an early Android WebRTC prototype and a Cloudflare signalling service. Two Android devices can create/join a temporary room and exchange WebRTC offer/answer/ICE messages. The Android application ID is \`com.audio.lio\`; Firebase project ID is \`audio-lio\`.

The \`feature/device-pairing-fcm\` development branch adds:
- Accountless pairing for the owner's two Android devices using a random 256-bit shared secret.
- Android Keystore AES-GCM protection for the pairing secret at rest.
- Cloudflare Durable Object registration for up to two device FCM tokens.
- FCM HTTP v1 server-side invitation sending from a Cloudflare Worker Secret.
- An incoming-call notification that opens the app and pre-fills the room code; the receiving user still explicitly taps Join.

These branch changes are not live until reviewed, merged, and deployed. The FCM Worker code also requires the Cloudflare Secret \`FIREBASE_SERVICE_ACCOUNT_JSON\`.

## Design targets

- Android first; Windows support remains a later milestone.
- WebRTC for low-latency microphone audio when a peer-to-peer path is available.
- Cloudflare Worker and Durable Objects for exchanging session offers, answers, and ICE candidates only.
- STUN for NAT discovery. TURN is a separate fallback and may incur bandwidth charges; it remains disabled until a no-cost option is verified.
- WireGuard-based private networking is a separate milestone and must not be represented as active until the Android VPN tunnel is implemented and tested.
- FCM is for incoming-call invitations only; it is not an audio transport and does not guarantee immediate background execution.
- The current prototype carries microphone audio, not protected internal/system audio or PC audio.

## Build

The APK workflow is manual. It runs only when the workflow input is exactly:

\`BUILD APK\`

No signing credentials or service secrets belong in source control. The first milestone produces a debug APK for device testing.

## Security

Never store passwords, Google service-account private keys, Cloudflare API tokens, or signing keys in the repository. Use Cloudflare Worker Secrets or the relevant provider's secret store. The pairing code is sensitive and must only be transferred between the owner's devices.
