CREATE TABLE requests (
    id uuid PRIMARY KEY,
    author_id uuid NOT NULL REFERENCES users (id),
    project_id uuid NOT NULL REFERENCES projects (id),
    service_id uuid NOT NULL REFERENCES services (id),
    description text NOT NULL CHECK (char_length(description) BETWEEN 1 AND 2000),
    details jsonb NOT NULL CHECK (jsonb_typeof(details) = 'object'),
    status text NOT NULL CHECK (status = 'NEW'),
    version integer NOT NULL CHECK (version >= 1),
    created_at timestamptz(3) NOT NULL,
    requested_due_at timestamptz(3) NOT NULL CHECK (requested_due_at > created_at)
);

CREATE TABLE request_events (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES requests (id),
    actor_id uuid NOT NULL REFERENCES users (id),
    type text NOT NULL CHECK (type = 'CREATED'),
    visibility text NOT NULL CHECK (visibility = 'PUBLIC'),
    occurred_at timestamptz(3) NOT NULL,
    details jsonb NOT NULL CHECK (jsonb_typeof(details) = 'object'),
    correlation_id uuid NOT NULL,
    UNIQUE (request_id, id)
);

CREATE TABLE idempotency_records (
    actor_id uuid NOT NULL REFERENCES users (id),
    operation text NOT NULL,
    key uuid NOT NULL,
    fingerprint text NOT NULL CHECK (fingerprint ~ '^[0-9a-f]{64}$'),
    request_id uuid NOT NULL,
    event_id uuid NOT NULL,
    PRIMARY KEY (actor_id, operation, key),
    FOREIGN KEY (request_id, event_id) REFERENCES request_events (request_id, id)
        DEFERRABLE INITIALLY DEFERRED
);
