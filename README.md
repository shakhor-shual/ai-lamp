# AI-Lamp

[Русский](README.ru.md) · [Polski](README.pl.md)

AI-Lamp is an application for running the [NanoBot](https://github.com/HKUDS/nanobot) agent system on **Android, Linux, and Windows**. It runs the agent on your device and connects to a local or cloud model of your choice.

| Edition | Platform | Distribution |
| --- | --- | --- |
| **AI-Lamp for Android** | Android 7.0 or later, ARM64 | [Signed APK](https://github.com/shakhor-shual/ai-lamp/releases/latest/download/AI-Lamp-arm64.apk) |
| **AI-Lamp Desktop** | Linux x86_64 | Python or AppImage |
| **AI-Lamp Desktop** | Windows x64 | Windows installer built with Inno Setup |

## Features

- NanoBot chat interface and a guided setup for local or cloud models.
- Agent profile, prompts, memory, and chat history.
- Agent migration between Android and a PC through an archive or a local network.
- Voice conversations and external connections on Android.

## Android

Install the signed APK and follow the first-run wizard to connect a model or restore an existing agent. Releases, checksums, and update information are available on [GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases). You can also [add AI-Lamp to Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp).

## AI-Lamp Desktop for Linux and Windows

The desktop edition is in development. It uses the same NanoBot chat interface and a native setup wizard. Linux uses Qt WebEngine, and Windows uses Microsoft Edge WebView2 Runtime.

To run from source on Linux, install Python 3.12 and `uv`, then run these commands from the repository root:

```bash
bash desktop/setup.sh
cd desktop
.venv/bin/python -m ailamp_desktop
```

See the [desktop documentation](desktop/README.md) for the Linux AppImage build, Windows installer build, configuration, and troubleshooting.

## Build Android from source

You need JDK 17, Python 3.12, `zip`, and the Android SDK with platform 34. Set `ANDROID_HOME` or specify the SDK path in `local.properties`.

```bash
./build_wheel.sh
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. [GitHub Actions](.github/workflows/android-release.yml) builds signed Android releases.

## Documentation

- [Desktop configuration and packaging](desktop/README.md)
- [External connections on Android](docs/remote-connections.md)
- [SQLite database schema](docs/db-schema.md)

## License

AI-Lamp is licensed under [GNU GPL v3.0](LICENSE). Bundled third-party components have their own licenses.
