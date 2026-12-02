ALTER TABLE service_members
    ADD CONSTRAINT service_members_user_service_key UNIQUE (user_id, service_id);

ALTER TABLE requests
    ADD COLUMN assignee_id uuid,
    ADD CONSTRAINT requests_assignee_service_fk FOREIGN KEY (assignee_id, service_id)
        REFERENCES service_members (user_id, service_id),
    DROP CONSTRAINT requests_status_check,
    ADD CONSTRAINT requests_assignment_check CHECK (
        (status = 'NEW' AND assignee_id IS NULL) OR
        (status = 'IN_PROGRESS' AND assignee_id IS NOT NULL)
    );

ALTER TABLE request_events
    ADD COLUMN sequence_no bigint GENERATED ALWAYS AS IDENTITY,
    DROP CONSTRAINT request_events_type_check,
    ADD CONSTRAINT request_events_type_check CHECK (type IN ('CREATED', 'ASSIGNED', 'REASSIGNED'));
