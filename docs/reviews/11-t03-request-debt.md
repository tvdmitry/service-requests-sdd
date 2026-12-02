# T03-R02 и T03-R05 по S01-R3

База — `279b63142a8c1a5bd677f9a06d74ba133144fe1c` (T07). Приёмка T07 от 02.12.2026 зафиксирована в этом коммите. SHA-256 по 15 файлам реализации и тестов из Git совпал с принятым снимком `de5e3d8a1c149f394aea93e3a31ee920f23f6283066f48199ebb08954a1161fe`. [Приёмка T07](10-t07-organization-overview.md#приёмка-t07) · [Передача T08–T10](10-t07-organization-overview.md#передача-t08t10)

## Причины и исправления

| Замечание | Причина и изменение | Проверяемые требования |
|---|---|---|
| T03-R02 | MVC буферизовал всё тело в `byte[]` до проверки полей. Теперь контроллер создания сразу отклоняет заявленный размер свыше 65 536 байт и считывает из входного потока максимум 65 537 байт. При переполнении возвращает `400 BAD_REQUEST` до декодирования UTF-8, вызова workflow и резерва ключа. | BR02, BR15–BR16 · FR01, FR07, FR11 · AC01, AC08, AC12 |
| T03-R05 | Контроллер каталога и хранилище заявок отдельно задавали условия активности и членства. `RequestCatalog` использует общие SQL-предикаты при выдаче каталога и получении маршрута. Получение маршрута требует текущую транзакцию и сохраняет `FOR SHARE` на проекте, членстве и услуге. Повтор принятой заявки проверяет доступ к исходной записи. | BR01, BR04, BR12, BR15–BR16 · FR01, FR02, FR07, FR08, FR11 · AC01, AC08, AC09, AC12 |

Предел и ошибка R02 утверждены кандидатом 02.12.2026 как уточнение ADR-01. R05 реализован в доступных модулях S01-R3. Исправление является входом для независимой сверки T08 и не зависит от её реализации. [Решение R02](../decisions/product-decisions.md#t03-r02--предел-тела-при-создании-заявки) · [Журнал T03](05-t03-request-creation.md)

## Регрессии и проверки

- R02. Реальные HTTP/1.1 POST с `Content-Length` и с chunked-телом. 65 535 байт сырого UTF-8 и 65 536 байт с Unicode-экранированием приняты. Тело в 65 537 байт получило штатную ошибку, а число строк в `requests`, `request_events` и `idempotency_records` сохранилось. Тот же ключ с допустимым телом создал заявку. Ранее существующая регрессия UTF-8 проверяет повреждённые последовательности, UTF-16 и повтор с UTF-8 BOM.
- R05. При конкурентной деактивации проекта создание ждёт коммит и затем получает `422` по `projectId`. Деактивация услуги исключает её из каталога, соответствующая отправка получает `422` по `serviceCode`, отправка в другую службу работает. Снятие членства убирает проект из каталога и запрещает новое создание. Автор читает и повторяет прежнюю заявку с исходными ID. PostgreSQL подтверждает отсутствие дополнительных заявок, событий и ключей при отказах и повторе. Серверные проверки сеанса, ролей и CSRF входят в `AuthCatalogIT` и `RequestCreationIT`.

| Этап | Команда и результат |
|---|---|
| RED R02 и контроль исходного поведения R05 | `docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name service-requests-t03-debt run --build --no-deps --rm -T backend-integration mvn -B -ntp '-Dit.test=RequestCreationIT#enforcesRawCreateBodyLimitWithOrWithoutContentLength+catalogAndCreationAgreeAfterProjectOrServiceDeactivation+appliesObjectScopeToListsCardsAndHistory,AuthCatalogIT' verify` → код 1. На PostgreSQL 17.9 обе передачи в 65 537 байт дали 201 вместо 400. Остальные 14 интеграционных проверок прошли, включая исходные гарантии R05. |
| GREEN R02 | `docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name service-requests-t03-debt run --build --no-deps --rm -T backend-integration mvn -B -ntp '-Dit.test=RequestCreationIT#enforcesRawCreateBodyLimitWithOrWithoutContentLength+rejectsNonUtf8RequestsBeforeWritingAndAcceptsUtf8WithTheSameKey' verify` → код 0. Все три целевые проверки на PostgreSQL 17.9 прошли. |
| Итог после рефакторинга | `py -B tools/dev.py verify` → код 0 в изолированном проекте `service-requests-check-f4f1b8b93c9f`. Прошли форматирование, lint, проверка типов, сборки, 2 Vitest, 5 серверных unit/контрактных тестов и 50 PostgreSQL 17.9 интеграционных тестов. Прошли все 20 Chromium E2E, включая создание ИТ-заявки и восстановление транспортной заявки после потери ответа. Smoke подтвердил готовность, Flyway V7, сохранность данных и повторы команд после пересоздания PostgreSQL и приложения. |
| Whitespace | `git diff --check` → код 0. Дополнительный `git diff --no-index --check -- NUL <новый файл>` для каждого нового файла не выявил замечаний. |

[Регрессии PostgreSQL и HTTP](../../backend/src/test/java/com/servicerequests/RequestCreationIT.java) · [Роли и каталог](../../backend/src/test/java/com/servicerequests/AuthCatalogIT.java)

Журналы GREEN и итогового прогона сохранены в приватном каталоге `checks/` рядом с реестром. Имена — `service-requests-t03-debt-green.log` и `service-requests-t03-debt-verify.log`. RED зафиксирован в нативном журнале текущей сессии.

## Снимок для целевого ревью

SHA-256 снимка из 6 файлов реализации и тестов — `121bf474f78be6233ea7f4af17b28eaf23a27d9dd0aa0b4f331613ec86e49d71`. Протокол T07 использует строку `base <полный SHA>` и строки `<SHA-256 содержимого с LF>  <путь с />` для изменённых и новых файлов кода и тестов. Пути сортируются посимвольно с учётом регистра. Весь манифест кодируется в UTF-8 с LF, включая завершающий перевод строки. [Протокол снимка T07](10-t07-organization-overview.md#снимок-для-ревью)

- HTTP-граница — [RequestController.java](../../backend/src/main/java/com/servicerequests/requests/workflow/RequestController.java).
- Каталог и маршрутизация — [CatalogController.java](../../backend/src/main/java/com/servicerequests/catalog/CatalogController.java) · [RequestCatalog.java](../../backend/src/main/java/com/servicerequests/catalog/RequestCatalog.java) · [RequestWorkflow.java](../../backend/src/main/java/com/servicerequests/requests/workflow/RequestWorkflow.java) · [RequestStore.java](../../backend/src/main/java/com/servicerequests/requests/workflow/RequestStore.java).
- Интеграционные тесты — [RequestCreationIT.java](../../backend/src/test/java/com/servicerequests/RequestCreationIT.java).
- Документация процесса сверяется отдельно. [Реестр решений](../decisions/product-decisions.md)

## Независимое ревью и приёмка

**Независимое статическое ревью — APPROVED.** Замечаний P0–P3 нет. Ревьюер независимо пересчитал SHA-256 всех шести файлов, сверил базовый SHA, получил код 0 от `git diff --check` и подтвердил AC01, AC08, AC09 и AC12 в пределах исправлений. Запуск в режиме `read-only` зарегистрирован через `tools/session_audit.py` как `5a183d62-2028-4863-b691-57006b78f524`, нативная сессия — `01a23783-17ef-7f33-831e-eac3148184d3`. [Протокол ревью](../../prompts/02-review.md) · [Учёт сессий](../agent-evidence.md)

Динамические результаты PostgreSQL и Chromium относятся к прогону реализации. Конкурентный тест воспроизводит деактивацию проекта. Для услуги и членства интеграционные тесты проверили последовательные изменения, а ревьюер подтвердил блокировки этих строк по SQL.

02.12.2026 кандидат в рабочем чате поручил зафиксировать проверенный снимок в Git и отправить его в `origin/main`.
