# AI-Lamp changelog

## 2.1

### Assistants across devices

- Join trusted devices to a group with a PIN. The assistant list shows who is running locally, who is reachable remotely, and which profiles can be started.
- Open a remote assistant from the drawer or start an available profile on a selected device. When a profile needs to be copied, AI-Lamp shows transfer progress and waits for the destination gateway before opening the chat.
- Keep a local and a remote chat open and switch between them from the chat header. Remote voice chat uses speech recognition and playback on the device in your hands.

### Networking

- Reworked TCP discovery and presence checks for trusted Wi-Fi and VPN networks, with better diagnostics for listener and Wi-Fi trust changes.
- Fixed VPN connectivity issues in SoftEther and WireGuard. Configure a WireGuard server and send an individual client profile directly to a trusted device in the group. WireGuard clients can try IPv4 and IPv6 endpoints for a server hostname.
- Added dynamic DNS profiles for DuckDNS, No-IP and deSEC to keep a reachable server's hostname up to date.

### Android interface and reliability

- Reorganized **My assistants**, **App settings** and **Resources and services**. Tap the current assistant's name in the drawer to open its settings. Chat appearance and context controls are available under the assistant's quick settings.
- Improved gateway recovery and feedback when switching or transferring assistants. Stopping background mode from its notification returns the open app to its local gateway.
- Improved compatibility with older Android systems, including model connections on Android 7 and an OpenSSL library conflict on some MediaTek firmware.
- Updated the Android documentation in English, Russian and Polish.

Signed Android APKs are provided for ARM64 and ARMv7. Use the architecture of your installed Android system. The bundled nanobot version is 0.5.0.

## 2.0.1

- Fixed chat requests to llama.cpp that failed while compiling the mail tool grammar. Explicit mail UID lists now allow up to 100 entries each. The correction was verified with the llama.cpp b13002 grammar validator. [Issue #1](https://github.com/shakhor-shual/ai-lamp/issues/1)
- AI-Lamp now advertises SSH, SMB, mail, HTTP, and related file-transfer tools only when the active assistant has an applicable connection permission. This makes requests smaller and updates the tool list as permissions or the active profile change.
- Signed updates are available for both ARM64 and ARMv7. Use the same APK architecture as your current installation to update in place.

## 2.0.0

### Android downloads

- **AI-Lamp-arm64.apk** for 64-bit ARM Android.
- **AI-Lamp-armv7.apk** for 32-bit ARM Android, including compatible older phones and TV boxes.
- Both signed APKs use the same application ID, `com.ailamp.app`. Choose the APK for your Android system. The 64-bit release can update the existing signed 1.7 installation. To move profiles from the isolated ARMv7 test build, export each assistant to an archive and import it into the release app before removing the test build.
- The minimum Android version is 7.0. The text UI includes compatibility fixes for older Android WebView versions. ARMv7 devices should be tested with their installed WebView and speech recognition service.

### Assistant profiles and remote chat

- Keep several assistant profiles on one device, each with its own chat history, memory, personalization, avatar, and voice settings. Switch profiles from Assistant settings.
- Pair another AI-Lamp device over a private network using a six-digit PIN. Switch between the local chat and a selected remote device from the same chat screen.
- Use the phone's speech recognition and playback in remote voice chat. The remote assistant receives the recognized text and returns its reply. AI-Lamp temporarily pauses recognition on the receiving device while it is under remote control.
- Manage the remote profile's personalization, context window, prompts, model selection, and permissions from Assistant settings. The permissions button shows the number of pending requests. Connections and diagnostics in **Resources and services** currently run on the device displaying that screen.
- Access a headless installation through a private LAN or through the optional WireGuard tunnel. Android can also offer AI-Lamp as a Home app on compatible devices.

### Voice, setup, and runtime

- Refined dictation on older Android versions and added a continuous audio path on supported Android 13+ devices. The voice screen shows the auto-send countdown and provides quick access to dictation and display settings.
- Russian voice reaction data can be downloaded separately. The voice pipeline falls back to the full assistant reply when a reaction pack is unavailable.
- The setup wizard can import an existing profile or defer model setup. A model must be configured before the assistant can answer.
- The bundled NanoBot runtime is 0.5.0. The Android updater selects the APK for the installed build's architecture.
