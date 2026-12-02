# T05. Уточнение, возврат и явная приёмка

Вход — утверждённая S01-R3 от 02.12.2026 и завершённая T04. Базовый SHA `a670252bdcf4a8a44cdd8aa011d8cb1a02f94a65` совпал с `origin/main`. T04 получила независимый **APPROVED**. Спецификация, технический план и план проверки совпали с утверждённой редакцией. Изменения плана задач после её утверждения относятся к записям о приёмке. Нативный чат реализации — `01a236a8-8f94-7343-978c-533e325db375`. [Реестр решений](../decisions/product-decisions.md#утверждённый-снимок-s01-r3) · [Приёмка T04](06-t04-request-assignment.md#приёмка-t04) · [Учёт S02](../agent-evidence.md#результат-сверки-s02-от-02122026)

## Контракт и технические решения

| Поверхность | Реализация T05 |
|---|---|
| Команды | `ask`, `answer`, `submit_result` принимают `{text,expectedVersion}`, `accept` — `{resultId,expectedVersion}`, `return` — `{resultId,reason,expectedVersion}`. Все ответы успеха — `200 Mutation`. `entityId` заполнен ID нового интервала или новой ревизии для `ask` и `submit_result`. Повтор возвращает прежние ID и текущую разрешённую карточку. |
| Авторизация и запись | Область чтения и актуальная роль проверяются после блокировки заявки. Порядок проверок новой команды — полномочия, версия, состояние, целевой ID. Для чужой заявки или утраченной области применяется тот же `404`, что для отсутствующей заявки. Версия, состояние, интервал или ревизия, событие и запись ключа фиксируются одной транзакцией. Сохраняется правило RG-06. |
| Проекция карточки и списка | `WAITING_CLARIFICATION` выдаёт `ANSWER_CLARIFICATION` и `CLARIFICATION_REQUIRED`. `WAITING_ACCEPTANCE` выдаёт `REVIEW_RESULT` и `ACCEPTANCE_REQUIRED`. В обоих случаях следующий шаг за автором. После возврата `REWORK_RESULT` становится основным шагом исполнителя до новой передачи, с приоритетом активного уточнения. У принятой заявки `nextAction:null`, `availableActions:[]`, сохранённые `terminalAt` и `terminalLate`. |
| Ревизия и время | `result:{id,text,submittedAt}` виден на приёмке и после принятия. В `IN_PROGRESS` возвращённые ревизии читаются из истории. `acceptanceOver24h` вычисляется по единому серверному `asOf` и времени текущей передачи, без записи события. Сигнал `ACCEPTANCE_OVER_24H` получают текущий исполнитель и руководитель службы. Автор получает `REVIEW_RESULT` сразу. Длительности служебных ролей учитывают открытые и закрытые интервалы и останавливаются на приёмке. |
| События | `CLARIFICATION_ASKED/ANSWERED` содержат `{intervalId,text}`. `RESULT_SUBMITTED` содержит `{resultId,revisionNumber,text}`, `RETURNED` — `{resultId,reason}`, `ACCEPTED` — `{resultId,effectiveDueAt,dueKind,terminalLate}`. История отдаёт разрешённые поля, сервер хранит субъекта, корреляцию, прежний и новый статус и связи с дочерними строками. |
| SPA | Действия берутся из `availableActions`. Потерянный ответ восстанавливается под той же учётной записью, включая приёмку после перехода в терминальное состояние и после смены серверной сессии. При конфликте форма сохраняет текст, перечитывает карточку и требует заново подтвердить действие. Поле с ошибкой связано с сообщением и получает фокус. |

[Контракт S01-R3](../drafts/plan.md#http-api) · [Миграция V5](../../backend/src/main/resources/db/migration/V5__request_lifecycle.sql) · [Workflow](../../backend/src/main/java/com/servicerequests/requests/workflow/RequestWorkflow.java) · [Формы переходов](../../frontend/src/pages/requests/TransitionForms.tsx)

## Матрица FR/AC

| FR | AC в границах T05 | Автоматическое доказательство |
|---|---|---|
| FR02 | AC02 — перенос назначения при уточнении и приёмке, включая обе стороны границы 24 часов | PostgreSQL `t05ClarificationMeasuresTwoIntervals…`, `t05ReassignmentPreservesAcceptanceClock…`, `t05SubmissionRacesReassignmentAndRetryOnPostgres`. Chromium — ИТ-путь с переназначением. |
| FR03 | AC03 — 5/2/3 часа, запрет передачи в уточнении, ответ закрывает интервал, календарная просрочка и ожидание приёмки | PostgreSQL `t05ClarificationMeasuresTwoIntervals…` и `t05AcceptAndReturnSerialize…`. Chromium — вопрос и ответ с клавиатуры. |
| FR04 | AC04 и AC05 — граница 24 часов и явная приёмка до и после отметки, возврат с причиной, новый отсчёт и ID ревизии, запрет терминальных переходов | Unit `acceptanceAttentionIncludesTheFirstMillisecondAtTheUtcBoundary`. PostgreSQL `t05ReassignmentPreservesAcceptanceClock…` и `t05AcceptAndReturnSerialize…`. Chromium — ИТ и подтверждённые параметры поездки. |
| FR07, FR11 | AC08 — повтор с исходными ID и текущей карточкой, одинаковое намерение, потеря области, два автора и две приёмки | PostgreSQL `t05SubmissionRacesReassignmentAndRetryOnPostgres`, `t05CommitFailureRollsBackRevision…`, `t05SameProblemHasIndependentAcceptances…` и проверка канонизации в `t05ClarificationMeasuresTwoIntervals…`. Chromium — потеря ответа после коммита, reload, повторный вход и изоляция другого аккаунта. |
| FR02, FR04, FR11 | AC09 — область службы, автора, текущего исполнителя, организационный режим чтения и CSRF | PostgreSQL `t05ReassignmentPreservesAcceptanceClock…`, `t05SubmissionRacesReassignmentAndRetryOnPostgres`, `t05SameProblemHasIndependentAcceptances…` и ранее существовавшая матрица команд T03/T04. Chromium — потеря доступа прежнего исполнителя. |
| FR03, FR04, FR10 | AC11 — ответственный и следующий шаг, причина ожидания, сигналы, клавиатура и ошибки | PostgreSQL `t05ClarificationMeasuresTwoIntervals…`, `t05ReassignmentPreservesAcceptanceClock…`, `t05SameProblemHasIndependentAcceptances…`. Chromium — обязательное поле, история, устаревшая версия и повторная явная приёмка. |
| FR07, FR11 | AC12 — две очередности `accept↔return`, `reassign↔submit_result`, повтор, откат и перезапуск | PostgreSQL `t05AcceptAndReturnSerialize…`, `t05SubmissionRacesReassignmentAndRetryOnPostgres`, `t05CommitFailureRollsBackRevision…`. Smoke — сравнение сохранённых данных и HTTP-повтор приёмки после пересоздания контейнеров. |

[PostgreSQL](../../backend/src/test/java/com/servicerequests/RequestCreationIT.java) · [Unit](../../backend/src/test/java/com/servicerequests/requests/workflow/RequestTimingTest.java) · [Chromium](../../frontend/e2e/lifecycle.spec.ts) · [Smoke](../../tools/dev.py)

## Проверки и снимок

Код, миграция, тесты и smoke относятся к 17 изменённым и новым файлам под `backend/`, `frontend/` и `tools/`. SHA-256 манифеста итогового снимка — `e4adc05157fef2d9da66c4809cfb509e14bef5d6abda4ba1521b8c6a00b7dceb` на базе `a670252bdcf4a8a44cdd8aa011d8cb1a02f94a65`. Манифест начинается со строки `base <SHA>`. Далее для каждого пути в сортировке записаны SHA-256 содержимого с LF, два пробела и путь. Манифест в UTF-8 с LF. Документация процесса сверяется отдельно.

Среда — Windows и Docker Desktop 29.9.3 с Linux-контейнерами, PostgreSQL 17.9 через Testcontainers и Compose, Chromium в образе Playwright 1.58.2. Манифесты и журналы проверок находятся в приватном реестре `phase-links/T05-checks` вне Git. У серверных RED и первоначального GREEN вывод команд зафиксирован в нативном чате реализации. Сценарий миграции и его журнал находятся рядом с остальными проверками.

| Проверка | Фактический результат |
|---|---|
| RED `docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example -p service-requests-t05-red run --rm --no-deps backend-integration mvn -B -ntp '-Dit.test=RequestCreationIT#t05*' verify` после сборки `backend-integration` | Код 1. Все 4 теста дошли до PostgreSQL и HTTP. `ask` и `submit_result` получили 403 от исходного набора доступных маршрутов. |
| GREEN та же команда с `-p service-requests-t05-green` и новой сборкой `backend-integration` | Код 0. 4 целевых интеграционных и 4 JUnit unit-теста прошли. Первая попытка сборки GREEN выявила неоднозначную ссылку метода маппера истории. После переименования маппера тесты запустились и прошли. |
| `py -B tools/dev.py e2e` на исходном снимке | Код 0. Все 14 тестов прошли, из них 3 T05 и 11 регрессий T01–T04. |
| RED перед исправлением SPA, `py -B tools/dev.py e2e` с расширенными сценариями | Код 1. Два сценария воспроизвели дефекты. После 409 поле причины возврата очистилось. После смены серверной сессии повтор вернул 403, форма не предложила вход под исходным аккаунтом. Журнал `e2e-before-ui-fix.log`. |
| GREEN `py -B tools/dev.py e2e` на итоговом снимке | Код 0 в `service-requests-check-e547a32c9b6c`. Все 14 Chromium E2E прошли. Расширенные тесты подтвердили сохранение черновика после 409 и исходного ключа после 403 на сменившейся сессии. Журнал `e2e-final.log`. |
| Миграция `py -B <phase-links/T05-checks/verify-v4-upgrade.py> <phase-links/T05-checks>` | Код 0. Базовый образ собран из `git archive` коммита T04. На V4 создана и назначена заявка через API. При переходе на V5 на том же PostgreSQL сохранились данные, история и исходные ID повторов создания и назначения. Через API на мигрированной записи передана ревизия и выполнена приёмка с версией 4. |
| `py -B tools/dev.py verify` на исходном снимке | Код 0 в `service-requests-check-04594000ab5d`. Прошли форматирование, линтеры, проверка типов, сборка, 2 Vitest, 4 JUnit, 33 PostgreSQL IT и 14 Chromium E2E. Smoke подтвердил повтор назначения и приёмки после пересоздания PostgreSQL и приложения с прежним томом. Хеши заявок, событий, ключей, интервалов и ревизий совпали. |
| Первый проход `py -B tools/dev.py verify` после правок SPA | Код 1. Spotless прерван из-за TLS-сбоя Maven Central при загрузке артефакта `com.google.guava:listenablefuture`. Журнал `verify-final-tls-error.log`. |
| Итоговый `py -B tools/dev.py verify` | Код 0 в `service-requests-check-b9fb0676a782`. Форматирование, линтеры, проверка типов, сборка, 2 Vitest, 4 JUnit, 33 PostgreSQL IT, 14 Chromium E2E и smoke с перезапуском прошли. Сверены сохранённые записи и повторы назначения и приёмки. Журнал `verify-final.log`. |
| Проекция истории, `py -B <phase-links/T05-checks/verify-history-projection.py>` | Код 0 в `service-requests-check-b9abf6348ca9`. Изолированный PostgreSQL и HTTP подтвердили точный набор полей всех новых событий T05 и порядок событий для автора, руководителя службы и руководителя организации. Журнал `history-projection.log`. |
| `git diff --check` | Код 0. |

## Изменённые файлы

- Серверные команды и проекции — `CreateRequest.java`, `RequestAssignment.java`, `RequestTransition.java`, `RequestController.java`, `RequestWorkflow.java`, `RequestStore.java`, `RequestViews.java`. [Пакет workflow](../../backend/src/main/java/com/servicerequests/requests/workflow)
- Защита маршрутов и контракт ошибки — `SecurityConfiguration.java`, `ApiProblem.java`. [Пакет приложения](../../backend/src/main/java/com/servicerequests)
- Данные и тесты — `V5__request_lifecycle.sql`, `RequestCreationIT.java`, `RequestTimingTest.java`. [Миграция](../../backend/src/main/resources/db/migration/V5__request_lifecycle.sql) · [Серверные тесты](../../backend/src/test/java/com/servicerequests)
- SPA и Chromium — `requests.ts`, `RequestPages.tsx`, `TransitionForms.tsx`, `lifecycle.spec.ts`. [API-клиент](../../frontend/src/shared/api/requests.ts) · [Страницы заявок](../../frontend/src/pages/requests) · [E2E](../../frontend/e2e/lifecycle.spec.ts)
- Smoke и документация — `tools/dev.py`, `README.md`, `docs/drafts/tasks.md` и этот отчёт. [Smoke](../../tools/dev.py) · [README](../../README.md) · [План задач](../drafts/tasks.md)

## Границы и передача

T05B отвечает за отказ, закрытие интервала при отказе и комментарии. T06 отвечает за предложения, согласованные сроки и их интеграцию с передачей результата. В T05 эффективный срок берётся из запрошенного. Технический долг T03/T04 остаётся на согласованных этапах. Следующая зависимая задача после приёмки T05 — T05B. Затем граф требует T06 и T07. [План задач](../drafts/tasks.md#зависимости-и-передача)

Исходный снимок `62a09f97db6f58fff8321cc6301d34def8c9f628fed0d15da92d156aca115997` передан на независимое ревью 02.12.2026 в режиме `read-only`. Запуск `8852c83b-633b-4a42-a8ba-25e8688edd88`, нативная сессия `01a236b7-f48d-71b2-828c-5c22a3ad1860`. После проверки обработки 409/403 внесены изменения в три файла SPA и E2E. Повторное ревью итогового снимка зарегистрировано запуском `efa8bc08-373b-4614-abfe-ea3926b65b2e`, нативная сессия `01a236c6-de1f-7652-bfc8-51296b107e8c`. [Протокол учёта](../agent-evidence.md)

Первый вердикт — **CHANGES_REQUIRED** для исходного снимка. Два замечания P1 касались черновика после 409 и исходного ключа после 403 при смене аккаунта (AC08, AC09, AC11). Оба воспроизведены и исправлены. Ревьюер подтвердил серверные инварианты по коду и отдельно указал, что сам контейнерные проверки не запускал. Результаты владельца приведены в таблице проверок.

Повторное независимое ревью завершилось 02.12.2026 с вердиктом **APPROVED** для итогового снимка `e4adc05157fef2d9da66c4809cfb509e14bef5d6abda4ba1521b8c6a00b7dceb`. Ревьюер воспроизвёл SHA-256 по 17 путям, проверил исправления и `git diff --check`. Песочница ограничила прямое чтение приватных манифестов. Владелец отдельно сверил оба манифеста, подтвердив совпадение 14 файлов вне исправлений, и выполнил итоговый `verify`.

## Приёмка T05

**Принята и завершена 02.12.2026 по S01-R3.** Кандидат принял реализацию на основании независимого **APPROVED** в нативном чате `01a236a8-8f94-7343-978c-533e325db375`. Перед коммитом сверены 17 файлов с утверждённым манифестом и состав изменений по Git. Результаты проверок относятся к этому снимку. Полный SHA коммита связывается с чатом реализации и обеими сессиями ревью в приватном реестре. Зависимость для T05B закрыта. [План задач](../drafts/tasks.md#статус-выполнения) · [Протокол учёта](../agent-evidence.md)
