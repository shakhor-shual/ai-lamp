# Схема SQLite профиля nanobot 0.5.0 в AI-Lamp

[English](db-schema.en.md) · [Polski](db-schema.pl.md)

> Рабочий файл профиля: `sessions.sqlite3`. Шаблон Android: `app/src/main/assets/sessions_template.sqlite3`.
> Сверено с шаблоном APK и миграциями SQLite в исходниках nanobot 0.5.0.

Общие базы устройства, связи между файлами и состав сетевого переноса описаны в [обзоре хранения данных AI‑Lamp на Android](android-database-storage.md).

## Таблицы nanobot (стандартные)

Создаются автоматически в `nanobot/session/sqlite_store.py`.

| Таблица | Назначение |
|---|---|
| `sessions` | Сессии |
| `messages` | Сообщения (JSON в `record`) |
| `checkpoints` | Контрольные точки |
| `pending_inputs` | Ожидающие вводы |
| `history_heads` | Заголовки истории |
| `history_turns` | Витки истории |
| `history_entries` | Записи истории |
| `session_archives` | Архивы сессий |
| `storage_meta` | Метаданные хранилища |

`session_archives_v4` используется как временная таблица миграции: код переименовывает её в `session_archives`.

## Таблицы AI-Lamp

`remote_profiles`, `remote_groups`, `remote_profile_credentials` и `remote_profile_permissions` присутствуют в шаблоне и могут использоваться для переноса или миграции старых записей. Рабочий каталог устройства находится отдельно. `remote_connection_links` и `remote_connection_grants` создаются по мере использования подключений и связывают профиль ассистента с каталогом.

### `alamp_meta` и идентификатор пользователя

`ami_uuid` идентифицирует профиль ассистента. Ключи `user_uuid` и
`user_created_at` отражают UUID владельца установки и время его создания
в миллисекундах Unix. В чистом шаблоне эти строки пусты. AI-Lamp заполняет
их при создании профиля или запуске старой базы.

Источник идентификатора на Android — `files/user-family.json`. При импорте
архива профиль получает идентификатор принимающей установки. Сопряжённые
устройства при обмене выбирают наиболее раннюю пару
`(user_created_at, user_uuid)` и обновляют метаданные своих профилей.
IP-адрес, UUID устройства и разрешения сопряжения хранятся отдельно.

### `memories` — плоская память (диалоги)

```sql
CREATE TABLE memories (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_key TEXT NOT NULL,
    seq INTEGER NOT NULL,
    role TEXT NOT NULL,
    content TEXT,
    timestamp TEXT,
    tool_calls TEXT,
    extra TEXT DEFAULT '{}'
);
```

Индексы: `idx_memories_session`, `idx_memories_seq`, `idx_memories_role`.

### `chunks` — чанки (фрагменты диалогов)

```sql
CREATE TABLE chunks (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_key TEXT,
    message_id_from INTEGER,
    message_id_to INTEGER,
    chunk_no INTEGER DEFAULT 0,
    roles TEXT,
    ts_from TEXT,
    ts_to TEXT,
    kind TEXT,
    chunk_seq INTEGER,
    question TEXT,
    lang TEXT,
    model TEXT,
    rules_version TEXT,
    created_at TEXT DEFAULT (datetime('now')),
    updated_at TEXT DEFAULT (datetime('now')),
    UNIQUE(session_key, message_id_from, message_id_to, chunk_no, rules_version)
);
```

В текущем шаблоне `chunks` хранит метаданные и диапазоны сообщений. Старые базы могут содержать `content` и `content_raw`. Векторы хранятся в `vec_chunks`.

Индексы: `idx_chunks_session`, `idx_chunks_message_id`.

### `memories_fts` — FTS5 (полнотекстовый поиск)

```sql
CREATE VIRTUAL TABLE memories_fts USING fts5(
    content,
    tokenize='unicode61',
    content=memories,
    content_rowid=id
);
```

Автоматически синхронизируется с `memories` через триггеры:
- `memories_ai` — AFTER INSERT
- `memories_ad` — AFTER DELETE
- `memories_au` — AFTER UPDATE

Служебные таблицы FTS5: `memories_fts_config`, `memories_fts_data`, `memories_fts_docsize`, `memories_fts_idx`.

### `vec_chunks` — sqlite-vec (векторный поиск)

```sql
CREATE VIRTUAL TABLE vec_chunks USING vec0(embedding float[1024]);
```

- Размерность: 1024 float (bge-m3)
- Формат BLOB: `struct.pack('1024f', *vec)` — 4096 байт
- Поиск: `SELECT v.distance, c.id, c.kind FROM vec_chunks v JOIN chunks c ON c.id = v.rowid WHERE v.embedding MATCH ? AND k = ?`

Служебные таблицы sqlite-vec: `vec_chunks_chunks`, `vec_chunks_info`, `vec_chunks_rowids`, `vec_chunks_vector_chunks00`.

### `worker_state` — состояние воркера эмбеддинга

```sql
CREATE TABLE worker_state (
    worker_id TEXT PRIMARY KEY,
    last_processed_id INTEGER NOT NULL DEFAULT 0,
    rules_version TEXT NOT NULL DEFAULT 'v2-snake',
    last_run_at TEXT,
    stats TEXT,
    last_error TEXT
);
```

### `embedding_errors` — ошибки эмбеддинга

```sql
CREATE TABLE embedding_errors (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    message_id_from INTEGER NOT NULL,
    message_id_to INTEGER NOT NULL,
    content_hash TEXT NOT NULL,
    error_sample TEXT,
    error TEXT,
    attempts INTEGER NOT NULL DEFAULT 1,
    created_at TEXT DEFAULT (datetime('now')),
    UNIQUE(content_hash)
);
```

## Системная таблица

| Таблица | Назначение |
|---|---|
| `sqlite_sequence` | AUTOINCREMENT (стандартная SQLite) |

## Схема данных (связи)

```
memories ──→ chunks (message_id_from, message_id_to)
chunks   ──→ vec_chunks (chunks.id = vec_chunks.rowid)
memories ──→ memories_fts (memories.id = memories_fts.rowid)
```

## Процесс векторизации

1. Читаем `memories` после `worker_state.last_processed_id`
2. Фильтруем (пропускаем tool-записи, системные промпты, код)
3. Собираем чанки со скользящим окном (WINDOW_MIN=200, WINDOW_MAX=500 токенов, overlap=0.5)
4. Получаем эмбеддинги через bge-m3 (1024 dims)
5. Пишем метаданные фрагментов в `chunks` и векторы в `vec_chunks`
6. Обновляем `worker_state.last_processed_id`

Каталог устройства, ссылки профиля и отдельное хранилище секретов описаны в [схеме удалённых подключений](remote-connections.md).
