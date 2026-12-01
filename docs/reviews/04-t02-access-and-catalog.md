# T02. Сеанс, каталог и демоданные

Вход — утверждённая редакция S01-R3 и [проверенный фундамент T01](03-t01-foundation.md). Базовый Git SHA `e5949f4d87142cb980e8426ec4398ade2bc1acbb`. Изменения T01 и T02 находятся в одном рабочем дереве. Чат Codex Desktop — `01a233cb-da4b-78f3-9c40-da2db4695bea`, ход T02 — `01a233ed-ce13-71f0-be1c-62446b51b4bd`. [Правила учёта S02](../agent-evidence.md)

Снимок 53 изменённых и новых файлов — `adf548aa23943bacd0fe545b9a085c50e263e725404a1a22c922e4b6e5b71b9b`. Алгоритм совпадает с T01. Этот отчёт исключён из снимка.

Граница — FR01 и FR08 в части AC01, AC09 и AC13. T02 даёт анонимный CSRF, вход и выход, текущего пользователя, каталог заявителя и исполнителей для руководителя службы. Область доступа перечитывается из PostgreSQL на каждый защищённый запрос. Доступ к объектам заявок проверяется по мере реализации соответствующих срезов.

V2 добавляет таблицы аккаунтов и справочников. На каждую из двух фиксированных услуг заведена своя служба. Членство сотрудника имеет уникальный ключ по пользователю. Отдельная команда `seed` записывает демо-данные и маркер набора в одной транзакции.

## Проверки

| Команда | Фактический результат |
|---|---|
| `mvn -B -ntp '-Dit.test=AuthCatalogIT' verify` в отдельной копии T01 | RED, код 1. После запуска PostgreSQL и V1 анонимный запрос `GET /api/auth/csrf` получил 401 вместо 200. |
| `npm.cmd --cache .npm-cache run verify` в `frontend/` | Код 0. Prettier, ESLint, TypeScript, 2 теста Vitest и Vite build. |
| `mvn -B -ntp spotless:apply test-compile '-Dit.test=AuthCatalogIT' failsafe:integration-test failsafe:verify` | GREEN, код 0. 12 случаев на PostgreSQL 17.9 через Testcontainers. Проверены четыре роли, отсутствующий, чужой и старый CSRF, смена ID, удаление cookie, истечение сеанса, неверный пароль, закрытая форма входа, отзыв роли и активности, область проекта и службы, сохранность правки после повторного seed. |
| `py -B tools/dev.py e2e` | Код 0. В отдельной БД V2 и команда seed подготовили данные. Два сценария Chromium проверили readiness, неверный пароль, успешный вход, каталог, сохранение сеанса при перезагрузке страницы и выход. |
| Два вызова `py -B tools/dev.py seed` в отдельном Compose-проекте | Оба вызова вернули код 0. Первый применил миграции и установил набор. Второй распознал маркер и завершился без повторной записи. |
| `py -B tools/dev.py verify` с `COMPOSE_BUILD_CACHE` | Код 0. Прошли форматирование, lint, typecheck, 2 Vitest, 3 JUnit MVC, 16 интеграционных случаев на PostgreSQL и 2 сценария Chromium. Smoke подтвердил готовность после миграций, отказ readiness при остановленной БД и сохранность тома после пересоздания контейнеров. |
| `git diff --check` и `git diff --exit-code HEAD -- docs/drafts docs/input` | Код 0. Утверждённый комплект и исходное задание совпали с базой. |

## Изменённые файлы T02

- Серверные сеансы и доступ — `backend/src/main/java/com/servicerequests/auth/access/{Account,Accounts,SessionController,SecurityConfiguration}.java` и `backend/src/main/resources/application.yml`.
- Каталог и seed — `backend/src/main/java/com/servicerequests/catalog/CatalogController.java`, `backend/src/main/java/com/servicerequests/demo/{DemoSeed,DemoSeedCommand}.java`, `backend/src/main/resources/db/migration/V2__accounts_and_catalog.sql`, `backend/src/main/resources/demo/access-catalog.sql`.
- HTTP-проверки — `backend/src/test/java/com/servicerequests/{AuthCatalogIT,FoundationIT}.java`.
- SPA и Chromium — `frontend/src/shared/api/session.ts`, `frontend/src/pages/session/SessionPanel.tsx`, `frontend/src/pages/status/StatusPage.tsx`, `frontend/src/app/router.tsx`, `frontend/src/app/styles.css`, `frontend/e2e/session.spec.ts`.
- Запуск и документация — `tools/dev.py`, `README.md`, `AGENTS.md` и этот отчёт.

Доказательства локальные. Результат удалённого запуска GitHub Actions остаётся открытым. Вход для T03 — проверенные маршруты сеанса, субъект запроса и активный каталог заявителя. [План задач](../drafts/tasks.md#вертикальные-срезы)
