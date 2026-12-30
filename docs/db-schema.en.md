# nanobot 0.5.0 profile SQLite schema in AI-Lamp

[Русский and SQL definitions](db-schema.md) · [Polski](db-schema.pl.md)

Android ships `app/src/main/assets/sessions_template.sqlite3`. Each assistant uses its own working `sessions.sqlite3`. The table list below was checked against that template and the bundled nanobot SQLite migrations.

| Tables | Purpose |
| --- | --- |
| `sessions`, `messages`, `checkpoints`, `pending_inputs` | Session metadata, ordered JSON message records, checkpoints and pending input. |
| `history_heads`, `history_turns`, `history_entries` | Conversation history and its revision. |
| `session_archives`, `storage_meta` | Archive markers and storage metadata. `session_archives_v4` is a temporary migration table, renamed to `session_archives`. |
| `alamp_meta` | Assistant UUID (`ami_uuid`), owner UUID and creation time. |
| `memories`, `chunks`, `memories_fts`, `vec_chunks` | Memory records, chunks, FTS5 index and sqlite-vec vectors. FTS5 and sqlite-vec also manage their own backing tables. |
| `worker_state`, `embedding_errors` | Embedding worker progress and diagnostic records. |
| `remote_profiles`, `remote_groups`, `remote_profile_credentials`, `remote_profile_permissions` | Tables present in the template and used for portable or legacy resource records. |
| `remote_connection_links`, `remote_connection_grants` | Links and grants created as needed against the device catalog. |

See the [detailed SQL definitions](db-schema.md) and [device storage map](android-database-storage.en.md). Compatibility when reopening an AI-Lamp database in upstream nanobot has no published round-trip test matrix.
