# Firebase Cloud Messaging and two-device pairing

This setup is for the owner's two Android devices. It does not create public user accounts and does not expose FCM server credentials to the Android app.

## Firebase project

- Firebase project ID: `audio-lio`
- Android application ID: `com.audio.lio`
- FCM is used only to deliver incoming-call invitations.
- WebRTC remains the audio transport. FCM does not carry microphone audio.

Enable the **Firebase Cloud Messaging API** for the same Google Cloud project. Create a service account that is permitted to send FCM messages (the Firebase Cloud Messaging Admin role is sufficient for the FCM send operation).

## Store the service-account credential in Cloudflare

1. Create/download the service-account JSON from the Firebase project's Google Cloud IAM service-account page.
2. In the Cloudflare dashboard, open the `lio-audio-signal` Worker.
3. Open **Settings → Variables and Secrets**.
4. Add a secret named exactly `FIREBASE_SERVICE_ACCOUNT_JSON`.
5. Paste the complete JSON document as the secret value and save it.
6. Do not commit this JSON to GitHub, put it in `google-services.json`, or include it in the APK.

The Worker uses this secret to create short-lived OAuth access tokens and call the FCM HTTP v1 API. The secret is never returned to Android clients.

The pairing endpoints reuse the existing `ROOMS` Durable Object binding. They create separate objects with names prefixed by `pair-`; no new Durable Object binding is required.

## Pair the owner's two phones

1. Install the same LIO-AUDIO app build on both phones.
2. On phone 1, open **Ghép đôi hai điện thoại** and tap **Tạo / sao chép mã**.
3. Transfer the full pairing code to phone 2 using a private method.
4. On phone 2, paste the code into the pairing field and tap **Lưu mã**.
5. Keep both phones online briefly so each one can register its current FCM token.

The code is 96 hexadecimal characters: a public lookup ID plus a 256-bit random secret. The app encrypts the secret at rest with Android Keystore (AES-GCM). The Worker stores only the SHA-256 hash used to verify the shared secret. The server limits each pairing group to two devices.

The Worker stores each paired device's FCM installation token, a short pseudonymous label (for example `Android-a1b2`) derived from a random local device ID, and the last token-update timestamp. It does not need the phone manufacturer or model. The Worker never returns FCM tokens from its device-list endpoint. WebRTC audio is not stored by the signalling Worker.

Treat the pairing code like a password. Anyone who obtains it can register a device if they can also supply a valid FCM token. Do not post it publicly.

## Incoming-call flow

1. On the calling phone, tap **Tạo mã kết nối**.
2. LIO-AUDIO creates a temporary WebRTC room and asks the Worker to send an FCM invitation to the other paired phone.
3. The receiving phone displays an incoming-call notification. Tapping it opens LIO-AUDIO and fills in the room code.
4. The receiving user must tap **Kết nối vào mã** and grant microphone permission where Android requests it.

The notification never starts microphone capture automatically. Android microphone access remains user initiated.

## Worker endpoints

- `POST /v1/pairings/{pairId}/devices`: register/update this phone's FCM token.
- `GET /v1/pairings/{pairId}/devices`: list paired device labels and IDs (never FCM tokens).
- `DELETE /v1/pairings/{pairId}/devices`: revoke one registered device ID.
- `DELETE /v1/pairings/{pairId}`: revoke the entire pairing code permanently; the owner can then generate a new code.
- `POST /v1/pairings/{pairId}/invite`: send a call invitation to the other registered device.

All endpoints require `Authorization: Bearer <pair-secret>` over HTTPS. Pair IDs are derived from the SHA-256 hash of the secret. The Worker checks the full hash before allowing a request. Invitations are rate limited per device.

## Current limits and remaining work

- Maximum two paired devices per pairing code.
- The Worker source change must be deployed before push invitations work.
- The Cloudflare secret `FIREBASE_SERVICE_ACCOUNT_JSON` must be configured before FCM sending works.
- FCM delivery is best effort; Android battery restrictions, notification permission, and network conditions can delay or suppress notifications.
- The receiving user still needs to accept the invitation.
- The Android app can list registered phones, revoke one installation, or revoke the whole pairing code and generate a replacement.
- Individual revocation blocks that installation ID from registering again under the same pairing code. Rotating the pairing code invalidates both phones' old credentials.
- A phone that is removed must be paired again with a newly generated code. Do not treat the shared pairing code as a multi-user identity system.
- No TURN relay is configured. Some NAT/firewall combinations may still prevent direct P2P audio.
