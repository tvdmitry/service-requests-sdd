SELECT json_build_object(
    'actors', (SELECT json_agg(a ORDER BY vu) FROM t09.actors a),
    'rows', (
        SELECT json_agg(json_build_object(
            'id', f.id, 'author', f.author_id, 'assignee', f.assignee_id, 'project', f.project_id,
            'service', f.service_code, 'creator', b.created_at, 'status', b.status,
            'version', b.version, 'requested', b.requested_due_at,
            'firstDue', b.initial_promised_due_at, 'currentDue', b.current_due_at,
            'terminalLate', b.terminal_late, 'writer', f.writer, 'slot', f.slot, 'action', f.action,
            'targetAssignee', demo.id,
            'events', (SELECT json_agg(json_build_array(id, type, visibility) ORDER BY occurred_at, sequence_no)
                       FROM t09.seed_events e WHERE e.request_id = f.id)
        ) ORDER BY b.created_at DESC, f.id DESC)
        FROM t09.fixture f JOIN t09.baseline b USING (id)
        JOIN users demo ON demo.username = CASE WHEN f.service_code = 'IT_SUPPORT'
                               THEN 'executor.it' ELSE 'executor.transport' END
    )
);
