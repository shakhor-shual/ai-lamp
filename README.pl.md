# AI-Lamp

[English](README.md) · [Русский](README.ru.md)

AI-Lamp to aplikacja uruchamiająca system agentowy [NanoBot](https://github.com/HKUDS/nanobot) na **Androidzie, Linuksie i Windows**. Agent działa na urządzeniu użytkownika i łączy się z wybranym modelem lokalnym lub chmurowym.

| Wersja | Platforma | Format |
| --- | --- | --- |
| **AI-Lamp dla Androida** | Android 7.0 lub nowszy, ARM64 lub ARMv7 | [Podpisane APK](https://github.com/shakhor-shual/ai-lamp/releases) |
| **AI-Lamp Desktop** | Linux x86_64 | AppImage |
| **AI-Lamp Desktop** | Windows x64 | Instalator EXE |

## Szybki start

1. **Android.** Wybierz podpisany APK dla swojego systemu Android i go zainstaluj. Zobacz [wybór APK](#android).
2. **Linux.** Nadaj plikowi `AI-Lamp-x86_64.AppImage` uprawnienia do uruchamiania i otwórz go. W terminalu wykonaj `chmod +x AI-Lamp-x86_64.AppImage`, a potem `./AI-Lamp-x86_64.AppImage`. Na systemie bez FUSE użyj `./AI-Lamp-x86_64.AppImage --appimage-extract-and-run`.
3. **Windows.** Uruchom instalator AI-Lamp x64, a następnie otwórz **AI-Lamp** z menu Start. Aplikacja używa systemowego Microsoft Edge WebView2 Runtime.

Pakiety AI-Lamp zawierają NanoBot. Otwórz aplikację i użyj kreatora, aby podłączyć model lub przywrócić agenta. Gotowe pakiety nie wymagają osobnej instalacji NanoBot ani Pythona.

APK dla Androida znajdziesz na stronie [GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases). AppImage dla Linuksa i instalator dla Windows są obecnie kompilacjami testowymi. Instrukcje ich budowania znajdziesz w [dokumentacji Desktop](desktop/README.md).

## Funkcje

- Czat NanoBot i kreator konfiguracji modeli lokalnych i chmurowych.
- Profil agenta, instrukcje, pamięć i historia rozmów.
- Przenoszenie agenta między Androidem a komputerem przez archiwum lub sieć lokalną.
- Rozmowy głosowe i połączenia zewnętrzne na Androidzie.

## Android

Od wersji AI-Lamp 2.0 obsługiwany jest Android 7.0 lub nowszy na ARM64 i ARMv7. Wybierz APK zgodnie z architekturą zainstalowanego systemu Android. Urządzenie z procesorem 64-bitowym i 32-bitowym Androidem wymaga APK dla ARMv7.

- `AI-Lamp-arm64.apk` dla 64-bitowego Androida na ARM.
- `AI-Lamp-armv7.apk` dla 32-bitowego Androida na ARM, w tym na zgodnych starszych smartfonach i przystawkach TV.

Zainstaluj podpisany APK i uruchom kreator, aby podłączyć model lub przywrócić istniejącego agenta. Wydania, sumy kontrolne i informacje o aktualizacjach znajdziesz na stronie [GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases). Możesz także [dodać AI-Lamp do Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp).

## AI-Lamp Desktop dla Linuksa i Windows

Wersja komputerowa jest w trakcie rozwoju. Korzysta z tego samego czatu NanoBot i oferuje kreator konfiguracji. Linux używa Qt WebEngine, a Windows korzysta z Microsoft Edge WebView2 Runtime.

Aby uruchomić wersję linuksową ze źródeł, zainstaluj Python 3.12 i `uv`, a następnie wykonaj w katalogu głównym repozytorium:

```bash
bash desktop/setup.sh
cd desktop
.venv/bin/python -m ailamp_desktop
```

Instrukcje budowania AppImage i instalatora Windows, konfigurację oraz diagnostykę opisuje [dokumentacja Desktop](desktop/README.md).

## Kompilacja Androida ze źródeł

Potrzebujesz JDK 17, Pythona 3.12, Node.js 22, programu `zip` i Android SDK z platformą 34. Ustaw `ANDROID_HOME` lub podaj ścieżkę do SDK w `local.properties`.

```bash
./build_wheel.sh
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

Plik APK znajdziesz w `app/build/outputs/apk/debug/app-debug.apk`. Podpisane wydania Androida buduje [GitHub Actions](.github/workflows/android-release.yml).

## Dokumentacja

- [Konfiguracja i budowanie wersji Desktop](desktop/README.md)
- [Połączenia zewnętrzne na Androidzie](docs/remote-connections.md)
- [Schemat bazy SQLite](docs/db-schema.md)

## Licencja

AI-Lamp jest dostępny na licencji [GNU GPL v3.0](LICENSE). Dołączone komponenty innych producentów podlegają własnym licencjom.
