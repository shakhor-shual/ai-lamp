# Narzędzia AI-Lamp dla nanobot na Androidzie

[English](android-tools.en.md) · [Русский](android-tools.md)

Dodaj połączenie w sekcji **Zasoby i usługi → Połączenia zewnętrzne**, a następnie przyznaj uprawnienia w ustawieniach wybranego asystenta. Połączenia i dane logowania są przechowywane na urządzeniu. Po pełnym imporcie profilu sprawdź uprawnienia na urządzeniu docelowym.

| Zastosowanie | Narzędzia |
| --- | --- |
| Pamięć długoterminowa | `memory_recall`, `memory_recall_context`, `memory_sql`. Wyszukiwanie pełnotekstowe i wektorowe, kontekst wyników i ograniczony odczyt przez SQL. Wyszukiwanie wektorowe wymaga embeddingów. |
| SSH i SFTP | `ssh_list`, `ssh_list_dir`, `ssh_read_file`, `ssh_edit_file`, `ssh_exec`, `ssh_terminal`. Odczyt SFTP i wykonywanie poleceń mają osobne uprawnienia. |
| SMB i przesyłanie plików | `smb_browse`, `remote_download`, `remote_upload`. Pobieranie i wysyłanie plików zależą od uprawnień połączenia SMB lub SSH. |
| Poczta i HTTP | `mail`, `http_service`. Dostępne operacje zależą od uprawnień profilu. |
| Dokumenty | `document_file` obsługuje wspierane formaty dokumentów lokalnych. |

AI-Lamp ukrywa przed modelem schematy narzędzi połączeń, do których asystent nie ma uprawnień. Każde wywołanie nadal sprawdza uprawnienia. Profile VPN zapewniają łączność na poziomie urządzenia.

Zobacz [przechowywanie danych i uprawnień](android-database-storage.pl.md).
