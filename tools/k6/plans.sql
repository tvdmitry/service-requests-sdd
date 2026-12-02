-- Representative read paths, outside the measured window. The full SQL sent by
-- the application and its observed execution counts are in statements.json.
BEGIN TRANSACTION READ ONLY;
SELECT id AS requester FROM t09.actors WHERE vu = 1 \gset
SELECT id AS executor FROM t09.actors WHERE vu = 9 \gset
SELECT id AS history_target FROM t09.fixture WHERE n = 2049 \gset
SELECT project_id AS project FROM t09.fixture WHERE n = 2049 \gset

\echo == Existing indexes ==
SELECT tablename, indexname, indexdef
FROM pg_indexes
WHERE schemaname = 'service_requests' AND tablename IN ('requests','request_events',
    'clarification_intervals','deadline_proposals','result_revisions')
ORDER BY tablename, indexname;

\echo == List: author, project, descending order, second page ==
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT r.id, r.status, p.name, s.code, u.display_name, assigned.display_name,
       (SELECT c.start_at FROM clarification_intervals c
        WHERE c.request_id = r.id AND c.end_at IS NULL) AS clarification_started_at,
       (SELECT max(e.occurred_at) FROM request_events e
        WHERE r.status = 'IN_PROGRESS' AND e.request_id = r.id AND e.type = 'RETURNED') AS returned_at,
       result.result_text, proposal.id
FROM requests r
JOIN projects p ON p.id = r.project_id
JOIN services s ON s.id = r.service_id
JOIN users u ON u.id = r.author_id
LEFT JOIN users assigned ON assigned.id = r.assignee_id
LEFT JOIN result_revisions result ON result.id = r.result_id
LEFT JOIN LATERAL (
    SELECT d.* FROM deadline_proposals d WHERE d.request_id = r.id
    ORDER BY d.sequence_no DESC LIMIT 1
) proposal ON true
WHERE r.author_id = :'requester' AND r.project_id = :'project'
ORDER BY r.created_at DESC, r.id DESC LIMIT 20 OFFSET 20;

\echo == List: executor, own assignments, effective deadline ==
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT r.id, coalesce(r.current_due_at, r.requested_due_at) AS effective_due
FROM requests r JOIN services s ON s.id = r.service_id
WHERE r.assignee_id = :'executor' AND s.code = 'IT_SUPPORT'
  AND r.terminal_at IS NULL AND coalesce(r.current_due_at, r.requested_due_at) < now()
ORDER BY r.created_at DESC, r.id DESC LIMIT 20;

\echo == History: public projection with the application order ==
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT e.id, e.type, e.occurred_at, a.display_name, e.details
FROM request_events e JOIN users a ON a.id = e.actor_id
WHERE e.request_id = :'history_target' AND e.visibility = 'PUBLIC'
ORDER BY e.occurred_at, e.sequence_no LIMIT 20 OFFSET 0;

\echo == Overview: open late page without project/service filters ==
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
SELECT r.id, r.status, coalesce(r.current_due_at, r.requested_due_at) AS effective_due
FROM requests r
WHERE r.terminal_at IS NULL AND coalesce(r.current_due_at, r.requested_due_at) < now()
ORDER BY r.created_at DESC, r.id DESC LIMIT 20;

\echo == Overview: cohort aggregation across the entire registry ==
EXPLAIN (ANALYZE, BUFFERS, SETTINGS)
WITH scoped AS (
    SELECT r.id, r.status, r.terminal_at, r.terminal_late, r.initial_promised_due_at,
           to_char(r.created_at AT TIME ZONE 'UTC', 'YYYY-MM') AS month,
           r.terminal_at IS NULL AS is_open,
           r.terminal_at IS NULL AND coalesce(r.current_due_at, r.requested_due_at) < now() AS is_open_late,
           extract(epoch FROM r.terminal_at - r.created_at) / 3600 AS terminal_hours
    FROM requests r JOIN services s ON s.id = r.service_id
), events AS (
    SELECT e.request_id, count(*) FILTER (WHERE e.type = 'RETURNED') AS returns,
           count(*) FILTER (WHERE e.type = 'DUE_APPROVED') AS reschedules
    FROM request_events e JOIN scoped r ON r.id = e.request_id
    WHERE e.type IN ('RETURNED','DUE_APPROVED')
    GROUP BY e.request_id
)
SELECT month, count(*), count(*) FILTER (WHERE is_open), count(*) FILTER (WHERE is_open_late),
       count(initial_promised_due_at), count(*) FILTER (WHERE coalesce(terminal_at, now()) > initial_promised_due_at),
       count(*) FILTER (WHERE status = 'ACCEPTED'), count(*) FILTER (WHERE status = 'ACCEPTED' AND terminal_late),
       count(*) FILTER (WHERE status = 'REFUSED'), count(*) FILTER (WHERE status = 'REFUSED' AND terminal_late),
       coalesce(sum(events.returns), 0), coalesce(sum(events.reschedules), 0),
       count(*) FILTER (WHERE status = 'ACCEPTED' AND initial_promised_due_at IS NOT NULL AND NOT terminal_late),
       count(*) FILTER (WHERE status = 'ACCEPTED' AND initial_promised_due_at IS NOT NULL),
       percentile_cont(0.5) WITHIN GROUP (ORDER BY terminal_hours) FILTER (WHERE status = 'ACCEPTED'),
       percentile_cont(0.5) WITHIN GROUP (ORDER BY terminal_hours) FILTER (WHERE status = 'REFUSED')
FROM scoped LEFT JOIN events ON events.request_id = scoped.id
GROUP BY month ORDER BY month;
ROLLBACK;
