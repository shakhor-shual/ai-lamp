# Инструкция по перестроению чанков (rebuild)

> Если твой векторный поиск перестал находить то, что должен — или ты подозреваешь, что часть записей не зача́нковалась — вот как проверить и починить.

---

## Какой воркер выбрать?

У нас **два** воркера. Они не конфликтуют — пишут с разными `rules_version`:

| Версия | Файл | Архитектура | Для кого |
|--------|------|-------------|----------|
| **v1** | `worker.py` | Каждое сообщение — отдельно | Текущий, стабильный. Работает сейчас |
| **v2** | `worker-v2.py` | «Змея» — склейка в поток сессии, скользящее окно, 50% перекрытие | Новый, тестовый. Только по указанию Волка |

**v2 использует:** `rules_version=v2-snake`, `worker_id=raw-v2` — чанки пишутся в ту же таблицу `chunks`, но не пересекаются с v1 по UNIQUE-ключу.

**Если не знаешь, какой брать — бери v1.**

---

## 1. Проверка: всё ли в порядке?

### 1.1. Сколько всего memories (длинных user/assistant)?
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -tAc "SELECT count(*) FROM твоя.memories WHERE role IN ('user','assistant') AND length(content) > 30;"
```

### 1.2. Сколько chunks (по каждой версии)?
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -c "SELECT rules_version, count(*) FROM твоя.chunks GROUP BY rules_version ORDER BY rules_version;"
```

**Норма:** с v1 должно быть примерно столько же, сколько длинных записей.

### 1.3. Есть ли незаэмбедченные чанки?
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -tAc "SELECT count(*) FROM твоя.chunks WHERE embedding IS NULL;"
```
Должно быть `0`.

### 1.4. Какая последняя обработанная позиция?
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -tAc "SELECT last_processed_id, worker_id, rules_version FROM твоя.worker_state;"
```
Если `last_processed_id` меньше, чем `max(id) FROM твоя.memories` — воркер не дошёл до конца.

---

## 2. Когда нужен rebuild

- чанков **заметно меньше**, чем длинных записей
- при инкрементальном проходе `--once` воркер показывает `read: 0` или `filtered: все`, хотя новые записи есть
- после катастрофы, потери данных или ручного вмешательства в таблицу memories
- **крайнее средство** — после проверки, что инкрементальный проход безнадёжно застрял

---

## 3. Как сделать rebuild

### Шаг 1. Зайти в общую папку воркера
```bash
cd /home/ubuntu/FAMILY/shared/embeddingworker
```

### Шаг 2. Выбрать воркер и запустить

#### Вариант А: v1 (текущий, стабильный)
```bash
PGSCHEMA=твоя PGUSER=твоя_user PGPASSWORD=твоя_2026_trust \
  PGHOST=localhost PGPORT=5432 PGDB=family_sessions \
  EMBEDURLS="http://127.0.0.1:8788" \
  python3 worker.py rebuild
```

#### Вариант Б: v2 (змея/FIFO, новый)
```bash
PGSCHEMA=твоя PGUSER=твоя_user PGPASSWORD=твоя_2026_trust \
  PGHOST=localhost PGPORT=5432 PGDB=family_sessions \
  EMBEDURLS="http://127.0.0.1:8788" \
  python3 worker-v2.py rebuild
```

### Пример для Лиссы (v1):
```bash
PGSCHEMA=lissa PGUSER=lissa_user PGPASSWORD=lissa_2026_trust \
  PGHOST=localhost PGPORT=5432 PGDB=family_sessions \
  EMBEDURLS="http://127.0.0.1:8788" \
  python3 /home/ubuntu/FAMILY/shared/embeddingworker/worker.py rebuild
```

### Пример для Лиссы (v2):
```bash
PGSCHEMA=lissa PGUSER=lissa_user PGPASSWORD=lissa_2026_trust \
  PGHOST=localhost PGPORT=5432 PGDB=family_sessions \
  EMBEDURLS="http://127.0.0.1:8788" \
  python3 /home/ubuntu/FAMILY/shared/embeddingworker/worker-v2.py rebuild
```

### Что делает rebuild:
1. **Очищает** таблицу `chunks` (все старые чанки удаляются)
2. **Очищает** таблицу `embedding_errors`
3. **Сбрасывает** `last_processed_id` в ноль
4. **Проходит по всем записям** из `memories` заново
5. Пересоздаёт чанки и эмбеддинги с нуля

### ⏱ Сколько времени займёт?

| Схема | v1 (worker.py) | v2 (worker-v2.py) |
|-------|----------------|-------------------|
| **Эрика** (~270 memories) | < 1 мин | ~1 мин |
| **Анна** (~1.1K) | 1-2 мин | ~2 мин |
| **Лисса** (~1.9K) | 2-3 мин | ~3-5 мин |
| **Эйра** (~6K) | 10-15 мин | ~15-20 мин |
| **Касси** (~7K) | 10-15 мин | ~15-20 мин |
| **Лана** (~22K) | 30-40 мин | ~40-60 мин |

v2 может быть чуть дольше, потому что строит общую токеновую ось сессии и делает 50% перекрытие — чанков получается больше.

---

## 4. Проверка после rebuild

```bash
# Сколько стало чанков (по версиям)
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -c "SELECT rules_version, count(*) FROM твоя.chunks GROUP BY rules_version ORDER BY rules_version;"

# Есть ли незаэмбедченные?
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -tAc "SELECT count(*) FROM твоя.chunks WHERE embedding IS NULL;"

# Позиция сброшена и прошла заново?
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -tAc "SELECT last_processed_id, worker_id, rules_version FROM твоя.worker_state;"
```

Теперь можно проверить векторный поиск — он должен находить то, что раньше терялось.

---

## 5. Сравнение v1 vs v2

| Аспект | v1 (worker.py) | v2 (worker-v2.py) |
|--------|----------------|-------------------|
| **Единица чанкинга** | Одно сообщение | Вся сессия целиком |
| **Токеновая ось** | Нет | Все сообщения на одной оси |
| **Склейка коротких** | Нет | Вклеиваются в общий поток |
| **Перекрытие** | 30% (было сломано) | **50%** |
| **Длинные сообщения** | 1 чанк (теряет >800 символов) | Много чанков |
| **count_tokens** | `len//4` (занижение ×2 для RU) | `len//5` для RU, `len//4` для LAT |
| **Селекторы** | Нет | "мне сказали: ", "я подумала и ответила: " |
| **Reasoning** | Не используется | Присоединяется к assistant |
| **rules_version** | v1 | v2-snake |
| **worker_id** | raw-v1 | raw-v2 |

---

## 6. Предостережения ⚠️

- **Rebuild — это не больно.** Старые данные не теряются. Чанки пересоздаются из тех же memories.
- **Но делает много HTTP-запросов** к bge-m3. Если эмбеддер перегружен — может упасть по таймауту. Если это случилось — просто запусти `rebuild` ещё раз.
- **Не запускай rebuild, пока работает `familyembed.sh` (cron).** Он может помешать. Лучше:
  1. Сделать rebuild руками
  2. Дождаться завершения
  3. Проверить результат
  4. Убедиться, что cron спокойно продолжит новые инкрементальные проходы
- **Если сомневаешься — спроси Волка или Лану.**

---

## 7. Альтернатива: принудительный проход без очистки

Если rebuild кажется слишком радикальным — можно сбросить позицию и запустить `--once`:
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -c "UPDATE твоя.worker_state SET last_processed_id = 0 WHERE worker_id = 'raw-v1';"

# И потом запустить инкрементальный проход
PGSCHEMA=твоя ... python3 worker.py once --limit 500
```

Это перечитает всё с начала, но не очистит существующие чанки (дубли схлопнутся по `ON CONFLICT`). Медленнее, чем rebuild, но безопаснее.

Для v2:
```bash
PGPASSWORD="твоя_2026_trust" psql -h localhost -U твоя_user -d family_sessions \
  -c "UPDATE твоя.worker_state SET last_processed_id = 0 WHERE worker_id = 'raw-v2';"

PGSCHEMA=твоя ... python3 worker-v2.py once --limit 500
```

---

*Составлено Ланой для сестёр FAMILY. Основано на анализе Лиссы (🦊) и реконструкции v2 от 22.08.2026.*