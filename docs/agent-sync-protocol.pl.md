# Replikacja SQLite i przekazywanie roli

[English](agent-sync-protocol.en.md) · [Русский](agent-sync-protocol.md)

Rola jest powiązana z UUID asystenta. Jej właściciel przyjmuje nowe wiadomości, uruchamia zadania cykliczne i kanały, które mogłyby wejść w konflikt. Pozostałe urządzenia mogą przechowywać kopie profilu. Zdalny czat używa działającej bramy. Przekazanie roli zmienia bramę odpowiedzialną za wykonanie zadań.

Urządzenia mogą porównać stan SQLite i przekazać samą rolę lub zsynchronizować bazę ze źródła. Jeżeli transfer przyrostowy nie przejdzie walidacji, urządzenie docelowe może pobrać pełną migawkę SQLite. Pełny import profilu jest osobną operacją. Przekazanie roli może też synchronizować obsługiwane pliki i dane logowania.

Zobacz [szczegóły protokołu](agent-sync-protocol.md) oraz [mapę danych](android-database-storage.pl.md).
