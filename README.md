# LIO-AUDIO

Android-first private audio link project.

## Current status

This repository now contains an early Android WebRTC prototype and a deployed Cloudflare signalling service. Two Android devices can create/join a temporary room and exchange WebRTC offer/answer/ICE messages. The audio implementation is microphone-to-microphone only at this stage; internal device-audio capture, FCM, TURN fallback, WireGuard private IP, robust reconnection, and Windows support are **not implemented yet**.

## Design targets

- Android first; Windows support is a later milestone.
- WebRTC for low-latency audio transport when a peer-to-peer path is available.
- A signalling service for exchanging connection offers, answers, and ICE candidates.
- STUN for NAT discovery. TURN is a separate fallback and may incur bandwidth charges; it will remain disabled until a no-cost option is verified.
- WireGuard-based private networking is a separate milestone and must not be represented as active until the Android VPN tunnel is implemented and tested.
- Firebase Cloud Messaging (FCM) is for wake-up/signalling notifications only; it is not an audio transport and does not guarantee immediate background execution.

## Build

The APK workflow is manual. It runs only when the workflow input is exactly:

`BUILD APK`

No signing credentials or service secrets belong in source control. The first milestone produces a debug APK for device testing.

## Security

This project must not store passwords, Google credentials, Firebase service-account private keys, Cloudflare API tokens, or signing keys in the repository. Use GitHub Actions Secrets or the relevant provider's secret store when those integrations are added.
