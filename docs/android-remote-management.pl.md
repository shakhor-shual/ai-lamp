# Zdalne zarządzanie na Androidzie

[English](android-remote-management.en.md) · [Русский i pełny opis API](android-remote-management.md)

1. Na urządzeniu należącym do grupy otwórz **Moi asystenci**, rozwiń sekcję grupy i wyświetl PIN dołączenia.
2. Na nowym urządzeniu wybierz **Dodaj urządzenie**, wskaż znalezione urządzenie lub wpisz adres, a następnie podaj PIN.
3. Wybierz dostępnego asystenta z menu bocznego. Zatrzymanego asystenta można uruchomić na wybranym urządzeniu. Jeżeli trzeba skopiować profil, czat otworzy się po zakończeniu transferu i uruchomieniu bramy.

Zdalny WebView ma własną sesję. Pasek u góry pozwala przełączać się między czatami i zamknąć sesję zdalną. Rozpoznawanie i odtwarzanie mowy odbywają się na urządzeniu użytkownika. Dostępność urządzenia i gotowość asystenta są sprawdzane oddzielnie.

API zarządzania działa przez serwer proxy WebUI pod `/_ailamp/api/v1`. Zaufane urządzenia uzyskują sesję administracyjną po uwierzytelnieniu. Zdalny WebUI korzysta z osobnej sesji powiązanej z aktywnym profilem. Sam dostęp do czatu w przeglądarce nie daje praw administracyjnych.

Zobacz [sieć i VPN](android-networking.pl.md) oraz [pełny opis API](android-remote-management.md#основные-операции-api).
