# Android data storage

[Русский](android-database-storage.md) · [Polski](android-database-storage.pl.md)

Paths are relative to the app's private data directory.

| Scope | File and purpose |
| --- | --- |
| Device | `no_backup/device-connections/catalog.sqlite3` stores connection profiles and credential references. `remote_credentials.sqlite3` in the same directory stores the corresponding secrets. |
| Device | `no_backup/agent-db-role.sqlite3` records assistant ownership, handoffs, runtime roles and divergent history. |
| Assistant | `sessions.sqlite3` stores chats, memory, resource links and grants. `remote_credentials.sqlite3` under `no_backup/agents/<ID>/` is separate from the shared credential store and is used in profile import and migration. |
| Assistant | `llm_usage.sqlite3` stores model usage and `image-dimensions.sqlite3` caches image dimensions. SSH terminal state and some channel databases are created as needed. |

A resource link identifies a profile in the device catalog. A grant authorizes an operation for one assistant. The catalog resolves the required secret separately. A full profile transfer sends its SQLite snapshot and a portable subset of referenced connection data and credentials. It does not duplicate the entire device catalog. SSH, SMB, HTTP and mail permissions need review on the receiving device. SQLite replication and role-only handoff have their own rules and can preserve local grants.

SoftEther, WireGuard and dynamic DNS are managed at device level. WireGuard files include `wireguard-client.conf` and `wireguard-listener.json` in `no_backup`. Dynamic DNS uses Android preferences `wireguard_ddns`. Device membership and remembered addresses also live outside the assistant's SQLite database. Deleting a profile removes its local data after confirmation.

See the [SQLite schema](db-schema.en.md) and [handoff protocol](agent-sync-protocol.md).
