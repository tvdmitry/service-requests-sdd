SELECT json_build_object(
    'utc', clock_timestamp(),
    'db', (SELECT to_jsonb(d) - ARRAY['datid','datname','stats_reset']
           FROM pg_stat_database d WHERE datname = current_database()),
    'pool', (SELECT json_build_object(
        'total', count(*), 'active', count(*) FILTER (WHERE state = 'active'),
        'idleInTransaction', count(*) FILTER (WHERE state LIKE 'idle in transaction%'),
        'waitingForLock', count(*) FILTER (WHERE wait_event_type = 'Lock'),
        'blocked', count(*) FILTER (WHERE cardinality(pg_blocking_pids(pid)) > 0)
    ) FROM pg_stat_activity WHERE application_name = 't09_app')
);
