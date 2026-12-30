# Dane aplikacji na Androidzie

[English](android-database-storage.en.md) · [Русский](android-database-storage.md)

Ścieżki są względne wobec prywatnego katalogu aplikacji.

| Zakres | Plik i przeznaczenie |
| --- | --- |
| Urządzenie | `no_backup/device-connections/catalog.sqlite3` zawiera profile połączeń i odwołania do danych logowania. Plik `remote_credentials.sqlite3` w tym katalogu przechowuje sekrety. |
| Urządzenie | `no_backup/agent-db-role.sqlite3` zapisuje właściciela roli, przekazania, tryb pracy i rozbieżności historii. |
| Asystent | `sessions.sqlite3` przechowuje czaty, pamięć, odwołania do zasobów i uprawnienia. Osobny plik `remote_credentials.sqlite3` pod `no_backup/agents/<ID>/` jest wykorzystywany przy imporcie i migracji profilu. |
| Asystent | `llm_usage.sqlite3` rejestruje użycie modeli, a `image-dimensions.sqlite3` buforuje rozmiary obrazów. Dane terminali SSH i niektórych kanałów powstają w miarę użycia. |

Odwołanie wskazuje profil w katalogu urządzenia. Uprawnienie dotyczy operacji jednego asystenta. Katalog osobno wskazuje potrzebny sekret. Pełny transfer obejmuje migawkę profilu i przenośny podzbiór używanych połączeń. Po imporcie sprawdź prawa SSH, SMB, HTTP i poczty na urządzeniu docelowym. Replikacja SQLite i przekazanie samej roli stosują odrębne zasady i mogą zachować lokalne uprawnienia.

SoftEther, WireGuard i dynamiczny DNS są ustawieniami urządzenia. Pliki WireGuard obejmują `wireguard-client.conf` i `wireguard-listener.json` w `no_backup`. Dynamiczny DNS korzysta z preferencji `wireguard_ddns`. Członkostwo i ostatnie adresy urządzeń także znajdują się poza bazą profilu. Po potwierdzeniu usunięcia profilu aplikacja usuwa jego lokalne dane.

Zobacz [schemat SQLite](db-schema.pl.md) oraz [protokół przekazywania roli](agent-sync-protocol.md).
