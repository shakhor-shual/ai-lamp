# AI-Lamp — cross-platform runtime for nanobot

[Русский](README.ru.md) · [Polski](README.pl.md)

**An upstream-first, cross-platform runtime for [nanobot](https://github.com/HKUDS/nanobot).**

Run your assistants on your own devices and reach them from one app. For example, leave an assistant running on a tablet and open its chat on your phone. Use a trusted local network at home or a configured VPN for remote access.

[Download AI-Lamp for Android](https://github.com/shakhor-shual/ai-lamp/releases/latest)

<p align="center">
<a href="docs/screenshots/s1.jpg"><img src="docs/screenshots/s1.jpg" width="23%" alt="Remote chat with Erika"></a>
<a href="docs/screenshots/s2.jpg"><img src="docs/screenshots/s2.jpg" width="23%" alt="NanoBot chat menu"></a>
<a href="docs/screenshots/s3.jpg"><img src="docs/screenshots/s3.jpg" width="23%" alt="Remote session controls"></a>
<a href="docs/screenshots/s4.jpg"><img src="docs/screenshots/s4.jpg" width="23%" alt="App settings"></a>
</p>

## What AI-Lamp adds

- **Assistants across devices.** Join trusted devices to a group, see which assistants are available, and switch between local and remote chats. Move an assistant profile and its data through an archive or over the network.
- **Long-term memory.** AI-Lamp adds full-text and vector search so an assistant can recall relevant earlier conversations.
- **Voice and background operation on Android.** Talk to a local or remote assistant using the phone's voice interface. Choose whether the local assistant runs in the background or while the app is open.
- **Private networking.** Connect through trusted Wi-Fi or use AI-Lamp's integrated WireGuard and SoftEther support. Dynamic DNS can give a reachable WireGuard server a stable hostname when its address changes.
- **External tools.** Configure connections such as SSH, SMB and email and grant access per assistant.

## Download and start

| Platform | Availability |
| --- | --- |
| Android 7.0+, ARM64 and ARMv7 | [Signed APKs on GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases) |
| Linux x86_64 | AppImage test builds |
| Windows x64 | Installer test builds |

On Android, install `AI-Lamp-arm64.apk` for a 64-bit Android system or `AI-Lamp-armv7.apk` for a 32-bit Android system. Choose by the installed Android system, including on devices with a 64-bit processor. Open AI-Lamp and use the setup wizard to connect a local or cloud model or restore an assistant profile. Ready-to-use packages include nanobot and Python.

[Add AI-Lamp to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp) · [Desktop setup](desktop/README.md)

## Upstream-first

We build on upstream nanobot releases and apply targeted patches, including WebUI compatibility changes for older browser engines. When updating nanobot, we review these patches and can drop them once an equivalent fix is available upstream. AI-Lamp maintains the platform packaging, device integration, tools and storage extensions. We welcome opportunities to contribute generally useful improvements upstream.

## Documentation

- [Remote management on Android](docs/android-remote-management.md)
- [Voice and language packs](docs/voice-language-packs.md)
- [SQLite storage schema](docs/db-schema.md)
- [Building from source](docs/building.md) and [Android release process](docs/android-release.md)

AI-Lamp is licensed under [GNU GPL v3.0](LICENSE). Thanks to the [nanobot authors and contributors](https://github.com/HKUDS/nanobot). Bundled third-party components retain their own licenses.
