# Дополнительные доказательства ручной проверки T10

Это дополнение подготовлено после независимого ревью. Три скрипта содержат команды фактического прогона и идентификаторы одноразового Compose-проекта, loopback-порта и синтетической заявки. Содержимое исходников приложения идентифицирует [манифест рассмотренного снимка](../MANIFEST.sha256). Для дополнения есть отдельный [манифест](MANUAL.sha256).

Для повтора создайте собственный проект с уникальным именем и пустой БД. Из чистой копии запустите следующие команды с именем нового тестового проекта.

```powershell
docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name <project> up --build --wait --wait-timeout 150 db app
docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name <project> run --no-deps --rm -T app --spring.profiles.active=demo,demo-seed --spring.main.web-application-type=none
docker compose -f compose.yaml -f compose.checks.yaml --env-file .env.example --project-name <project> port app 8080
```

Для работы используйте копии скриптов во временном каталоге. В `aged.py` подставьте имя своего одноразового проекта. Укажите временный каталог в `T10_WORK` и запустите `py -B <временный каталог>/aged.py` из корня репозитория. Скрипт проверяет восемь демовходов и меняет время только у созданной им тестовой записи. В `ui.js` подставьте loopback-порт, а объект с `address`, `id` и `resultId` в начале `aged-ui.js` замените содержимым созданного `aged-fixture.json`. Указанный пароль относится к публичному демонабору.

Во временном каталоге запустите браузер и две проверки. При исходном прогоне использовался Playwright CLI 0.1.25 с Microsoft Edge.

```powershell
npx.cmd --yes --package @playwright/cli@0.1.25 playwright-cli -s=t10-qa open --browser=msedge http://127.0.0.1:<port>
npx.cmd --yes --package @playwright/cli@0.1.25 playwright-cli -s=t10-qa run-code --filename ui.js
npx.cmd --yes --package @playwright/cli@0.1.25 playwright-cli -s=t10-qa run-code --filename aged-ui.js
npx.cmd --yes --package @playwright/cli@0.1.25 playwright-cli -s=t10-qa close
```

Ожидаемые результаты — размеры окна и отсутствие горизонтального переполнения, клавиатурный вход, доступная связь сообщения ошибки с полем, открытая просрочка и внимание после 24 часов, явная приёмка. Повторить показ приёмки можно с новой синтетической заявкой. [Фактические результаты](../checks.txt)

Архив `verify-final.log.gz` содержит полный вывод успешного `py -B tools/dev.py verify` после удаления управляющих последовательностей терминала и одной строки со сведениями об учётных данных. SHA-256 неизменённого локального вывода указан в `raw-verify.sha256`. Это журнал продуктовых проверок, отдельный от метаданных агентских сессий.
