-- Candidates only. Each match belongs to a run of at least three consecutive
-- messages in both sessions. Keep the larger session, breaking ties by key.
WITH session_sizes AS (
    SELECT session_key, count(*) AS size FROM memories GROUP BY session_key
),
eligible AS MATERIALIZED (
    SELECT m.*, s.size AS session_size
    FROM memories m JOIN session_sizes s USING (session_key)
    WHERE trim(m.content, char(9, 10, 13, 32)) <> '' AND trim(m.timestamp) <> ''
),
matches AS (
    SELECT a.id AS remove_id, b.id AS keep_id, a.session_key AS from_session,
           b.session_key AS to_session, a.seq AS from_seq, b.seq AS to_seq,
           b.seq - a.seq AS seq_delta, b.session_size AS keep_size
    FROM eligible a
    JOIN eligible b ON b.role = a.role AND +b.content = a.content COLLATE BINARY
                   AND b.timestamp = a.timestamp AND b.session_key <> a.session_key
                   AND +b.tool_calls IS a.tool_calls AND +b.extra IS a.extra
    WHERE b.session_size > a.session_size
       OR (b.session_size = a.session_size AND b.session_key < a.session_key)
),
ordered AS (
    SELECT *, from_seq - row_number() OVER (
        PARTITION BY from_session, to_session, seq_delta ORDER BY from_seq
    ) AS block
    FROM matches
),
qualified AS (
    SELECT *, count(*) OVER (
        PARTITION BY from_session, to_session, seq_delta, block
    ) AS block_length
    FROM ordered
),
ranked AS (
    SELECT *, row_number() OVER (
        PARTITION BY remove_id
        ORDER BY block_length DESC, keep_size DESC, to_session, to_seq
    ) AS preference
    FROM qualified
    WHERE block_length >= 3
)
SELECT remove_id, keep_id, from_session, to_session, block_length
FROM ranked
WHERE preference = 1
ORDER BY remove_id;
