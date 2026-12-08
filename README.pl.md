# AI-Lamp

[English](README.md) · [Русский](README.ru.md)

AI-Lamp uruchamia system agentowy NanoBot 0.5.0 na telefonach i tabletach z Androidem. W głównym oknie zobaczysz standardowy interfejs NanoBot. AI-Lamp ułatwia podłączenie modelu, umożliwia rozmowy głosowe, pozwala spersonalizować rozmowę i przenieść agenta na inne urządzenie.

**[Pobierz podpisany plik APK](https://github.com/shakhor-shual/ai-lamp/releases/latest/download/AI-Lamp-arm64.apk)** · **[Dodaj do Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium%3A%2F%2Fadd%2Fhttps%3A%2F%2Fgithub.com%2Fshakhor-shual%2Fai-lamp)** · [Wydania i sumy kontrolne](https://github.com/shakhor-shual/ai-lamp/releases)

## Zrzuty ekranu

<p>
  <img src="docs/screenshots/nanobot-chat.jpg" alt="Czat NanoBot w AI-Lamp" width="260">
  <img src="docs/screenshots/ai-lamp-menu.jpg" alt="Menu boczne AI-Lamp" width="260">
</p>

## Instalacja i pierwsze uruchomienie

Potrzebujesz telefonu lub tabletu z **Androidem 7.0 (API 24) lub nowszym** i obsługą **ARM64 (`arm64-v8a`)**.

1. Pobierz i otwórz plik APK na urządzeniu. Jeśli Android poprosi o zgodę na instalowanie aplikacji z tego źródła, zezwól na to aplikacji, w której otwierasz plik.
2. Otwórz AI-Lamp i przesuń palcem po ekranie, aby przejrzeć wprowadzenie. Na ostatnim ekranie stuknij **Zacznij korzystać**.
3. Ekran konfiguracji podpowiada, jak uzyskać bezpłatny klucz OpenRouter. Wybierz dostawcę usług w chmurze lub wpisz adres lokalnego serwera. Jeśli potrzebujesz klucza API, wklej go lub zaimportuj z pliku tekstowego. Wyszukaj model w katalogu dostawcy albo wpisz jego identyfikator ręcznie, a następnie stuknij **Sprawdź i zapisz**.
4. Jeśli chcesz, podaj swoje imię, imię asystenta, preferowaną formę gramatyczną jego odpowiedzi i język rozmowy. AI-Lamp podpowie język urządzenia i użyje danych z profilu do personalizacji początkowych instrukcji NanoBot. Obsługa języka zależy od wybranego modelu.

NanoBot działa na urządzeniu z Androidem. Gdy korzystasz z modelu w chmurze, wiadomości trafiają do wybranego dostawcy. Jeśli korzystasz z modelu lokalnego, urządzenie musi mieć dostęp do serwera ze zgodnym API.

## Dwa menu

- **NanoBot** otworzysz ikoną w lewym górnym rogu głównego okna. Znajdziesz tam rozmowy i standardowe funkcje NanoBot.
- **AI-Lamp** otworzysz, przesuwając palcem w lewo od prawej krawędzi ekranu. W menu znajdziesz tryb głosowy, ustawienia agenta, ustawienia aplikacji, diagnostykę usług i informacje o aplikacji.

AI-Lamp jest dostępny po angielsku, rosyjsku, polsku, niemiecku, francusku, hiszpańsku i grecku. Język interfejsu NanoBot możesz wybrać osobno w ustawieniach NanoBot.

## Podłączone modele

Otwórz **Ustawienia agenta → Zarządzaj podłączonymi modelami**, aby dodawać presety i wybrać domyślny model czatu. Gdy dodajesz kolejny model tego samego dostawcy, możesz użyć zapisanego klucza API.

Gdy agent zgromadzi już trochę informacji, na tym samym ekranie możesz dodać model embeddingów do obsługi pamięci asocjacyjnej. W większości przypadków zalecamy `BAAI/bge-m3`. Jeśli zmienisz model po zindeksowaniu pamięci, zindeksuj ją ponownie.

## Rozmowy głosowe

Otwórz **Tryb głosowy** w menu AI-Lamp i stuknij mikrofon. Rozpoznawany tekst pojawia się na ekranie w trakcie dyktowania.

- Przesuń palcem **w górę** lub stuknij **Wyślij**, aby wysłać wiadomość.
- Przesuń palcem **w lewo**, aby usunąć ostatnie słowo, lub **w dół**, aby usunąć ostatnią rozpoznaną wypowiedź.
- Na ekranie odpowiedzi możesz przełączać się między odczytem głosowym a tekstem. Stuknij mikrofon, aby znów zacząć mówić. Przeciągnij pływający panel za uchwyt, aby umieścić przyciski w zasięgu kciuka.

Rozpoznawanie i odczytywanie mowy skonfigurujesz osobno w **Ustawieniach aplikacji**.

W **Ustawieniach aplikacji → Sterowanie trybem głosowym** można wybrać stronę mikrofonu, ustawić przezroczystość tła przycisków i zablokować bieżącą orientację ekranu na czas trybu głosowego.

## Połączenia zewnętrzne

W **Ustawieniach agenta → Połączenia zewnętrzne** można skonfigurować pocztę, udziały Windows i NAS, usługi HTTP, SSH oraz VPN SoftEther.

- **Poczta.** Podłącz kilka kont IMAP i SMTP. Agent może wyszukiwać i czytać wiadomości, wysyłać pocztę oraz przenosić wybrane wiadomości do kosza. Uprawnieniami i potwierdzeniami wysyłki lub przenoszenia grup wiadomości zarządza się w sekcji **Uprawnienia agenta**.
- **Pliki sieciowe.** AI-Lamp wykrywa udziały SMB w systemie Windows, na serwerach Samba i urządzeniach NAS. Agent może przeglądać katalogi, wyszukiwać pliki według nazwy i pobierać kopie robocze przez SMB lub SFTP. Zmienioną kopię można przesłać pod nową nazwą, zachowując oryginał.
- **Dokumenty.** Agent może odczytywać i edytować pliki Word (DOCX), Excel (XLSX) oraz PDF w swoim obszarze roboczym. W PDF można zmieniać kolejność i obrót stron oraz wypełniać obsługiwane pola formularzy.

## Przenoszenie agenta

W **Ustawieniach agenta** możesz wyeksportować agenta i zaimportować go na innym urządzeniu. Pakiet zawiera historię rozmów, profil agenta, ustawienia, prompty i pamięć. Szyfrowanie hasłem działa przy przenoszeniu przez plik lokalny lub chmurę wybraną w Androidzie. Zaszyfrowany pakiet zawiera oddzielną bazę danych uwierzytelniających połączeń zewnętrznych, w tym dane SSH, tokeny HTTP API, hasła SMB i dane VPN. Do importu na drugim urządzeniu potrzebne jest hasło eksportu. Możesz też wyeksportować zwykły plik ZIP i pominąć bazę danych uwierzytelniających. Import zastępuje dane bieżącego agenta.

Aby przenieść agenta bezpośrednio, otwórz **Ustawienia agenta → Migracje i archiwum agenta → Migracja agenta między urządzeniami**. Zezwól na transfer w bieżącej sieci na obu urządzeniach, potwierdź parowanie i wybierz kierunek transferu. Bezpośredni transfer zawiera zapisane dane uwierzytelniające połączeń i używa niezaszyfrowanego archiwum. Korzystaj z niego w zaufanej sieci.

## Aktualizacje

W sekcji **O aplikacji** można sprawdzić, czy na GitHubie pojawiła się nowsza wersja. AI-Lamp może też powiadamiać o dostępnych aktualizacjach.

## Kompilacja ze źródeł

Potrzebujesz JDK 17, Pythona 3.12, programu `zip` i Android SDK z platformą 34. Ustaw zmienną `ANDROID_HOME` lub podaj ścieżkę do SDK w pliku `local.properties`.

```bash
./build_wheel.sh
CHAQUOPY_BUILD_PYTHON="$(command -v python3.12)" ./gradlew :app:assembleDebug
```

Plik APK znajdziesz w `app/build/outputs/apk/debug/app-debug.apk`. Podpisane wersje APK powstają w [GitHub Actions](.github/workflows/android-release.yml). Schemat SQLite znajdziesz w [dokumentacji bazy danych](docs/db-schema.md).

## Licencja

Kod AI-Lamp jest udostępniany na licencji [GNU GPL v3.0](LICENSE). Dołączone komponenty zewnętrzne, w tym NanoBot i SoftEther, podlegają własnym licencjom.
