# Firebase Cloud Messaging setup for LIO-AUDIO

This project does not use Firebase Authentication. FCM is only the push-notification transport for incoming audio-call invitations.

## Android Firebase registration

1. Create or select a Firebase project named `LIO-AUDIO`.
2. Register an Android app with package name `com.lio.audio`.
3. Download the Firebase Android configuration file and place it at `app/google-services.json`.
4. Enable Firebase Cloud Messaging for the project.
5. Do not add Google Analytics, Firebase Authentication, Firestore or Storage just for FCM.

The Gradle Google Services plugin is applied only when `app/google-services.json` exists. The FCM SDK is included in the Android module; without the config file the app can still compile, but it will not receive FCM messages.

## Current implementation

- `LioFirebaseMessagingService` stores refreshed FCM registration tokens locally.
- It handles data messages with `type=incoming_call` and a valid 64-character hexadecimal `roomCode`.
- The notification opens the app and pre-fills the room code. The user must tap Join; the app does not start microphone capture automatically from a background push.

## Not yet enabled

The Cloudflare Worker does not yet register device tokens or send FCM HTTP v1 messages. To activate server-sent pushes, the next backend stage must:

1. Add a device-pairing registry and a registration endpoint for token updates.
2. Add a Cloudflare Worker Secret containing the Firebase service-account credential (never put this credential in GitHub or the APK).
3. Implement OAuth 2.0 access-token generation and FCM HTTP v1 sending from the Worker.
4. Add authorization, rate limits, token rotation cleanup, and notification expiry.

FCM is not the audio transport. WebRTC carries audio directly when P2P succeeds. A background notification is only an invitation to open the app; Android still requires the user to accept the invitation and grant microphone permission before an audio foreground service starts.
