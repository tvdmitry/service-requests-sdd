ALTER TABLE requests
    ADD COLUMN initial_promised_due_at timestamptz(3),
    ADD COLUMN current_due_at timestamptz(3),
    ADD CONSTRAINT requests_promised_due_check CHECK (
        (initial_promised_due_at IS NULL) = (current_due_at IS NULL)
        AND (initial_promised_due_at IS NULL OR initial_promised_due_at > created_at)
        AND (current_due_at IS NULL OR current_due_at > created_at)
    ),
    ADD CONSTRAINT requests_terminal_due_snapshot_check CHECK (
        terminal_at IS NULL OR (
            terminal_effective_due_at = coalesce(current_due_at, requested_due_at)
            AND terminal_due_kind = CASE WHEN current_due_at IS NULL THEN 'REQUESTED' ELSE 'PROMISED' END
        )
    );

CREATE TABLE deadline_proposals (
    id uuid PRIMARY KEY,
    request_id uuid NOT NULL REFERENCES requests (id),
    sequence_no bigint GENERATED ALWAYS AS IDENTITY,
    proposed_by uuid NOT NULL REFERENCES users (id),
    proposed_at timestamptz(3) NOT NULL,
    proposed_due_at timestamptz(3) NOT NULL CHECK (proposed_due_at > proposed_at),
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 2000),
    status text NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'SUPERSEDED')),
    closed_by uuid REFERENCES users (id),
    closed_at timestamptz(3),
    UNIQUE (request_id, id),
    CHECK (
        (status = 'PENDING' AND closed_at IS NULL AND closed_by IS NULL)
        OR (status = 'EXPIRED' AND closed_at IS NOT NULL AND closed_at = proposed_due_at AND closed_by IS NULL)
        OR (status IN ('APPROVED', 'REJECTED', 'SUPERSEDED') AND closed_by IS NOT NULL
            AND closed_at IS NOT NULL AND closed_at >= proposed_at AND closed_at < proposed_due_at)
    )
);

CREATE UNIQUE INDEX one_pending_deadline_per_request ON deadline_proposals (request_id)
    WHERE status = 'PENDING';
CREATE INDEX request_deadline_proposal_order ON deadline_proposals (request_id, sequence_no DESC);

ALTER TABLE request_events
    ADD COLUMN proposal_id uuid,
    ADD COLUMN closed_proposal_id uuid,
    ADD FOREIGN KEY (request_id, proposal_id) REFERENCES deadline_proposals (request_id, id),
    ADD FOREIGN KEY (request_id, closed_proposal_id) REFERENCES deadline_proposals (request_id, id),
    ADD CHECK ((type IN ('DUE_PROPOSED', 'DUE_APPROVED', 'DUE_REJECTED')) = (proposal_id IS NOT NULL)),
    ADD CHECK (closed_proposal_id IS NULL OR type IN ('DUE_CONFIRMED', 'DUE_PROPOSED', 'RESULT_SUBMITTED', 'REFUSED')),
    DROP CONSTRAINT request_events_type_check,
    ADD CONSTRAINT request_events_type_check CHECK (type IN (
        'CREATED', 'ASSIGNED', 'REASSIGNED', 'CLARIFICATION_ASKED', 'CLARIFICATION_ANSWERED',
        'RESULT_SUBMITTED', 'RETURNED', 'ACCEPTED', 'REFUSED', 'COMMENT_ADDED',
        'DUE_CONFIRMED', 'DUE_PROPOSED', 'DUE_APPROVED', 'DUE_REJECTED'
    ));
