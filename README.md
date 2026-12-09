# AI-Lamp

[Русский](README.ru.md) · [Polski](README.pl.md)

AI-Lamp runs the NanoBot 0.5.0 agent system on Android, Linux, and Windows. All three use the NanoBot chat interface. AI-Lamp adds its own setup wizard, settings, service diagnostics, and agent transfer. Android also includes voice conversations.

**[Download the signed APK](https://github.com/shakhor-shual/ai-lamp/releases/latest/download/AI-Lamp-arm64.apk)** · **[Add to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp)** · [Releases and checksums](https://github.com/shakhor-shual/ai-lamp/releases)

## Screenshots

<p>
  <img src="docs/screenshots/nanobot-chat.jpg" alt="NanoBot chat in AI-Lamp" width="260">
  <img src="docs/screenshots/ai-lamp-menu.jpg" alt="AI-Lamp side menu" width="260">
</p>

## Installation and first launch

You need a phone or tablet running **Android 7.0 (API 24) or later** with **ARM64 (`arm64-v8a`)** support.

1. Download and open the APK on Android. If Android asks for permission to install from this source, allow it for the app you used to open the file.
2. Open AI-Lamp and swipe through the introduction. On the last page, tap **Start setup**.
3. The setup screen offers help getting a free OpenRouter key. Choose a cloud provider or enter the address of a local server. If you need an API key, paste it or import it from a text file. Search the provider's model catalog or enter a model ID manually, then tap **Check and save**.
4. Optionally enter your name, the assistant's name, its preferred grammatical form, and a conversation language. AI-Lamp suggests your device language and uses the profile to personalize NanoBot's starting prompts. Language support depends on the model you choose.

NanoBot runs on your Android device. When you use a cloud model, messages go to the selected provider. For a local model, your device needs to be able to reach a server with a compatible API.

## AI-Lamp Desktop for Linux and Windows

AI-Lamp Desktop is in development. It uses the same NanoBot WebUI as Android and adds a right-hand AI-Lamp menu. Use the AI-Lamp icon on the right to open agent settings, app preferences, and service diagnostics. NanoBot's own menu is in the upper-left corner.

On first launch, the desktop wizard opens in the main window. It introduces NanoBot and the AI-Lamp menu, offers help getting an OpenRouter API key, and guides you through choosing a provider and model. You can paste a key or import it from a text file, search the provider's catalog or enter a model ID manually, check the connection, and personalize the assistant. To set up the model later, open **Agent settings → Connect a model**.

To try the Linux version from a checkout, install Python 3.12 and `uv`, then run:

```bash
bash desktop/setup.sh
cd desktop
.venv/bin/python -m ailamp_desktop
```

Linux uses Qt WebEngine and Windows uses the system Microsoft Edge WebView2 Runtime. See the [Desktop README](desktop/README.md) for settings, troubleshooting, and build instructions.

## Two menus

- **NanoBot** opens from the icon in the upper-left corner of the main window. It contains your chats and the standard NanoBot controls.
- **AI-Lamp** opens when you swipe left from the right edge of the screen. It contains Voice mode, Agent settings, App settings, Service diagnostics, and About.

AI-Lamp is available in English, Russian, Polish, German, French, Spanish, and Greek. You can choose the language of the NanoBot interface separately in NanoBot's settings.

## Connected models

Open **Agent settings → Manage connected models** to add model presets and choose the default chat model. When adding a model for the same provider, you can reuse its saved API key.

You can also add an embedding model for associative memory in this screen after your agent has accumulated information. We recommend `BAAI/bge-m3` for most setups. If you change the model for memory that has already been indexed, reindex that memory.

## Voice conversations

Open **Voice mode** from the AI-Lamp menu and tap the microphone. Your words appear on screen as you dictate.

- Swipe **up** or tap Send to send the message.
- Swipe **left** to delete the last word or **down** to remove the last recognized phrase.
- On the reply screen, switch between speech playback and text. Tap the microphone to start your next turn. Drag the floating controls by their handle to bring the buttons within reach of your thumb.

Speech recognition and playback are configured separately under **App settings**.

In **App settings → Voice mode controls**, choose the microphone side, adjust the dock background transparency, or lock the current orientation while voice mode is open.

## External connections

Open **Agent settings → External connections** to set up mail accounts, Windows and NAS shares, HTTP services, SSH, or SoftEther VPN.

- **Mail.** Connect multiple IMAP and SMTP accounts. The agent can search and read messages, send mail, and move selected messages to Trash. Manage permissions and review confirmations for sending and batch trash actions under **Agent permissions**.
- **Network files.** Discover SMB shares on Windows, Samba, and NAS devices. The agent can browse folders, find files by name, and download workspace copies over SMB or SFTP. Edited copies can be uploaded under a new name to preserve the original.
- **Documents.** The agent can inspect Word (DOCX), Excel (XLSX), and PDF files in its workspace. It can change text or spreadsheet cells, rearrange or rotate PDF pages, and fill supported PDF form fields.

## Transfer an agent

In **Agent settings**, you can export an agent and import it on another device. The bundle includes chat history, the agent profile, settings, prompts, and memory. Password-encrypted transfer works with both local files and cloud storage selected through Android. Encrypted exports include the separate credential database used for external connections, including saved SSH credentials, HTTP API tokens, SMB passwords, and VPN credentials. Use the export password when importing on the other device. Unencrypted ZIP export is also available and can omit the credential database. Import replaces the current agent data.

For direct transfer, open **Agent settings → Agent migration and archive → Migrate agent between devices** on two devices. Allow the current Wi-Fi network on each device, pair them with confirmation, then send or receive the agent. Direct Wi-Fi transfer includes saved connection credentials and uses an unencrypted archive. Use it on a trusted network.

On Linux and Windows, **Agent settings** also offers archive import, export, and **Transfer over local network**. You can migrate an agent between a PC and Android in either direction. For direct discovery, connect the devices to the same IPv4 subnet. The PC can use Ethernet or Wi-Fi. Allow the current Wi-Fi network in AI-Lamp on each wireless device, then confirm pairing and receipt.

## Updates

Open **About** to check GitHub for a newer version. AI-Lamp can also notify you when an update is available.

## Build from source

You'll need JDK 17, Python 3.12, `zip`, and the Android SDK with platform 34. Set `ANDROID_HOME` or specify the SDK path in `local.properties`.

```bash
./build_wheel.sh
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Signed release APKs are built by [GitHub Actions](.github/workflows/android-release.yml). See the [database documentation](docs/db-schema.md) for the SQLite schema.

## License

AI-Lamp code is licensed under [GNU GPL v3.0](LICENSE). Bundled third-party components, including NanoBot and SoftEther, are subject to their own licenses.
