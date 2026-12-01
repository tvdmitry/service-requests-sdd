CREATE TABLE users (
    id uuid PRIMARY KEY,
    username text NOT NULL UNIQUE,
    password_hash text NOT NULL,
    display_name text NOT NULL,
    email text NOT NULL,
    role text NOT NULL CHECK (role IN ('REQUESTER', 'EXECUTOR', 'SERVICE_MANAGER', 'ORG_MANAGER')),
    active boolean NOT NULL DEFAULT true
);

CREATE TABLE projects (
    id uuid PRIMARY KEY,
    name text NOT NULL,
    active boolean NOT NULL DEFAULT true
);

CREATE TABLE services (
    id uuid PRIMARY KEY,
    code text NOT NULL UNIQUE,
    name text NOT NULL,
    department_name text NOT NULL,
    email text NOT NULL,
    active boolean NOT NULL DEFAULT true
);

CREATE TABLE project_members (
    user_id uuid REFERENCES users (id),
    project_id uuid REFERENCES projects (id),
    PRIMARY KEY (user_id, project_id)
);

CREATE TABLE service_members (
    user_id uuid PRIMARY KEY REFERENCES users (id),
    service_id uuid NOT NULL REFERENCES services (id)
);

CREATE TABLE demo_seed_sets (
    name text PRIMARY KEY
);
