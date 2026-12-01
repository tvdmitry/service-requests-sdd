# Технический план — DRAFT

## Архитектура

Предпочтительно Java 21 / Spring Boot (выбрать поддерживаемую версию, закрепить), React / TypeScript strict / Vite, PostgreSQL, Flyway, Spring Security, JUnit/Testcontainers (реальный Postgres), TanStack Query, React Hook Form + Zod, Vitest/Testing Library, Playwright, k6, Docker Compose. Frontend + API за одним origin через reverse proxy или SPA, обслуживаемую приложением. Учитываем предпочтение работодателя по стеку. Альтернативный знакомый backend допустим, но задокументировать trade-off. Не добавлять микросервисы, Kafka, Redis, Kubernetes без измеренного основания.

Backend modular monolith: auth/access, catalog, requests/workflow, reporting. Доменные операции через service/use-case, authorization в серверной boundary и/или доменном сервисе, отдельные DTO (не отдавать ORM сущности). PostgreSQL — источник истины. Один backend и одна БД достаточны как стартовая топология. Секреты из env, тестовые пользователи только demo profile. Использовать стандартный механизм аутентификации Spring Security, password hash, same-origin session cookie HttpOnly/SameSite и CSRF при cookie auth. Не считать переключение роли на клиенте аутентификацией. Политика HTTPS/secure cookie для недемо окружения; реальные ПДн не использовать.

Frontend feature modules с общими компонентами без преждевременной универсализации. API контракты OpenAPI, сгенерированный/типизированный клиент; единая обработка 401/403/404/409/422 (или 400 для валидации — закрепить контракт); TanStack Query invalidation после действий, без оптимистического изменения workflow без согласования сервера.

## Данные

`users`, `services`, `projects`, `project_members`, `service_members`, `requests`, `comments`, `clarification_intervals`, `result_revisions`, `deadline_proposals`, `request_events`, `idempotency_records`. При необходимости объединить таблицы только без потери инвариантов. Поля услуги — валидируемый типизированный объект (JSONB допустим для двух форм), общие фильтруемые поля — отдельные колонки. FK, not-null, проверки, уникальные ключи для одного открытого интервала/предложения на заявку. Индексы по (service_id,status,current_due_at), (project_id,status), (requester_id,created_at,id), по событиям (request_id,created_at,id); проверять запросы EXPLAIN ANALYZE. Порядок пагинации устойчивый (tie-break id), лимит размера страницы.

## API (кандидат)

`POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/me`; `GET /api/catalog`; `POST /api/requests` с `Idempotency-Key`; `GET /api/requests` с ограниченными filters; `GET /api/requests/{id}`; `POST /api/requests/{id}/actions/{action}` с `expectedVersion`; `POST /api/requests/{id}/comments`; `GET /api/reports/overview`. Согласовать точный контракт, schema errors, visibility и HTTP семантику до параллельной FE/BE работы. Не использовать generic PATCH status для обхода доменных правил. Серверный actor из session principal.

## Конкурентность и надёжность

- Создание: scoped unique key `(actor_id, operation, idempotency_key)`, нормализованный request fingerprint, ответ/ID в одной транзакции с заявкой и аудитом. Одинаковый key+body — тот же результат, другой body — 409. Обработать гонку вставки на уровне DB (например INSERT ON CONFLICT, дождаться транзакции и прочитать результат); не оставлять транзакцию в failed state после unique violation. Не раскрывать данные между пользователями. UI повторяет ключ после timeout/network failure; новое намерение — новый ключ.
- Команды: `expectedVersion` + атомарная проверка/блокировка строки (JPA @Version или compare-and-set); авторизация, state transition, запись факта, timeline в одной транзакции. При stale version — 409, UI загружает актуальное состояние; нельзя потерять ответ или одновременно принять/вернуть один результат. Повтор успешной команды со старой версией может вернуть 409 — состояние и аудит не дублируются; UI объясняет и перечитывает. Если вводить action idempotency, описать отдельно.
- Все обязательные ограничения проверяются на сервере; SQL фильтры по области доступа, тесты IDOR, redaction приватных событий/комментариев включая aggregate и search. Не логировать cookies/passwords. Actor, timestamp, action, changes, correlation/request ID в аудит-истории; приватность timeline соответствует видимости. Аудит неизменяем через публичный API (не обещать tamper-proof DB).
- `Clock` injectable; UTC и единый asOf для метрик; признак 24h вычисляется из `resultSubmittedAt`, не нужен планировщик автозакрытия. Актуальная сводка из DB, read-only транзакция с единым снимком при нескольких запросах; totals и список должны использовать одинаковые predicates.

## Среда

Compose с volume PostgreSQL, healthchecks, миграции, seed-команда отдельная/повторяемая, демонстрационные доступы. Docker/локальные команды и версии фиксируются в README и CI. Seed 5000 не должен выполняться на каждое включение сервиса и не должен уничтожать рабочие данные. Тестовая БД изолирована. Внешние платные сервисы runtime не требуются.
