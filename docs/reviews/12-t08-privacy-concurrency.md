# T08. Приватность, ошибки и гонки

## Вход и границы

База — `2c7f68bf394744fdb97f993c8ee79bfd4b1d5986`. Редакция — S01-R3 от 02.12.2026. SHA-256 спецификации, технического плана и плана проверок совпали с реестром решений. Утверждённый `tasks.md` воспроизведён из `e5949f4`, последующие изменения в нём ограничены записями о приёмке T03–T07. [Реестр решений](../decisions/product-decisions.md#утверждённый-снимок-s01-r3) · [Граф и приёмка зависимостей](../drafts/tasks.md#статус-выполнения)

Приёмка T03, T04, T05, T05B, T06 и T07 подтверждена записями о независимом ревью и выполненных проверках. В базе уже есть отдельное исправление T03-R02 и T03-R05 с вердиктом **APPROVED**. SHA-256 шести файлов исправления повторно вычислен из Git и совпал с принятым `121bf474f78be6233ea7f4af17b28eaf23a27d9dd0aa0b4f331613ec86e49d71`. [Результаты T03-R02/R05](11-t03-request-debt.md)

Объём T08 — FR07, FR08, FR11, FR12 и AC08, AC09, AC12, AC13. План — сверить серверные проекции и приоритет ошибок, воспроизвести найденные дефекты, дополнить гонки и откаты, прогнать штатные проверки и передать снимок в режиме чтения. Готовность к приёмке требует проверок на PostgreSQL и Chromium, `git diff --check`, доказательств на точном снимке и независимого вердикта. [Критерии и протоколы](../drafts/verification.md)

## Изменения и решения

| Файл | Изменение |
|---|---|
| [RequestWorkflow.java](../../backend/src/main/java/com/servicerequests/requests/workflow/RequestWorkflow.java) | По завершении блокирующей проверки каталога создание перечитывает текущую учётную запись в транзакции. Деактивация даёт `401 UNAUTHENTICATED`, смена роли даёт `403 FORBIDDEN`. В обоих случаях откатывается резерв ключа. Использован тот же серверный источник прав, что и в остальных командах. |
| [TransitionForms.tsx](../../frontend/src/pages/requests/TransitionForms.tsx) · [SessionPanel.tsx](../../frontend/src/pages/session/SessionPanel.tsx) | Карточка руководителя организации скрывает формы, включая незавершённое намерение в хранилище браузера. После подтверждённой сервером смены роли интерфейс заново получает карточку и связанные данные. Права записи остаются серверными. |
| [RequestCreationIT.java](../../backend/src/test/java/com/servicerequests/RequestCreationIT.java) | Репродукция отзыва прав во время создания, матрица списков, счётчиков, карточек, истории и записей, RG-06 при утрате видимости события, обе очередности комментария и приёмки, очередь замены предложения на границе срока. |
| [lifecycle.spec.ts](../../frontend/e2e/lifecycle.spec.ts) | Chromium проверяет режим чтения при наличии сохранённой пишущей команды и повторную загрузку карточки и истории при смене роли того же аккаунта. Тест меняет роль в `/api/me` с сохранением ID. Обе проекции карточки и истории поступают от реального API. |
| [dev.py](../../tools/dev.py) | Штатный smoke повторно загружает демоданные после создания и изменения пользовательских заявок браузером. Сверяет снимок заявок, связанных данных, истории и ключей до и после повтора. |

Схема PostgreSQL и форматы API сохранены. Для гонок используются независимые соединения PostgreSQL и проверяемые ожидания блокировок. Матрица применяет утверждённые DTO, роли и приоритет 404/409 по RG-06. [Контракт S01-R3](../drafts/plan.md#http-api) · [Уточнение RG-06](../decisions/product-decisions.md)

## Матрица FR/AC

| FR / AC | Проверки |
|---|---|
| FR07, FR11 · AC08 · BR15–BR16 | `RequestCreationIT.concurrentAndSequentialRetriesReturnTheOriginalEffect`, `assignmentSerializesRetriesAndCompetingVersionsOnPostgres`, `t05SameProblemHasIndependentAcceptancesAndValidatesTransitionBodies`, `t05bCommentVisibilityAppliesBeforePaginationAndOnReplayAfterReassignment`, `t08ReplayChecksBothObjectsAndTheCurrentVisibilityOfTheOriginalEvent`. E2E в `requests.spec.ts`, `assignment.spec.ts` и `lifecycle.spec.ts` проверяет потерянный ответ, перезагрузку, повторный вход и изоляцию аккаунтов. |
| FR08 · AC09 · BR11–BR13, BR16, BR18 | `AuthCatalogIT` проверяет 401, 403, CSRF, ротацию, истечение и выход. `RequestCreationIT.t08AppliesTheSameAccessMatrixToListTotalsCardsHistoryAndWrites` проверяет области, видимые totals до пагинации, закрытые поля, одинаковую ошибку 404, запрет поиска и записи руководителем организации. `assignmentValidatesRolesTargetsVersionAndIdempotencyWithoutLeakingHiddenRequests` и `t08ReplayChecksBothObjectsAndTheCurrentVisibilityOfTheOriginalEvent` подтверждают обе стороны RG-06. `RequestOverviewIT` и Chromium покрывают три режима сводки, полный просмотр обсуждения и отсутствие форм записи. |
| FR07, FR08, FR11 · AC12 · BR15–BR16 | `t08CreationRechecksTheCurrentAccountAfterWaitingForTheCatalog`, `t05AcceptAndReturnSerializeInBothOrdersAndAcceptanceAtDeadlineIsOnTime`, `t05SubmissionRacesReassignmentAndRetryOnPostgres`, `t05bSerializesDiscussionWithAnswerRefusalAndReassignmentInBothOrders`, `t06SerializesDeadlineCommandsAgainstOneAnotherAndLifecycleTransitions`, `t06MeasuresProposalExpiryAfterAcquiringThePostgresLock`. `aFailureAtCommitRollsBackRequestAuditAndReservation`, `assignmentCommitFailureRollsBackVersionAuditAndKey`, `t05CommitFailureRollsBackRevisionAndAllowsTheSameIntentToRetry`, `t05bCommitFailureRollsBackCommentAndRefusalAndAllowsRetry` и `t06CommitFailureRestoresTheProposalClarificationAndIdempotencyKey` проверяют откат записей с повтором исходных ключей. Smoke повторяет команды после перезапуска PostgreSQL и приложения. |
| FR12 · AC13 | [Штатный verify](../../tools/dev.py) выполняет сборки, автоматические проверки на чистой БД, старт с Flyway и readiness, Chromium с двумя формами, повтор seed и перечитывание сохранённой истории и ключей после пересоздания контейнеров. `AuthCatalogIT.repeatSeedPreservesModifiedRowsAndDoesNotDuplicateAccounts` дополняет smoke проверкой учётных записей. |

## Результаты проверок

### PostgreSQL, RED

```powershell
docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name service-requests-t08-red-pg run --build --no-deps --rm -T backend-integration mvn -B -ntp '-Dit.test=RequestCreationIT#t08CreationRechecksTheCurrentAccountAfterWaitingForTheCatalog' verify
```

Код `1`. Обе репродукции на PostgreSQL 17.9 вернули `201` вместо `401` после деактивации и вместо `403` после смены роли. Пять серверных unit/контрактных тестов в этом вызове прошли.

### Chromium, RED

```powershell
$compose = @('-f','compose.yaml','-f','compose.checks.yaml','--env-file','.env.example','--project-name','service-requests-t08-red-ui')
docker compose @compose up --build --wait --wait-timeout 150 db app
docker compose @compose run --no-deps --rm -T app --spring.profiles.active=demo,demo-seed --spring.main.web-application-type=none
docker compose @compose run --build --no-deps --rm -T e2e npx playwright test -g 'read-only with a saved write intent'
```

Код `1` у Playwright. В карточке руководителя организации появилась одна область «Действия по заявке» вместо ожидаемых нуля.

### Первый общий verify, GREEN

`py -B tools/dev.py verify` → код `0`. Изолированный Compose-проект `service-requests-check-0ad97b23d40e`, Docker Desktop 29.9.3. Прошли форматирование, lint, проверка типов, сборки, 2 Vitest и 5 серверных unit/контрактных тестов. Все 55 интеграционных тестов прошли на PostgreSQL 17.9, в том числе обе репродукции отзыва прав. Все 21 Chromium E2E прошли в Playwright 1.58.2, включая сценарий сохранённого намерения. Smoke подтвердил готовность, применение Flyway V1–V7, повтор seed, сохранность данных и прежние ID при повторах после пересоздания PostgreSQL и приложения. Локальный прогон использует ту же команду, что и workflow Verify.

### Chromium, RED по замечанию ревью

С теми же шагами запуска, что и первый Chromium RED, использован изолированный проект `service-requests-t08-role-red`. Для проверки чувствительности теста временно применён ключ `Outlet` только по ID аккаунта. `docker compose @compose run --build --no-deps --rm -T e2e npx playwright test -g 'same account becomes read-only'` → код `1`. Режим чтения отобразился, но карточка осталась со старой проекцией, в которой отсутствовал заголовок «Длительность». Исходный ключ, включающий роль, восстановлен.

### Chromium, целевой GREEN по замечанию ревью

С теми же шагами запуска использован изолированный проект `service-requests-t08-role-green`. `docker compose @compose run --build --no-deps --rm -T e2e npx playwright test -g 'same account becomes read-only|read-only with a saved write intent'` → код `0`, 2 теста прошли. Проверены свежая карточка, внутреннее обсуждение в обновлённой истории и отсутствие форм записи после смены роли.

### Повторный verify

Промежуточный `py -B tools/dev.py verify` в проекте `service-requests-check-ebd240d18b1d` выполнил 55 интеграционных PostgreSQL и 22 Chromium теста. Прогон прервался на пересоздании контейнеров в smoke, код завершения не получен. Изолированное окружение удалено штатной командой Compose перед новым запуском.

### Итоговый verify

`py -B tools/dev.py verify` → код `0` в чистом проекте `service-requests-check-ff16b56c2798`. Прошли форматирование, lint, typecheck, сборки, 2 Vitest, 5 серверных unit/контрактных тестов, 55 интеграционных тестов на PostgreSQL 17.9 и 22 Chromium E2E. Smoke подтвердил готовность, Flyway V1–V7, сохранность данных при повторном seed и после пересоздания PostgreSQL и приложения, а также прежние ID при повторах сохранённых команд. Итоговый журнал — `service-requests-t08-verify-confirmed.log`, код выхода дополнительно сохранён в `service-requests-t08-verify-confirmed.exit`.

### Git whitespace

`git diff --check` → код `0`. Для нового отчёта `git diff --no-index --check -- NUL docs/reviews/12-t08-privacy-concurrency.md` не вывел диагностик пробельных ошибок.

## Снимок для ревью

SHA-256 итогового снимка из шести файлов реализации, тестов и smoke — `55d6d499130928cb24acd5d41e4e87c3008891c14579e6b40719c3f625b9ea0e`. Первая строка манифеста — `base <полный SHA>`. Остальные строки содержат SHA-256 содержимого с LF, два пробела и путь с `/`. Пути сортируются посимвольно с учётом регистра. Весь манифест сохраняется в UTF-8 с завершающим LF. Документация сверяется отдельно. Манифесты `service-requests-t08-manifest.txt` и `service-requests-t08-final-manifest.txt`, журналы первоначальных прогонов и повторных проверок `service-requests-t08-*.log` сохранены в приватном `checks/` рядом с реестром сессий.

## Независимое ревью

Первый просмотр снимка `e219593f…acd2ea57` — **CHANGES REQUESTED**. Единственное замечание P2 по AC09 касалось браузерного доказательства. Сценарий проверки сохранённой команды входил сразу как руководитель организации и проходил бы при ключе маршрута только по ID аккаунта. Ревьюер независимо сверил исходный SHA-256, `git diff --check`, утверждённые контрольные суммы S01-R3 и закрытие T03-R02/R05. Остальные части T08 проверены статически. Запуск `3d9d21be-96c7-405d-99ac-0ce8021eb1c0`, нативная сессия `01a2379b-3190-7c30-8321-0a5134872755`. [Протокол ревью](../../prompts/02-review.md) · [Реестр сессий](../agent-evidence.md)

Повторная статическая проверка итогового снимка `55d6d499…b9ea0e` — **APPROVED**. Замечание P2 закрыто, новых замечаний нет. Ревьюер подтвердил чувствительность сценария к ключу `Outlet`, работу двух проекций реального API, отсутствие форм записи и все шесть контрольных сумм. Независимый `git diff --check` завершился с кодом `0`. Динамические проверки выполнил владелец изменений. Запуск `f149773e-e61c-4e2b-9ed9-e064c0903116`, нативная сессия `01a237b3-ed81-79c3-bf9f-268f66a803c2`, родительский запуск — первое ревью T08. Снимок передан на приёмку кандидата в текущем рабочем дереве.

## Технический долг и готовность к T09

- T03-R02 и T03-R05 закрыты. T03-R04 остаётся запланированным до продуктового прогона T10. T04-R01 и T04-R02 сохраняют согласованный статус допустимого долга. [Т03](05-t03-request-creation.md#приёмка-t03) · [Т04](06-t04-request-assignment.md#допустимый-технический-долг)
- Схема осталась на Flyway V7. Проверка обновления существующей схемы требуется при новых миграциях. В T08 проверяются чистая установка и сохранность уже записанных данных на V7 после повтора seed и перезапуска.
- Снимок прошёл функциональные проверки, необходимые для передачи в T09. Профиль T09 предусматривает фиксированный реестр из 5000 строк, 20 активных сессий, планы запросов, два измерения и пороги AC14. Доказательства производительности относятся к T09. [Профиль AC14](../drafts/verification.md#ac14--нагрузочный-профиль)

## Приёмка T08

**Принята и завершена 02.12.2026 по S01-R3.** Кандидат в рабочем чате принял снимок `55d6d499130928cb24acd5d41e4e87c3008891c14579e6b40719c3f625b9ea0e` по результатам независимого **APPROVED** и итогового `py -B tools/dev.py verify` с кодом `0`. Подтверждены AC08, AC09, AC12 и AC13 в границах T08. Перед коммитом сверены все шесть файлов принятого снимка. Кандидат поручил отправить коммит в `origin/main` и отложить начало T09 и T10. [Матрица FR/AC](#матрица-frac) · [Результаты проверок](#результаты-проверок) · [Независимое ревью](#независимое-ревью)
