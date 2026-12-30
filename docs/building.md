# Building AI-Lamp from source

[Русский](building.ru.md) · [Polski](building.pl.md)

## Android

Install JDK 17, Node.js 22, `zip`, and the Android SDK with platform 34. Set `ANDROID_HOME` or configure `sdk.dir` in `local.properties`. Use Python 3.12 for ARM64 and Python 3.11 for ARMv7.

From the repository root, build the memory wheel:

```bash
./build_wheel.sh
```

For ARM64, install `lief==1.0.0` in the build Python environment and run:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

For ARMv7, run:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.11)" ./gradlew -PaiLampAbi=armeabi-v7a :app:assembleDebug
```

The APK is written to `app/build-armv7/outputs/apk/debug/app-debug.apk`.

See the [Android release process](android-release.md) and [GitHub Actions workflow](../.github/workflows/android-release.yml) for signed builds.

## Desktop

See the [desktop guide](../desktop/README.md) for running from source, building the Linux AppImage and Windows installer, and troubleshooting.
