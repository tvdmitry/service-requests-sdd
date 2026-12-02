INSERT INTO users (id, username, password_hash, display_name, email, role) VALUES (
    '00000000-0000-4000-8000-000000000008',
    'executor.it.second',
    '$2a$10$GdFL869lwJNh2cj.ij43ueWb8x3MiOs9W/Vzcxt2X7czgx9pKlplG',
    'Второй ИТ-исполнитель',
    'executor.it.second@demo.invalid',
    'EXECUTOR'
);

INSERT INTO service_members (user_id, service_id) VALUES (
    '00000000-0000-4000-8000-000000000008',
    '00000000-0000-4000-8000-000000000201'
);
