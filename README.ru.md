# AI-Lamp

[English](README.md) · [Polski](README.pl.md)

AI-Lamp — приложение для запуска агентской системы [NanoBot](https://github.com/HKUDS/nanobot) на **Android, Linux и Windows**. Агент работает на вашем устройстве и подключается к выбранной локальной или облачной модели.

| Версия | Платформа | Формат |
| --- | --- | --- |
| **AI-Lamp для Android** | Android 7.0 и новее, ARM64 или ARMv7 | [Подписанные APK](https://github.com/shakhor-shual/ai-lamp/releases) |
| **AI-Lamp Desktop** | Linux x86_64 | AppImage |
| **AI-Lamp Desktop** | Windows x64 | Установщик EXE |

## Быстрый старт

1. **Android.** Выберите подписанный APK для вашей версии Android и установите его. См. [выбор APK](#android).
2. **Linux.** Сделайте `AI-Lamp-x86_64.AppImage` исполняемым и откройте его. В терминале выполните `chmod +x AI-Lamp-x86_64.AppImage`, затем `./AI-Lamp-x86_64.AppImage`. Если FUSE недоступен, запустите `./AI-Lamp-x86_64.AppImage --appimage-extract-and-run`.
3. **Windows.** Запустите установщик AI-Lamp x64 и откройте **AI-Lamp** из меню «Пуск». Приложение использует системный Microsoft Edge WebView2 Runtime.

В пакеты AI-Lamp уже входит NanoBot. Откройте приложение и подключите модель или восстановите агента через мастер первого запуска. Для готовых пакетов отдельная установка NanoBot и Python не требуется.

APK для Android доступен в [GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases). AppImage для Linux и установщик Windows собраны для тестирования. Инструкции по их сборке есть в [документации Desktop](desktop/README.md).

## Возможности

- Чат NanoBot и мастер подключения локальных и облачных моделей.
- Профиль агента, инструкции, память и история диалогов.
- Перенос агента между Android и ПК через архив или локальную сеть.
- Голосовой режим и внешние подключения на Android.

## Android

Начиная с AI-Lamp 2.0 поддерживаются Android 7.0 и новее на ARM64 и ARMv7. Выбирайте APK по разрядности установленного Android. Если процессор 64-битный, а Android 32-битный, нужен APK для ARMv7.

- `AI-Lamp-arm64.apk` для 64-битного Android на ARM.
- `AI-Lamp-armv7.apk` для 32-битного Android на ARM, в том числе на совместимых старых смартфонах и ТВ-приставках.

Установите подписанный APK и пройдите мастер первого запуска, чтобы подключить модель или восстановить существующего агента. Сборки, контрольные суммы и сведения об обновлениях доступны в [GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases). Можно также [добавить AI-Lamp в Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp).

## AI-Lamp Desktop для Linux и Windows

Десктопная версия находится в разработке. Она использует тот же чат NanoBot и собственный мастер настройки. На Linux используется Qt WebEngine, на Windows — Microsoft Edge WebView2 Runtime.

Для запуска из исходников на Linux установите Python 3.12 и `uv`, затем выполните команды из корня репозитория:

```bash
bash desktop/setup.sh
cd desktop
.venv/bin/python -m ailamp_desktop
```

Инструкции по сборке AppImage и установщика Windows, настройкам и диагностике приведены в [документации Desktop](desktop/README.md).

## Сборка Android из исходников

Понадобятся JDK 17, Python 3.12 для ARM64 или Python 3.11 для ARMv7, Node.js 22, `zip` и Android SDK с платформой 34. Задайте `ANDROID_HOME` или укажите путь к SDK в `local.properties`.

```bash
./build_wheel.sh
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

APK появится в `app/build/outputs/apk/debug/app-debug.apk`. Подписанные релизы Android собирает [GitHub Actions](.github/workflows/android-release.yml).

## Документация

- [Настройка и сборка Desktop](desktop/README.md)
- [Внешние подключения на Android](docs/remote-connections.md)
- [Схема базы SQLite](docs/db-schema.md)

## Лицензия

AI-Lamp распространяется по [GNU GPL v3.0](LICENSE). Сторонние компоненты поставляются по своим лицензиям.
