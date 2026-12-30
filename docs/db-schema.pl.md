# Schemat SQLite profilu nanobot 0.5.0 w AI-Lamp

[English](db-schema.en.md) · [Русский i definicje SQL](db-schema.md)

Android zawiera szablon `app/src/main/assets/sessions_template.sqlite3`. Każdy asystent ma własny roboczy plik `sessions.sqlite3`. Tabele sprawdzono w szablonie i migracjach SQLite dołączonej wersji nanobot.

| Tabele | Przeznaczenie |
| --- | --- |
| `sessions`, `messages`, `checkpoints`, `pending_inputs` | Metadane sesji, uporządkowane rekordy JSON, punkty kontrolne i oczekujące dane wejściowe. |
| `history_heads`, `history_turns`, `history_entries` | Historia rozmów i jej rewizja. |
| `session_archives`, `storage_meta` | Znaczniki archiwizacji i metadane. `session_archives_v4` to tabela tymczasowa migracji, przemianowana na `session_archives`. |
| `alamp_meta` | UUID asystenta (`ami_uuid`), UUID właściciela i czas utworzenia. |
| `memories`, `chunks`, `memories_fts`, `vec_chunks` | Rekordy pamięci, fragmenty, indeks FTS5 i wektory sqlite-vec wraz z tabelami pomocniczymi. |
| `worker_state`, `embedding_errors` | Stan generowania embeddingów i diagnostyka. |
| `remote_profiles`, `remote_groups`, `remote_profile_credentials`, `remote_profile_permissions` | Tabele w szablonie, używane do przenośnych lub starszych zapisów połączeń. |
| `remote_connection_links`, `remote_connection_grants` | Odwołania do katalogu urządzenia i uprawnienia, tworzone w miarę użycia. |

Zobacz [szczegółowe definicje SQL](db-schema.md) i [mapę danych aplikacji](android-database-storage.pl.md). Pełna zgodność ponownego otwierania bazy AI-Lamp w upstream nanobot wymaga osobnych testów.
