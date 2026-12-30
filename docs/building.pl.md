# Budowanie AI-Lamp ze źródeł

[English](building.md) · [Русский](building.ru.md)

## Android

Zainstaluj JDK 17, Node.js 22, `zip` i Android SDK z platformą 34. Ustaw `ANDROID_HOME` lub `sdk.dir` w `local.properties`. Użyj Pythona 3.12 dla ARM64 i 3.11 dla ARMv7.

W katalogu głównym repozytorium zbuduj pakiet pamięci:

```bash
./build_wheel.sh
```

Dla ARM64 zainstaluj `lief==1.0.0` w środowisku Pythona używanym do budowania:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

Ścieżka APK `app/build/outputs/apk/debug/app-debug.apk`.

Dla ARMv7:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.11)" ./gradlew -PaiLampAbi=armeabi-v7a :app:assembleDebug
```

Ścieżka APK `app/build-armv7/outputs/apk/debug/app-debug.apk`.

Podpisywanie opisano w [procedurze wydawania](android-release.pl.md) i konfiguracji [GitHub Actions](../.github/workflows/android-release.yml).

## Desktop

Zobacz [instrukcję dla wersji desktopowej](../desktop/README.md), aby uruchomić kod źródłowy, zbudować pakiety dla Linuksa i Windows lub rozwiązać problemy.
