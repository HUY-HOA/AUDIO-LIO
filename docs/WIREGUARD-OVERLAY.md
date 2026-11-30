# Optional WireGuard private-network overlay

**Status: design only — not implemented or enabled.** The current audio transport remains WebRTC with Cloudflare WebSocket signalling. A WireGuard overlay must not be described as available until both platform integrations, peer provisioning, routing and real-device tests are complete.

## Goal

Add an optional private IP network between the owner's paired Android and Windows devices. The overlay may provide a stable private route for signalling or WebRTC ICE, but it does not replace the audio codec, WebRTC negotiation, or the need to handle NAT/firewall restrictions. Keep the existing WebRTC/STUN path available as the fallback.

## Supported embedding path

### Android

Use the official WireGuard Android tunnel library, `com.wireguard.android:tunnel`, rather than launching or requiring the separate WireGuard app. The official project documents the embeddable Maven Central library and its `GoBackend` userspace implementation:

- https://www.wireguard.com/embedding/
- https://github.com/WireGuard/wireguard-android
- https://developer.android.com/reference/android/net/VpnService

Required application work:

1. Add the pinned tunnel dependency and the required Java library desugaring configuration.
2. Declare the WireGuard `VpnService` with `android.permission.BIND_VPN_SERVICE` and the `android.net.VpnService` intent action.
3. Ask the user to approve `VpnService.prepare()` before connecting. Do not start a VPN automatically from an incoming audio-call notification.
4. Run the tunnel with a foreground notification, expose Connect/Disconnect and clear error states, and close the tunnel cleanly on `onRevoke()`, service stop or app teardown.
5. Store the WireGuard private key on-device using Android Keystore-backed storage. Do not send private keys to Cloudflare or include them in the APK.

Android permits only one active VPN connection at a time. Enabling the LIO-AUDIO overlay therefore conflicts with another VPN app or a device-managed VPN. The system also displays VPN status/notification and the user may revoke the permission. See the Android VpnService documentation above.

The WireGuard tunnel module sources identify Apache-2.0 licensing; verify the exact pinned artifact and transitive native components before distribution, and include all required notices:
- https://github.com/WireGuard/wireguard-android/blob/master/tunnel/src/main/AndroidManifest.xml
- https://github.com/WireGuard/wireguard-android/blob/master/tunnel/src/main/java/com/wireguard/android/backend/Backend.java

### Windows

Use WireGuard's official **embeddable-dll-service** path. The WireGuard project explicitly recommends this higher-level service integration over calling WireGuardNT directly. The embeddable service requires `tunnel.dll` plus `wireguard.dll`; it runs as a Windows service registered with the Service Control Manager.

- https://www.wireguard.com/embedding/
- https://git.zx2c4.com/wireguard-windows/about/embeddable-dll-service/README.md
- https://github.com/WireGuard/wireguard-windows

Required application work:

1. Add a small native Windows service host or maintained wrapper around the official embeddable tunnel service.
2. Package signed, architecture-matched WireGuard binaries and preserve their licence/notice files.
3. Install/start/stop the tunnel service through the Service Control Manager, with explicit elevation when Windows requires administrator privileges.
4. Protect the private key and configuration at rest using Windows DPAPI or an appropriate Windows credential/key store.
5. Add explicit tunnel status, failure reporting, service removal and uninstall cleanup. Do not silently change the PC's default route.

The official embeddable service instructions show service installation and execution through a service executable. A normal unprivileged WinForms process cannot silently install a system VPN service.

## Peer provisioning and network control plane

The existing 96-character audio pairing code is a bearer credential for registering the two FCM devices. It is **not** a WireGuard private key and must not be reused as one.

A separate WireGuard peer-provisioning protocol is required:

- Generate an independent WireGuard key pair on each installation. Keep the private key local; send only the public key to the control plane.
- Authenticate peer registration using the existing pairing secret over HTTPS, but keep WireGuard public-key lifecycle and device-revocation state separate from FCM tokens.
- Assign each peer a unique private tunnel address and narrowly scoped `AllowedIPs`; do not route all Internet traffic through LIO-AUDIO by default.
- Publish/update peer public keys, allowed addresses, endpoint information and optional persistent-keepalive settings atomically.
- Remove the peer configuration from the other endpoint when a device is revoked or the pairing code is rotated.
- Protect against replay, conflicting address assignment, duplicate public keys and stale peer records.

The Cloudflare Worker in this repository currently performs HTTP/WebSocket signalling only. It does not listen for or relay WireGuard UDP packets. WebRTC TURN credentials also cannot be used as a WireGuard relay. A reachable UDP endpoint, an external relay/coordination service, or a viable direct peer endpoint is still required. Some NAT/CGNAT combinations will prevent a direct path; a universally reliable relay may require hosting and bandwidth.

## Interaction with the audio path

- Keep WebRTC as the audio media layer; WireGuard is only an optional IP transport overlay.
- Prefer the private WireGuard address as an additional WebRTC ICE candidate/path only after testing on Android and Windows.
- Keep public STUN/WebRTC connectivity as fallback when the private overlay is disabled or unavailable.
- Do not send audio through the Cloudflare Worker. Do not claim WireGuard improves audio quality by itself; it changes network reachability/routing, not codec or capture performance.

## Cost and owner impact

The WireGuard software components are open source, but the overlay is not automatically a free global relay. A public UDP endpoint, relay or server may require infrastructure and bandwidth. This work must not create a paid Cloudflare resource, enable Billing, or provision a hosted VPN server without explicit owner approval.

Expected user actions at the final integration stage:

- Approve the Android VPN permission and accept that another active VPN cannot be used at the same time.
- Approve Windows service installation/elevation on the PC.
- Decide whether to provide a reachable UDP endpoint/relay if direct device-to-device WireGuard cannot establish connectivity.

## Acceptance tests before calling it complete

1. Android ↔ Windows private tunnel connects, reconnects and disconnects without leaving stale routes.
2. Private keys stay on their respective devices; only public keys and necessary peer metadata reach the control plane.
3. Revoking one paired device removes that peer on both ends; rotating the pair code invalidates old control-plane credentials.
4. No default-route/full-device VPN is enabled unless the user explicitly chooses it.
5. Existing WebRTC audio works with the tunnel enabled and falls back when it is disabled/unreachable.
6. Test Android VPN permission revocation, device sleep/reboot, Windows service restart/uninstall, NAT and CGNAT scenarios.
7. No paid infrastructure is silently enabled.

Until these acceptance tests pass, this document is a design record only and the VPN overlay remains **not implemented**.
