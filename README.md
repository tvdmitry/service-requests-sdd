# Заявки внутренних служб

Spring Boot отдаёт SPA и HTTP API с одного origin. Flyway управляет схемой в PostgreSQL. В T02 доступны вход, выход и ролевые справочники. [Спецификация и план S01-R3](START_HERE.md)

## Запуск

Нужны Docker Engine с Linux-контейнерами, Compose v2.24.4+ и Python 3.10+. На Windows используйте `py -B` вместо `python3`. JDK, Maven, Node.js, PostgreSQL, Chromium и k6 для контейнерных команд устанавливаются через образы.

```sh
python3 tools/dev.py up
python3 tools/dev.py seed
python3 tools/dev.py logs
python3 tools/dev.py down
```

Откройте **http://127.0.0.1:8080**. Страница показывает результат запроса к `/actuator/health/readiness`. `/actuator/health/liveness` подтверждает, что сервер отвечает. Readiness начинает возвращать `200 UP` после запуска Spring и миграций, затем проверяет соединение с БД.

Compose запускает профиль `demo` и публикует HTTP только на loopback. Порт можно задать переменной `APP_PORT` или через локальный `.env` по примеру `.env.example`. PostgreSQL хранит данные в именованном томе `service-requests_postgres-data`. Команда `down` сохраняет том. Схема создаётся автоматически при старте.

### Демонстрационные аккаунты

`seed` отдельной командой добавляет синтетические записи в демонстрационную БД. Повторный запуск сохраняет ранее внесённые изменения. Для входа используйте общий демонстрационный пароль `Demo-T02-2026!`.

| Логин | Роль и область |
|---|---|
| `requester` | Заявитель с двумя доступными проектами и двумя услугами. |
| `requester.other` | Заявитель отдельного проекта «Логистический пилот». |
| `executor.it`, `executor.transport` | Исполнители ИТ-службы и транспорта. |
| `manager.it`, `manager.transport` | Руководители ИТ-службы и транспорта. Каждый видит активных исполнителей своей службы. |
| `org.manager` | Руководитель организации. |

Браузер запрашивает CSRF для каждого входа или выхода. Вход меняет ID сеанса и инвалидирует прежний токен. При следующей операции используется новый токен. После перезапуска backend нужно снова войти. Формы заявок появятся в T03, нагрузочные записи — в T09.

Вне demo URL и учётные данные БД задаются через `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` и `SPRING_DATASOURCE_PASSWORD`. Для такого развёртывания ADR-02 требует HTTPS. Профиль по умолчанию выставляет `Secure`, `HttpOnly` и `SameSite=Lax` для cookie сеанса.

### Разработка SPA

Для горячей перезагрузки установите Node.js 24.16.x, запустите Compose, затем выполните команды в `frontend/`. В PowerShell команды также доступны через `npm.cmd`.

```sh
npm ci
npm run dev
```

Vite проксирует `/api` и readiness на `http://127.0.0.1:8080`. Если поменяли `APP_PORT`, передайте Vite адрес через `DEV_BACKEND_URL`.

## Автоматические проверки

GitHub Actions и локальная разработка используют `python3 tools/dev.py verify`. Проверки создают отдельный Compose-проект с уникальным именем и удаляют его контейнеры и тестовый том после завершения. Testcontainers поднимает собственный PostgreSQL через Docker Engine.

| Аргумент `tools/dev.py` | Что выполняет |
|---|---|
| `build` | Собирает образ приложения с Vite SPA и Spring Boot JAR. |
| `format-check` | Prettier и Spotless. |
| `lint` | ESLint и Javac с `-Xlint` и `-Werror`. |
| `typecheck` | TypeScript в strict mode. |
| `unit` | JUnit и React Testing Library с Vitest. |
| `integration` | Maven Verify с PostgreSQL через Testcontainers. Проверяет четыре роли, каталог, CSRF, истечение сеанса и повтор seed. |
| `e2e` | Chromium проверяет readiness, вход, каталог, перезагрузку страницы и выход через упакованную SPA. |
| `smoke` | Чистый запуск и E2E, проверка readiness при остановленной БД, сохранение истории миграций после пересоздания контейнеров. |
| `benchmark` | k6 проверяет успешность трёх HTTP-ответов readiness. Нагрузочный профиль AC14 относится к T09. |
| `verify` | Форматирование, lint, typecheck, unit, интеграционные тесты, сборка и smoke. |

Если запускаете SQL-эксперименты отдельно, задайте одноразовое имя проекта, например `docker compose -p service-requests-sandbox up -d --wait`. Выберите свободный `APP_PORT`, если demo уже работает. После проверки команда `docker compose -p service-requests-sandbox down --volumes` удаляет данные только этого изолированного проекта.

Версии образов и их digest зафиксированы в Dockerfile и Compose. Java-зависимости закрепляет Spring Boot BOM и конфигурация Maven. npm устанавливает зависимости из `package-lock.json` через `npm ci`.

[Результаты T01](docs/reviews/03-t01-foundation.md) · [Результаты T02](docs/reviews/04-t02-access-and-catalog.md)
