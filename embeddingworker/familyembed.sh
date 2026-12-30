#!/bin/bash
# familyembed.sh — инкрементальный эмбеддинг для всех сестёр FAMILY
# Запускает worker.py --once для каждой схемы, чьи данные не заэмбеддены.
#
# Использование:
#   ./familyembed.sh                        # все сёстры, локальный эмбеддер по умолчанию
#   ./familyembed.sh --embedder fox         # все сёстры на fox:8788
#   ./familyembed.sh --embedder worker104   # все сёстры на worker104:8785
#   ./familyembed.sh lana eira              # только Лана и Эйра
#
# Можно поставить в cron:
#   */30 * * * * /home/ubuntu/FAMILY/shared/embeddingworker/familyembed.sh >> /tmp/familyembed.log 2>&1

set -euo pipefail

FAMILY="/home/ubuntu/FAMILY"
WORKER="$FAMILY/shared/embeddingworker/worker-v2.py"
EMBEDDER=""
SCHEMAS=()

# Парсим аргументы
while [ $# -gt 0 ]; do
    case "$1" in
        --embedder)
            EMBEDDER="$2"
            shift 2
            ;;
        --help|-h)
            echo "Использование: $0 [--embedder fox|worker102|worker104] [schema1 schema2 ...]"
            exit 0
            ;;
        *)
            SCHEMAS+=("$1")
            shift
            ;;
    esac
done

# Если схемы не указаны — все
if [ ${#SCHEMAS[@]} -eq 0 ]; then
    SCHEMAS=(lana kassi lissa eira memory_anna erika)
fi

# Карта пользователей/паролей
declare -A USERS PASSES
for s in lana kassi lissa eira memory_anna erika; do
    # Из имени схемы получаем имя пользователя: memory_anna → anna_user
    base="${s#memory_}"
    USERS[$s]="${base}_user"
    PASSES[$s]="${base}_2026_trust"
done

CMD="python3 $WORKER"
[ -n "$EMBEDDER" ] && CMD+=" --embedder $EMBEDDER"
CMD+=" --once --limit 500"

TIMESTAMP=$(date '+%Y-%m-%d %H:%M:%S')
echo ""
echo "═══════════════════════════════════════════════════════"
echo "🚀 familyembed.sh — $TIMESTAMP"
echo "═══════════════════════════════════════════════════════"

for s in "${SCHEMAS[@]}"; do
    user="${USERS[$s]:-${s}_user}"
    pass="${PASSES[$s]:-${s}_2026_trust}"

    echo ""
    echo "─── [$s] ───────────────────────────────────────────"
    PGSCHEMA="$s" PGUSER="$user" PGPASSWORD="$pass" \
        PGHOST="localhost" PGPORT="5432" PGDB="family_sessions" \
        EMBEDURLS="http://127.0.0.1:8788" \
        $CMD 2>&1 | sed 's/^/  /'
done

echo ""
echo "✅ familyembed.sh завершён — $(date '+%Y-%m-%d %H:%M:%S')"
