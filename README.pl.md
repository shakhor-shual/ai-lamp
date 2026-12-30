# AI-Lamp — wieloplatformowe środowisko uruchomieniowe dla nanobot

[English](README.md) · [Русский](README.ru.md)

**Wieloplatformowe środowisko uruchomieniowe dla [nanobot](https://github.com/HKUDS/nanobot), oparte na wydaniach projektu źródłowego.**

Uruchamiaj asystentów na własnych urządzeniach i korzystaj z nich w jednej aplikacji. Możesz zostawić asystenta uruchomionego na tablecie i otworzyć jego czat na telefonie. W domu użyj zaufanej sieci lokalnej, a poza domem skonfigurowanego VPN.

[Pobierz AI-Lamp na Androida](https://github.com/shakhor-shual/ai-lamp/releases/latest)

<p align="center">
<a href="docs/screenshots/s1.jpg"><img src="docs/screenshots/s1.jpg" width="23%" alt="Zdalny czat z Eriką"></a>
<a href="docs/screenshots/s2.jpg"><img src="docs/screenshots/s2.jpg" width="23%" alt="Menu czatu NanoBot"></a>
<a href="docs/screenshots/s3.jpg"><img src="docs/screenshots/s3.jpg" width="23%" alt="Sterowanie sesją zdalną"></a>
<a href="docs/screenshots/s4.jpg"><img src="docs/screenshots/s4.jpg" width="23%" alt="Ustawienia aplikacji"></a>
</p>

## Co dodaje AI-Lamp

- **Asystenci na wielu urządzeniach.** Połącz zaufane urządzenia w grupę, sprawdzaj dostępność asystentów i przełączaj się między czatami lokalnymi a zdalnymi. Przenoś profile asystentów wraz z danymi przez sieć lub za pomocą archiwum.
- **Pamięć długoterminowa.** Wyszukiwanie pełnotekstowe i wektorowe pomaga asystentowi odnaleźć istotne fragmenty wcześniejszych rozmów.
- **Rozmowy głosowe i praca w tle na Androidzie.** Rozmawiaj z lokalnym lub zdalnym asystentem przez interfejs głosowy telefonu. Wybierz, czy lokalny asystent ma działać w tle, czy podczas korzystania z aplikacji.
- **Łączność prywatna.** Korzystaj z zaufanego Wi-Fi lub z obsługi WireGuard i SoftEther w AI-Lamp na Androidzie. Dynamiczny DNS pozwala używać stałej nazwy hosta dla osiągalnego serwera WireGuard po zmianie adresu.
- **Narzędzia zewnętrzne.** Skonfiguruj połączenia, takie jak SSH, SMB i poczta, oraz przyznawaj dostęp osobno każdemu asystentowi.

## Pobieranie i pierwsze uruchomienie

| Platforma | Dostępność |
| --- | --- |
| Android 7.0 lub nowszy, ARM64 i ARMv7 | [Podpisane APK na GitHub Releases](https://github.com/shakhor-shual/ai-lamp/releases) |
| Linux x86_64 | Testowe pakiety AppImage |
| Windows x64 | Testowe instalatory |

Zainstaluj `AI-Lamp-arm64.apk` dla 64-bitowego Androida lub `AI-Lamp-armv7.apk` dla 32-bitowego. Wybierz plik według architektury zainstalowanego systemu, również na urządzeniach z 64-bitowym procesorem. Otwórz AI-Lamp i w kreatorze podłącz model lokalny lub chmurowy albo przywróć profil asystenta. Gotowe pakiety zawierają nanobot i Python.

[Dodaj AI-Lamp do Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp) · [Uruchamianie wersji desktopowej](desktop/README.md)

## Upstream-first

Bazujemy na wydaniach nanobot i stosujemy poprawki dostosowane do platform, w tym poprawki zgodności WebUI ze starszymi silnikami przeglądarek. Przy aktualizacji nanobot przeglądamy te poprawki i możemy je usunąć, gdy projekt źródłowy udostępni równoważne rozwiązanie. W AI-Lamp utrzymujemy pakiety dla poszczególnych platform, integrację urządzeń, narzędzia i rozszerzenia pamięci. Chętnie przekazujemy do projektu źródłowego zmiany przydatne jego użytkownikom.

## Dokumentacja

- [Zdalne zarządzanie na Androidzie](docs/android-remote-management.md)
- [Głos i pakiety językowe](docs/voice-language-packs.md)
- [Schemat bazy SQLite](docs/db-schema.md)
- [Budowanie ze źródeł](docs/building.md) i [proces wydawania wersji na Androida](docs/android-release.md)

AI-Lamp jest dostępny na licencji [GNU GPL v3.0](LICENSE). Dziękujemy [autorom i współtwórcom nanobot](https://github.com/HKUDS/nanobot). Dołączone komponenty zewnętrzne zachowują własne licencje.
