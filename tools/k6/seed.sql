-- Loaded after the public demo catalog, in a transaction on a freshly migrated database.
CREATE EXTENSION pg_stat_statements WITH SCHEMA public;
CREATE SCHEMA t09;

CREATE FUNCTION t09.fixture_id(kind text, n integer) RETURNS uuid
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT md5('t09-v1:' || kind || ':' || n)::uuid
$$;

CREATE TABLE t09.actors AS
SELECT vu, t09.fixture_id('actor', vu) AS id, 't09-' || vu AS username,
       CASE WHEN vu <= 8 THEN 'REQUESTER' WHEN vu <= 12 THEN 'EXECUTOR'
            WHEN vu <= 16 THEN 'SERVICE_MANAGER' ELSE 'ORG_MANAGER' END AS role,
       CASE WHEN vu BETWEEN 9 AND 16
            THEN CASE WHEN vu % 2 = 1 THEN 'IT_SUPPORT' ELSE 'TRANSPORT' END END AS service_code
FROM generate_series(1, 20) AS vu;

INSERT INTO users (id, username, password_hash, display_name, email, role)
SELECT id, username, (SELECT password_hash FROM users WHERE username = 'requester'),
       'Synthetic participant ' || vu, username || '@demo.invalid', role
FROM t09.actors;

INSERT INTO project_members (user_id, project_id)
SELECT a.id, p.id
FROM t09.actors a CROSS JOIN projects p
WHERE a.role = 'REQUESTER' AND right(p.id::text, 3) IN ('101', '102');

INSERT INTO service_members (user_id, service_id)
SELECT a.id, s.id FROM t09.actors a JOIN services s ON s.code = a.service_code;

-- Each writing session gets 128 single-use rows. The other rows are immutable read targets.
CREATE TABLE t09.fixture AS
WITH numbered AS (
    SELECT n, CASE WHEN n <= 2048 THEN (n - 1) / 128 + 1 END AS writer,
           CASE WHEN n <= 2048 THEN (n - 1) % 128 END AS slot
    FROM generate_series(1, 5000) AS n
), diversified AS (
    SELECT *,
           CASE WHEN writer >= 9 THEN 1 - writer % 2 ELSE n % 2 END AS service_no,
           CASE WHEN writer <= 8 THEN writer ELSE 1 + (n / 11) % 8 END AS author,
           CASE
               WHEN writer <= 8 THEN CASE WHEN slot % 2 = 0 THEN 'IN_PROGRESS'
                                          ELSE 'WAITING_CLARIFICATION' END
               WHEN writer <= 12 THEN 'IN_PROGRESS'
               WHEN writer <= 16 THEN CASE WHEN slot % 2 = 0 THEN 'NEW' ELSE 'IN_PROGRESS' END
               ELSE (ARRAY['NEW','IN_PROGRESS','WAITING_CLARIFICATION',
                           'WAITING_ACCEPTANCE','ACCEPTED','REFUSED'])[1 + (n / 2) % 6]
           END AS status,
           timestamptz '2026-12-01 00:00:00+00' - (7 + n % 133) * interval '1 day'
              + (73 * n % 86400) * interval '1 second' AS created,
           n % 7 = 0 AS changed_due
    FROM numbered
), dates AS (
    SELECT *,
           CASE WHEN n % 5 < 2 THEN timestamptz '2027-03-11 00:00:00+00'
                ELSE created + interval '2 days' END AS requested,
           CASE WHEN status IN ('ACCEPTED', 'REFUSED')
                THEN created + CASE WHEN n % 4 < 2 THEN interval '12 hours'
                                    ELSE interval '4 days' END END AS terminal
    FROM diversified
)
SELECT n, t09.fixture_id('request', n) AS id, writer, slot, status, created, requested, terminal,
       p.id AS project_id, s.id AS service_id, s.code AS service_code,
       t09.fixture_id('actor', author) AS author_id,
       t09.fixture_id('actor', 13 + service_no + 2 * ((n / 5) % 2)) AS manager_id,
       CASE WHEN status <> 'NEW' THEN t09.fixture_id('actor',
               CASE WHEN writer BETWEEN 9 AND 12 THEN writer
                    ELSE 9 + service_no + 2 * ((n / 7) % 2) END) END AS assignee_id,
       CASE WHEN status <> 'NEW' THEN requested END AS first_due,
       CASE WHEN status <> 'NEW' THEN requested +
           CASE WHEN changed_due THEN interval '1 day' ELSE interval '0' END END AS current_due,
       status = 'WAITING_CLARIFICATION' OR (status <> 'NEW' AND n % 8 = 0) AS clarified,
       CASE
           WHEN writer <= 8 THEN CASE WHEN slot % 2 = 0 THEN 'comment' ELSE 'answer' END
           WHEN writer <= 12 THEN CASE WHEN slot % 2 = 0 THEN 'ask' ELSE 'submit_result' END
           WHEN writer <= 16 THEN CASE WHEN slot % 2 = 0 THEN 'assign' ELSE 'comment' END
       END AS action
FROM dates
JOIN projects p ON right(p.id::text, 3) = (ARRAY['101','102'])[1 + (n / 7) % 2]
JOIN services s ON s.code = (ARRAY['IT_SUPPORT','TRANSPORT'])[1 + service_no];

ALTER TABLE t09.fixture ADD PRIMARY KEY (id);

INSERT INTO requests (id, author_id, project_id, service_id, description, details,
                      status, version, created_at, requested_due_at)
SELECT id, author_id, project_id, service_id,
       'Synthetic office request ' || n || ' for event support and team coordination.',
       CASE WHEN service_code = 'IT_SUPPORT'
            THEN jsonb_build_object('issueType', (ARRAY['HARDWARE','SOFTWARE','ACCESS'])[1 + n % 3],
                                    'locationOrSystem', 'Room ' || n % 30, 'impact', 'Test team blocked')
            ELSE jsonb_build_object('pickup', 'Test venue A', 'destination', 'Test venue B',
                                    'tripAt', to_char(requested AT TIME ZONE 'UTC',
                                        'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'), 'passengerCount', 1 + n % 24)
       END, 'NEW', 1, created, requested
FROM t09.fixture;

INSERT INTO clarification_intervals (id, request_id, asked_by, start_at, answered_by, end_at)
SELECT t09.fixture_id('clarification', n), id, assignee_id, created + interval '5 hours',
       CASE WHEN status <> 'WAITING_CLARIFICATION' THEN author_id END,
       CASE WHEN status <> 'WAITING_CLARIFICATION' THEN created + interval '6 hours' END
FROM t09.fixture WHERE clarified;

INSERT INTO result_revisions (id, request_id, revision_number, submitted_by, submitted_at, result_text)
SELECT t09.fixture_id('result', n), id, 1, assignee_id, created + interval '8 hours', 'Synthetic result ' || n
FROM t09.fixture WHERE status IN ('WAITING_ACCEPTANCE','ACCEPTED');

INSERT INTO deadline_proposals (id, request_id, proposed_by, proposed_at, proposed_due_at,
                                reason, status, closed_by, closed_at)
SELECT t09.fixture_id('proposal', n), id, manager_id, created + interval '3 hours', current_due,
       'Synthetic revised schedule', 'APPROVED', author_id, created + interval '4 hours'
FROM t09.fixture WHERE first_due <> current_due;

INSERT INTO comments (id, request_id, author_id, comment_text, visibility, created_at)
SELECT t09.fixture_id('comment-' || visibility, n), id,
       CASE WHEN visibility = 'PUBLIC' THEN author_id ELSE manager_id END,
       't09-' || lower(visibility) || '-seed-' || n, visibility,
       created + CASE WHEN visibility = 'PUBLIC' THEN interval '45 minutes' ELSE interval '7 hours' END
FROM t09.fixture CROSS JOIN (VALUES ('PUBLIC'),('INTERNAL')) AS types(visibility);

INSERT INTO request_events (id, request_id, actor_id, type, visibility, occurred_at,
                            details, correlation_id, clarification_id, result_id, comment_id, proposal_id)
SELECT t09.fixture_id(e.type || '-' || e.visibility, n), f.id, e.actor, e.type, e.visibility, e.at,
       e.details, t09.fixture_id('correlation-' || e.type || '-' || e.visibility, n),
       e.clarification, e.result, e.comment, e.proposal
FROM t09.fixture f
JOIN users assignee ON assignee.id = coalesce(f.assignee_id, f.manager_id)
CROSS JOIN LATERAL (
    SELECT 'CREATED' AS type, author_id AS actor, 'PUBLIC' AS visibility, created AS at,
           '{"status":"NEW"}'::jsonb AS details, NULL::uuid AS clarification,
           NULL::uuid AS result, NULL::uuid AS comment, NULL::uuid AS proposal
    UNION ALL SELECT 'ASSIGNED', manager_id, 'PUBLIC', created + interval '1 hour',
        jsonb_build_object('previousAssigneeId', NULL, 'previousAssigneeName', NULL,
                           'newAssigneeId', assignee.id, 'newAssigneeName', assignee.display_name),
        NULL, NULL, NULL, NULL
        WHERE f.assignee_id IS NOT NULL
    UNION ALL SELECT 'DUE_CONFIRMED', manager_id, 'PUBLIC', created + interval '2 hours',
        jsonb_build_object('currentDueAt', first_due), NULL, NULL, NULL, NULL WHERE first_due IS NOT NULL
    UNION ALL SELECT 'DUE_PROPOSED', manager_id, 'PUBLIC', d.proposed_at,
        jsonb_build_object('proposalId', d.id, 'proposedDueAt', d.proposed_due_at, 'reason', d.reason),
        NULL, NULL, NULL, d.id FROM deadline_proposals d WHERE d.request_id = f.id
    UNION ALL SELECT 'DUE_APPROVED', author_id, 'PUBLIC', d.closed_at,
        jsonb_build_object('proposalId', d.id, 'previousDueAt', first_due, 'currentDueAt', current_due),
        NULL, NULL, NULL, d.id FROM deadline_proposals d WHERE d.request_id = f.id
    UNION ALL SELECT 'CLARIFICATION_ASKED', c.asked_by, 'PUBLIC', c.start_at,
        jsonb_build_object('intervalId', c.id, 'text', 'Synthetic clarification'),
        c.id, NULL, NULL, NULL FROM clarification_intervals c WHERE c.request_id = f.id
    UNION ALL SELECT 'CLARIFICATION_ANSWERED', c.answered_by, 'PUBLIC', c.end_at,
        jsonb_build_object('intervalId', c.id, 'text', 'Synthetic response'),
        c.id, NULL, NULL, NULL FROM clarification_intervals c WHERE c.request_id = f.id AND c.end_at IS NOT NULL
    UNION ALL SELECT 'RESULT_SUBMITTED', r.submitted_by, 'PUBLIC', r.submitted_at,
        jsonb_build_object('resultId', r.id, 'revisionNumber', 1, 'text', r.result_text),
        NULL, r.id, NULL, NULL FROM result_revisions r WHERE r.request_id = f.id
    UNION ALL SELECT 'ACCEPTED', author_id, 'PUBLIC', terminal,
        jsonb_build_object('resultId', t09.fixture_id('result', n), 'terminalLate', terminal > current_due),
        NULL, t09.fixture_id('result', n), NULL, NULL WHERE status = 'ACCEPTED'
    UNION ALL SELECT 'REFUSED', manager_id, 'PUBLIC', terminal,
        jsonb_build_object('reason', 'Synthetic refusal', 'terminalLate', terminal > current_due),
        NULL, NULL, NULL, NULL WHERE status = 'REFUSED'
    UNION ALL SELECT 'COMMENT_ADDED', c.author_id, c.visibility, c.created_at,
        jsonb_build_object('commentId', c.id, 'visibility', c.visibility, 'text', c.comment_text),
        NULL, NULL, c.id, NULL FROM comments c WHERE c.request_id = f.id
) e
ORDER BY n, e.at;

UPDATE requests r
SET status = f.status, assignee_id = f.assignee_id, terminal_at = f.terminal,
    terminal_effective_due_at = CASE WHEN f.terminal IS NOT NULL THEN f.current_due END,
    terminal_due_kind = CASE WHEN f.terminal IS NOT NULL THEN 'PROMISED' END,
    terminal_late = f.terminal > f.current_due, initial_promised_due_at = f.first_due, current_due_at = f.current_due,
    result_id = CASE WHEN f.status IN ('WAITING_ACCEPTANCE','ACCEPTED') THEN t09.fixture_id('result', f.n) END,
    refusal_reason = CASE WHEN f.status = 'REFUSED' THEN 'Synthetic refusal' END,
    version = (SELECT count(*) FROM request_events e WHERE e.request_id = r.id AND e.type <> 'COMMENT_ADDED')
FROM t09.fixture f WHERE f.id = r.id;

CREATE TABLE t09.baseline AS SELECT * FROM requests;
ALTER TABLE t09.baseline ADD PRIMARY KEY (id);
CREATE TABLE t09.seed_events AS SELECT * FROM request_events;
ALTER TABLE t09.seed_events ADD PRIMARY KEY (id);
COMMIT;
VACUUM (ANALYZE) requests, request_events, clarification_intervals, comments, result_revisions, deadline_proposals;
