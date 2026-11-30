-- Exact, case-sensitive duplicates of nonblank memory text across sessions.
-- A duplicate group has the same role and content in at least two sessions.
-- Only aggregate counts and session keys are returned.
WITH
eligible AS (
    SELECT session_key, role, content, timestamp
    FROM memories
    WHERE content IS NOT NULL AND trim(content, char(9, 10, 13, 32)) <> ''
),
per_session AS (
    SELECT role, content COLLATE BINARY AS content, session_key, count(*) AS copies
    FROM eligible
    GROUP BY role, content COLLATE BINARY, session_key
),
duplicates AS (
    SELECT role, content, count(*) AS sessions, sum(copies) AS matched_rows
    FROM per_session
    GROUP BY role, content COLLATE BINARY
    HAVING count(*) > 1
),
by_role AS (
    SELECT role, count(*) AS groups, sum(sessions) AS session_occurrences,
           sum(matched_rows) AS matched_rows
    FROM duplicates
    GROUP BY role
),
same_timestamp AS (
    SELECT role, content, timestamp, count(*) AS matched_rows,
           count(DISTINCT session_key) AS sessions
    FROM eligible
    WHERE timestamp IS NOT NULL AND trim(timestamp) <> ''
    GROUP BY role, content COLLATE BINARY, timestamp
    HAVING count(DISTINCT session_key) > 1
),
pairs AS (
    SELECT a.session_key AS session_a, b.session_key AS session_b,
           count(*) AS groups, sum(min(a.copies, b.copies)) AS paired_rows
    FROM per_session a
    JOIN per_session b ON a.role = b.role AND a.content = b.content COLLATE BINARY
                      AND a.session_key < b.session_key
    GROUP BY a.session_key, b.session_key
)
SELECT 'inventory' AS section, 'all' AS label, NULL AS other_session,
       (SELECT count(*) FROM memories) AS total_rows,
       NULL AS duplicate_groups, NULL AS matched_rows, NULL AS extra_sessions
UNION ALL
SELECT 'inventory', 'nonblank', NULL, count(*), NULL, NULL, NULL FROM eligible
UNION ALL
SELECT 'duplicates', 'all', NULL, NULL, count(*), coalesce(sum(matched_rows), 0),
       coalesce(sum(sessions - 1), 0)
FROM duplicates
UNION ALL
SELECT 'duplicates', role, NULL, NULL, groups, matched_rows, session_occurrences - groups
FROM by_role
UNION ALL
SELECT 'same_timestamp', 'all', NULL, NULL, count(*), coalesce(sum(matched_rows), 0),
       coalesce(sum(sessions - 1), 0)
FROM same_timestamp
UNION ALL
SELECT 'session_pair', session_a, session_b, NULL, groups, paired_rows, NULL
FROM pairs
ORDER BY section, duplicate_groups DESC, label;
