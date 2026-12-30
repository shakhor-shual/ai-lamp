# Сборка AI-Lamp из исходников

[English](building.md) · [Polski](building.pl.md)

## Android

Установите JDK 17, Node.js 22, `zip` и Android SDK с платформой 34. Задайте `ANDROID_HOME` или `sdk.dir` в `local.properties`. Для ARM64 нужен Python 3.12, для ARMv7 — Python 3.11.

Из корня репозитория соберите wheel памяти:

```bash
./build_wheel.sh
```

Для ARM64 установите `lief==1.0.0` в Python-окружение сборки и выполните:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

Путь к APK `app/build/outputs/apk/debug/app-debug.apk`.

Для ARMv7:

```bash
CHAQUOPY_BUILD_PYTHON="$(command -v python3.11)" ./gradlew -PaiLampAbi=armeabi-v7a :app:assembleDebug
```

Путь к APK `app/build-armv7/outputs/apk/debug/app-debug.apk`.

Для подписанных сборок см. [подготовку релиза](android-release.md) и [GitHub Actions](../.github/workflows/android-release.yml).

## Desktop

См. [документацию Desktop](../desktop/README.md) по запуску из исходников, упаковке Linux и Windows и диагностике.
