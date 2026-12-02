SELECT json_build_object(
    'requests', (SELECT count(*) FROM requests),
    'distribution', (SELECT json_agg(d ORDER BY status, service_code, project_id) FROM (
        SELECT r.status, s.code AS service_code, r.project_id, count(*)
        FROM requests r JOIN services s ON r.service_id = s.id GROUP BY 1, 2, 3
    ) d),
    'roles', (SELECT json_object_agg(role, n) FROM (
        SELECT role, count(*) AS n FROM t09.actors GROUP BY role
    ) t),
    'initialPromises', (SELECT count(*) FROM requests WHERE initial_promised_due_at IS NOT NULL),
    'rescheduled', (SELECT count(*) FROM requests WHERE initial_promised_due_at <> current_due_at),
    'openLate', (SELECT count(*) FROM requests WHERE terminal_at IS NULL
                  AND coalesce(current_due_at, requested_due_at) < now()),
    'terminalLate', (SELECT count(*) FROM requests WHERE terminal_late),
    'terminalOnTime', (SELECT count(*) FROM requests WHERE NOT terminal_late),
    'history', (SELECT count(*) FROM request_events),
    'clarification', (SELECT json_build_object('total', count(*), 'open', count(*) FILTER (WHERE end_at IS NULL))
                      FROM clarification_intervals),
    'comments', (SELECT json_object_agg(visibility, n) FROM (
        SELECT visibility, count(*) AS n FROM comments GROUP BY visibility
    ) t),
    'invalid', (SELECT count(*) FROM requests r WHERE
        (r.status = 'WAITING_CLARIFICATION') <> EXISTS (
            SELECT 1 FROM clarification_intervals c WHERE c.request_id = r.id AND c.end_at IS NULL
        ) OR 1 <> (SELECT count(*) FROM request_events e WHERE e.request_id = r.id AND e.type = 'CREATED')
        OR r.version <> (SELECT count(*) FROM request_events e
                         WHERE e.request_id = r.id AND e.type <> 'COMMENT_ADDED')
        OR EXISTS (SELECT 1 FROM request_events e WHERE e.request_id = r.id AND e.occurred_at < r.created_at)
    ),
    'changedRows', (SELECT count(*) FROM requests r FULL JOIN t09.baseline b USING (id)
                    WHERE to_jsonb(r) IS DISTINCT FROM to_jsonb(b)),
    'changedSeedEvents', (SELECT count(*) FROM t09.seed_events s LEFT JOIN request_events e USING (id)
                          WHERE to_jsonb(e) IS DISTINCT FROM to_jsonb(s)),
    'unreceiptedEvents', (SELECT count(*) FROM request_events e
                        LEFT JOIN t09.seed_events s USING (id)
                        LEFT JOIN idempotency_records k ON k.event_id = e.id
                        WHERE s.id IS NULL AND (k.event_id IS NULL OR e.actor_id <> k.actor_id)),
    'distinctMutatedRequests', (SELECT count(DISTINCT request_id) FROM idempotency_records),
    'receipts', (SELECT coalesce(json_agg(json_build_object(
        'key', k.key, 'event', e.id, 'request', k.request_id, 'actor', k.actor_id,
        'type', e.type, 'visibility', e.visibility, 'entity', k.entity_id, 'status', r.status,
        'version', r.version, 'assignee', r.assignee_id, 'text', e.details->>'text',
        'child', coalesce(e.comment_id, e.result_id, e.clarification_id),
        'childConsistent', CASE e.type
            WHEN 'COMMENT_ADDED' THEN c.comment_text = e.details->>'text'
            WHEN 'CLARIFICATION_ASKED' THEN ci.asked_by = e.actor_id AND ci.start_at = e.occurred_at
            WHEN 'CLARIFICATION_ANSWERED' THEN ci.answered_by = e.actor_id AND ci.end_at = e.occurred_at
            WHEN 'RESULT_SUBMITTED' THEN rr.submitted_by = e.actor_id AND rr.submitted_at = e.occurred_at
                                         AND rr.result_text = e.details->>'text'
            WHEN 'ASSIGNED' THEN e.details->>'newAssigneeId' = r.assignee_id::text
        END,
        'unchanged', (to_jsonb(r) - ARRAY['status','version','assignee_id','result_id'])
                   = (to_jsonb(b) - ARRAY['status','version','assignee_id','result_id'])
    ) ORDER BY k.key), '[]'::json) FROM idempotency_records k
      JOIN request_events e ON (e.id, e.request_id) = (k.event_id, k.request_id)
      JOIN requests r ON r.id = k.request_id JOIN t09.baseline b ON b.id = k.request_id
      LEFT JOIN comments c ON c.id = e.comment_id
      LEFT JOIN clarification_intervals ci ON ci.id = e.clarification_id
      LEFT JOIN result_revisions rr ON rr.id = e.result_id)
);
