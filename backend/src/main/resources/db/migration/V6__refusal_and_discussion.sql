CREATE TABLE comments (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES requests (id),
    author_id uuid NOT NULL REFERENCES users (id),
    comment_text text NOT NULL CHECK (char_length(comment_text) BETWEEN 1 AND 2000),
    visibility text NOT NULL CHECK (visibility IN ('PUBLIC', 'INTERNAL')),
    created_at timestamptz(3) NOT NULL,
    UNIQUE (request_id, id, author_id, visibility, created_at)
);

ALTER TABLE clarification_intervals
    ADD COLUMN refused_by uuid REFERENCES users (id),
    DROP CONSTRAINT clarification_intervals_check,
    ADD CONSTRAINT clarification_intervals_resolution_check CHECK (
        num_nonnulls(answered_by, refused_by) = CASE WHEN end_at IS NULL THEN 0 ELSE 1 END
    );

ALTER TABLE requests
    ADD COLUMN refusal_reason text,
    DROP CONSTRAINT requests_assignment_check,
    ADD CONSTRAINT requests_assignment_check CHECK (
        (status = 'NEW' AND assignee_id IS NULL) OR
        (status IN ('IN_PROGRESS', 'WAITING_CLARIFICATION', 'WAITING_ACCEPTANCE', 'ACCEPTED')
            AND assignee_id IS NOT NULL) OR status = 'REFUSED'
    ),
    DROP CONSTRAINT requests_terminal_check,
    ADD CONSTRAINT requests_terminal_check CHECK (
        (status IN ('ACCEPTED', 'REFUSED') AND terminal_at IS NOT NULL AND terminal_at >= created_at
            AND terminal_effective_due_at IS NOT NULL AND terminal_due_kind IS NOT NULL
            AND terminal_due_kind IN ('REQUESTED', 'PROMISED')
            AND terminal_late IS NOT NULL AND terminal_late = (terminal_at > terminal_effective_due_at)) OR
        (status NOT IN ('ACCEPTED', 'REFUSED') AND terminal_at IS NULL AND terminal_effective_due_at IS NULL
            AND terminal_due_kind IS NULL AND terminal_late IS NULL)
    ),
    ADD CONSTRAINT requests_refusal_reason_check CHECK (
        (status = 'REFUSED') = (refusal_reason IS NOT NULL) AND
        (refusal_reason IS NULL OR char_length(refusal_reason) BETWEEN 1 AND 2000)
    );

ALTER TABLE request_events
    ADD COLUMN comment_id uuid UNIQUE,
    ADD FOREIGN KEY (request_id, comment_id, actor_id, visibility, occurred_at)
        REFERENCES comments (request_id, id, author_id, visibility, created_at),
    ADD CHECK ((type = 'COMMENT_ADDED') = (comment_id IS NOT NULL)),
    DROP CONSTRAINT request_events_visibility_check,
    ADD CONSTRAINT request_events_visibility_check CHECK (
        visibility = 'PUBLIC' OR (visibility = 'INTERNAL' AND type = 'COMMENT_ADDED')
    ),
    DROP CONSTRAINT request_events_type_check,
    ADD CONSTRAINT request_events_type_check CHECK (type IN (
        'CREATED', 'ASSIGNED', 'REASSIGNED', 'CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED',
        'RESULT_SUBMITTED', 'RETURNED', 'ACCEPTED', 'REFUSED', 'COMMENT_ADDED'
    )),
    DROP CONSTRAINT request_events_check,
    ADD CONSTRAINT request_events_clarification_check CHECK (
        (type IN ('CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED') AND clarification_id IS NOT NULL) OR
        (type NOT IN ('CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED')
            AND (type = 'REFUSED' OR clarification_id IS NULL))
    );
