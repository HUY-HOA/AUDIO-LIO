# LIO-AUDIO

Android-first private audio link project.

## Current status

This repository contains an early Android WebRTC prototype and a deployed Cloudflare signalling service. Two Android devices can create/join a temporary room and exchange WebRTC offer/answer/ICE messages. The Android package is `com.audio.lio`. Firebase Android configuration is registered for Firebase project `audio-lio`.

## Design targets

- Android first; Windows support is a later milestone.
- WebRTC for low-latency audio transport when a peer-to-peer path is available.
- A signalling service for exchanging connection offers, answers, and ICE candidates.
- STUN for NAT discovery. TURN is a separate fallback and may incur bandwidth charges; it will remain disabled until a no-cost option is verified.
- WireGuard-based private networking is a separate milestone and must not be represented as active until the Android VPN tunnel is implemented and tested.
- Firebase Cloud Messaging (FCM) is for wake-up/signalling notifications only; it is not an audio transport and does not guarantee immediate background execution.
- Android FCM client configuration is now present: `app/google-services.json`, Firebase Messaging dependency, token retrieval/storage, notification permission request, and incoming-call notification handling are wired in the app.
- Cloudflare-side token registration and FCM HTTP v1 sending are **not implemented yet**. They require a securely stored Firebase service-account credential and server endpoints; never place the service-account private key in the APK or repository.

## Build

The APK workflow is manual. It runs only when the workflow input is exactly:

`BUILD APK`

No signing credentials or service secrets belong in source control. The first milestone produces a debug APK for device testing.

## Security

This project must not store passwords, Google credentials, Firebase service-account private keys, Cloudflare API tokens, or signing keys in the repository. Use GitHub Actions Secrets or the relevant provider's secret store when those integrations are added.


## Shared visual-asset sourcing standard

This project and all AILIO apps must follow the [official asset sourcing and brand policy](https://github.com/HUY-HOA/COC-LIO/blob/main/docs/QUY_CHUAN_NGUON_TAI_SAN_HINH_ANH.md). Third-party imagery and brand assets must come from the owner's official sources and be used only within the granted permissions. Do not use unverified mirrors or AI-generated imitations of official assets.
