CREATE TABLE clarification_intervals (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES requests (id),
    asked_by uuid NOT NULL REFERENCES users (id),
    start_at timestamptz(3) NOT NULL,
    answered_by uuid REFERENCES users (id),
    end_at timestamptz(3),
    UNIQUE (request_id, id),
    CHECK ((answered_by IS NULL) = (end_at IS NULL)),
    CHECK (end_at IS NULL OR end_at >= start_at)
);

CREATE UNIQUE INDEX one_open_clarification_per_request ON clarification_intervals (request_id)
    WHERE end_at IS NULL;

CREATE TABLE result_revisions (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES requests (id),
    revision_number integer NOT NULL CHECK (revision_number > 0),
    submitted_by uuid NOT NULL REFERENCES users (id),
    submitted_at timestamptz(3) NOT NULL,
    result_text text NOT NULL CHECK (char_length(result_text) BETWEEN 1 AND 2000),
    UNIQUE (request_id, id),
    UNIQUE (request_id, revision_number)
);

ALTER TABLE requests
    ADD COLUMN result_id uuid,
    ADD COLUMN terminal_at timestamptz(3),
    ADD COLUMN terminal_effective_due_at timestamptz(3),
    ADD COLUMN terminal_due_kind text,
    ADD COLUMN terminal_late boolean,
    ADD FOREIGN KEY (id, result_id) REFERENCES result_revisions (request_id, id),
    DROP CONSTRAINT requests_assignment_check,
    ADD CONSTRAINT requests_assignment_check CHECK (
        (status = 'NEW' AND assignee_id IS NULL) OR
        (status IN ('IN_PROGRESS', 'WAITING_CLARIFICATION', 'WAITING_ACCEPTANCE', 'ACCEPTED')
            AND assignee_id IS NOT NULL)
    ),
    ADD CONSTRAINT requests_result_check CHECK (
        (status IN ('WAITING_ACCEPTANCE', 'ACCEPTED')) = (result_id IS NOT NULL)
    ),
    ADD CONSTRAINT requests_terminal_check CHECK (
        (status = 'ACCEPTED' AND terminal_at IS NOT NULL AND terminal_at >= created_at
            AND terminal_effective_due_at IS NOT NULL AND terminal_due_kind IS NOT NULL
            AND terminal_due_kind IN ('REQUESTED', 'PROMISED')
            AND terminal_late IS NOT NULL AND terminal_late = (terminal_at > terminal_effective_due_at)) OR
        (status <> 'ACCEPTED' AND terminal_at IS NULL AND terminal_effective_due_at IS NULL
            AND terminal_due_kind IS NULL AND terminal_late IS NULL)
    );

ALTER TABLE request_events
    ADD COLUMN clarification_id uuid,
    ADD COLUMN result_id uuid,
    ADD FOREIGN KEY (request_id, clarification_id) REFERENCES clarification_intervals (request_id, id),
    ADD FOREIGN KEY (request_id, result_id) REFERENCES result_revisions (request_id, id),
    ADD CHECK ((type IN ('CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED')) = (clarification_id IS NOT NULL)),
    ADD CHECK ((type IN ('RESULT_SUBMITTED', 'RETURNED', 'ACCEPTED')) = (result_id IS NOT NULL)),
    DROP CONSTRAINT request_events_type_check,
    ADD CONSTRAINT request_events_type_check CHECK (type IN (
        'CREATED', 'ASSIGNED', 'REASSIGNED', 'CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED',
        'RESULT_SUBMITTED', 'RETURNED', 'ACCEPTED'
    ));

ALTER TABLE idempotency_records
    ADD COLUMN entity_id uuid;
