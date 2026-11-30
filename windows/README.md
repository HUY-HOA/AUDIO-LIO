# LIO-AUDIO Windows companion

The Windows companion is a native WinForms application targeting Windows 10 1809 or later and .NET 10.

## Current implementation

- Connects to the same Cloudflare WebSocket signalling rooms used by the Android client.
- Creates a room on the Windows side or joins a 64-character room code created on Android.
- Uses SIPSorcery WebRTC and STUN for peer connectivity.
- Captures the selected Windows output mix using NAudio 3 WASAPI loopback (with a separate selector for the Android return-audio output device).
- Sends audio to Android using Opus at 48 kHz mono.
- Receives Android microphone audio and plays it through a selectable Windows output device.
- Provides mute, create/join and hang-up controls.
- Handles explicit hang-up and unexpected peer signaling disconnects, then releases the Windows audio session.

## First use

1. Install and run the Windows desktop application.
2. Choose the Windows playback device that should receive Android audio. Choose the separate Windows source device whose system audio should be sent to Android.
3. To connect to a room created by Android, paste the room code from the Android app and choose **Tham gia mã phòng**.
4. To create a room from Windows, choose **Tạo phòng trên PC**, then copy the generated room code into the Android app.
5. Accept the microphone permission on Android and join the room.

## Route Android audio into a Windows microphone input

Windows apps generally cannot select another application's speaker output as a microphone source. To make the incoming phone audio available as a PC microphone:

1. Install a virtual audio cable such as VB-CABLE on the Windows PC.
2. In LIO-AUDIO Windows, select **CABLE Input** as the playback output.
3. In the target PC application, select **CABLE Output** as its microphone input.

LIO-AUDIO does not install or modify audio drivers. The virtual audio cable is an optional, separately installed Windows component.

## Network limitations

- The current signalling service provides STUN only; it does not relay media.
- Direct P2P can fail behind restrictive NATs or firewalls. TURN fallback is not configured.
- The Windows source currently restricts negotiated media formats to Opus and captures Windows loopback audio as 48 kHz mono PCM frames before encoding. Actual codec negotiation, device compatibility, latency and perceived quality still require end-to-end testing against the Android build on a physical Windows PC.
- Windows runtime audio and virtual-cable routing still need testing on a physical Windows PC.

## Build and Windows package

Run these commands in PowerShell:

    dotnet restore windows/LioAudio.Windows/LioAudio.Windows.csproj
    dotnet build windows/LioAudio.Windows/LioAudio.Windows.csproj -c Release
    dotnet publish windows/LioAudio.Windows/LioAudio.Windows.csproj -c Release -r win-x64 --self-contained true -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true

GitHub Actions runs the Windows build and publishes a self-contained Windows x64 artifact named `LIO-AUDIO-Windows-win-x64`. To retrieve it, open the repository's **Actions** page, select the latest **LIO-AUDIO Windows desktop build** run, and download that artifact. The current workflow retains artifacts for 14 days.

This Windows artifact does not create an Android APK. It is a CI package and still needs real Windows audio-device testing.
