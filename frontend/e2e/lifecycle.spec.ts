import { randomUUID } from "node:crypto";
import {
  expect,
  test,
  type APIRequestContext,
  type Page,
} from "@playwright/test";

const firstExecutor = "00000000-0000-4000-8000-000000000003";
const secondExecutor = "00000000-0000-4000-8000-000000000008";
const password = "Demo-T02-2026!";

async function loginApi(api: APIRequestContext, username: string) {
  const anonymous = await (await api.get("/api/auth/csrf")).json();
  const login = await api.post("/api/auth/login", {
    headers: { "X-CSRF-Token": anonymous.token },
    data: { username, password },
  });
  expect(login.ok()).toBe(true);
}

async function createRequest(
  api: APIRequestContext,
  transport = false,
  dueOffsetMs = 86_400_000,
) {
  await loginApi(api, "requester");
  const csrf = await (await api.get("/api/auth/csrf")).json();
  const created = await api.post("/api/requests", {
    headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
    data: {
      projectId: "00000000-0000-4000-8000-000000000101",
      serviceCode: transport ? "TRANSPORT" : "IT_SUPPORT",
      description:
        (transport ? "Поездка на выставку " : "Доступ к стенду ") +
        randomUUID(),
      requestedDueAt: new Date(Date.now() + dueOffsetMs).toISOString(),
      details: transport
        ? {
            pickup: "Офис",
            destination: "Выставка",
            tripAt: new Date(Date.now() + 172_800_000).toISOString(),
            passengerCount: 4,
          }
        : {
            issueType: "ACCESS",
            locationOrSystem: "Стенд",
            impact: "Нужен доступ",
          },
    },
  });
  expect(created.status()).toBe(201);
  return String((await created.json()).requestId);
}

async function signIn(page: Page, username: string) {
  await page.getByLabel("Логин").fill(username);
  await page.getByLabel("Пароль").fill(password);
  await page.getByRole("button", { name: "Войти", exact: true }).click();
}

async function switchTo(page: Page, username: string) {
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
  await signIn(page, username);
}

function button(page: Page, name: string) {
  return page.getByRole("button", { name, exact: true });
}

test("opens full read-only discussion from all overview views", async ({
  page,
  request,
}) => {
  test.setTimeout(45_000);
  const late = await createRequest(request, true, 8_000);
  const onTime = await createRequest(request);
  const open = await createRequest(request);
  async function post(
    id: string,
    endpoint: string,
    data: Record<string, unknown>,
    expectedStatus = 200,
  ) {
    const csrf = await (await request.get("/api/auth/csrf")).json();
    const response = await request.post(`/api/requests/${id}/${endpoint}`, {
      headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
      data,
    });
    expect(response.status()).toBe(expectedStatus);
    return response.json();
  }
  for (const [id, manager] of [
    [open, "manager.it"],
    [onTime, "manager.it"],
    [late, "manager.transport"],
  ] as const) {
    await loginApi(request, manager);
    await post(
      id,
      "comments",
      { text: `Публичное обсуждение ${id}`, visibility: "PUBLIC" },
      201,
    );
    await post(
      id,
      "comments",
      { text: `Внутреннее обсуждение ${id}`, visibility: "INTERNAL" },
      201,
    );
  }
  await expect
    .poll(
      async () =>
        (await (await request.get("/api/requests/" + late)).json()).openLate,
      { timeout: 15_000 },
    )
    .toBe(true);
  await post(late, "actions/refuse", {
    expectedVersion: 1,
    reason: "Поздний отказ",
  });
  await loginApi(request, "manager.it");
  await post(onTime, "actions/assign", {
    expectedVersion: 1,
    assigneeId: firstExecutor,
  });
  const result = await post(onTime, "actions/submit_result", {
    expectedVersion: 2,
    text: "Доступ восстановлен.",
  });
  await loginApi(request, "requester");
  await post(onTime, "actions/accept", {
    expectedVersion: 3,
    resultId: result.entityId,
  });

  await page.goto("/");
  await signIn(page, "org.manager");
  await page.getByRole("link", { name: "Сводка", exact: true }).click();
  const row = (id: string) => page.locator(`a[href="/requests/${id}"]`);
  const history = page.getByRole("region", { name: "История заявки" });
  async function checkDiscussion(id: string) {
    await row(id).focus();
    await page.keyboard.press("Enter");
    await expect(history.getByText(`Публичное обсуждение ${id}`)).toBeVisible();
    await expect(
      history.getByText(`Внутреннее обсуждение ${id}`),
    ).toBeVisible();
    await expect(page.getByText("Режим чтения", { exact: true })).toBeVisible();
    await expect(button(page, "Отправить комментарий")).toHaveCount(0);
    await expect(button(page, "Назначить исполнителя")).toHaveCount(0);
    await page.goBack();
  }
  await checkDiscussion(open);
  await page.getByLabel("Режим сводки").selectOption("LATE_COMPLETED");
  await expect(row(late)).toBeVisible();
  await expect(row(onTime)).toHaveCount(0);
  await checkDiscussion(late);
  await page.getByLabel("Режим сводки").selectOption("COMPLETED");
  await page.getByLabel("Исход").selectOption("ACCEPTED");
  await page.getByLabel("Услуга").selectOption("IT_SUPPORT");
  await expect(row(onTime)).toBeVisible();
  await expect(row(late)).toHaveCount(0);
  await row(onTime)
    .locator("..")
    .getByRole("button", { name: "Только проект «Технический форум»" })
    .click();
  await expect(page.getByLabel("Проект", { exact: true })).toHaveValue(
    "00000000-0000-4000-8000-000000000101",
  );
  await checkDiscussion(onTime);
  await expect(page.getByLabel("Исход")).toHaveValue("ACCEPTED");
});

test("keeps an organization manager's card read-only with a saved write intent", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  await loginApi(request, "org.manager");
  const { id: accountId } = await (await request.get("/api/me")).json();
  const savedText = `Сохранённый комментарий ${id}`;
  await page.addInitScript(
    ({ storageKey, key, text }) => {
      localStorage.setItem(
        storageKey,
        JSON.stringify({
          key,
          command: { action: "comment", input: { text, visibility: "PUBLIC" } },
        }),
      );
    },
    {
      storageKey: `request-transition:${accountId}:${id}`,
      key: randomUUID(),
      text: savedText,
    },
  );

  await page.goto(`/requests/${id}`);
  await signIn(page, "org.manager");
  await expect(page.getByRole("heading", { name: "Контакты" })).toBeVisible();
  await expect(page.getByText("Режим чтения", { exact: true })).toBeVisible();
  await expect(
    page.getByRole("region", { name: "Действия по заявке" }),
  ).toHaveCount(0);
  await expect(page.locator("textarea")).toHaveCount(0);
  await expect(button(page, "Повторить отправку")).toHaveCount(0);
});

test("reloads the card and history when the same account becomes read-only", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  const author = await (await request.get("/api/me")).json();
  await loginApi(request, "manager.it");
  const csrf = await (await request.get("/api/auth/csrf")).json();
  const internalText = `Внутреннее обсуждение ${id}`;
  const comment = await request.post(`/api/requests/${id}/comments`, {
    headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
    data: { text: internalText, visibility: "INTERNAL" },
  });
  expect(comment.status()).toBe(201);
  await loginApi(request, "org.manager");
  const readOnlyAccount = await (await request.get("/api/me")).json();
  expect(readOnlyAccount.role).toBe("ORG_MANAGER");

  let roleChanged = false;
  // Simulate an in-place role change; both sets of card and history data come from the API.
  await page.route("**/api/me", (route) =>
    roleChanged
      ? route.fulfill({ json: { ...author, role: readOnlyAccount.role } })
      : route.continue(),
  );
  await page.route(
    new RegExp(`/api/requests/${id}(?:/history)?(?:\\?.*)?$`),
    async (route) => {
      if (!roleChanged) return route.continue();
      const currentProjection = await request.get(route.request().url());
      expect(currentProjection.status()).toBe(200);
      await route.fulfill({ response: currentProjection });
    },
  );
  await page.addInitScript(
    ({ storageKey, key }) => {
      localStorage.setItem(
        storageKey,
        JSON.stringify({
          key,
          command: {
            action: "comment",
            input: { text: "Повтор комментария автора", visibility: "PUBLIC" },
          },
        }),
      );
    },
    { storageKey: `request-transition:${author.id}:${id}`, key: randomUUID() },
  );

  await page.goto(`/requests/${id}`);
  await signIn(page, "requester");
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(
    history.getByText("Заявка создана", { exact: true }),
  ).toBeVisible();
  await expect(history.getByText(internalText)).toHaveCount(0);
  await expect(button(page, "Повторить отправку")).toBeVisible();

  roleChanged = true;
  await page.evaluate(() => {
    const channel = new BroadcastChannel("service-requests:session");
    channel.postMessage(null);
    channel.close();
  });

  await expect(page.getByText("Режим чтения", { exact: true })).toBeVisible();
  await expect(
    page.getByRole("heading", { name: "Длительность" }),
  ).toBeVisible();
  await expect(history.getByText(internalText)).toBeVisible();
  await expect(
    page.getByRole("region", { name: "Действия по заявке" }),
  ).toHaveCount(0);
});

test("shows overview loading, recovery, empty filters and access errors", async ({
  page,
}) => {
  let releaseRequest = () => {};
  const pending = new Promise<void>((resolve) => {
    releaseRequest = resolve;
  });
  const overview = "**/api/reports/overview*";
  await page.route(
    overview,
    async (route) => {
      await pending;
      await route.fulfill({
        status: 503,
        json: { message: "Сводка временно недоступна." },
      });
    },
    { times: 1 },
  );
  await page.goto("/reports/overview");
  await signIn(page, "org.manager");
  try {
    await expect(page.getByText("Загружаем сводку…")).toBeVisible();
  } finally {
    releaseRequest();
  }
  await expect(page.getByRole("alert")).toHaveText(
    "Сводка временно недоступна.",
  );
  await button(page, "Обновить сводку").click();
  await expect(page.getByText("Время среза")).toBeVisible();
  await page.getByLabel("Проект", { exact: true }).fill("неверный ID");
  await button(page, "Применить фильтры").click();
  await expect(page.getByLabel("Проект", { exact: true })).toHaveAttribute(
    "aria-invalid",
    "true",
  );
  await page.getByLabel("Проект", { exact: true }).fill(randomUUID());
  await button(page, "Применить фильтры").click();
  await expect(
    page.getByText("По выбранным фильтрам заявок нет."),
  ).toBeVisible();
  await expect(page.getByText("Нет данных", { exact: true })).toBeVisible();
  await page.context().clearCookies();
  await button(page, "Обновить сводку").click();
  await expect(page.getByRole("alert")).toHaveText(
    "Сеанс завершён. Войдите снова.",
  );
  await signIn(page, "requester");
  await expect(page.getByRole("alert")).toHaveText("Доступ запрещён.");
  await expect(
    page.getByRole("link", { name: "Сводка", exact: true }),
  ).toHaveCount(0);
});

test("agrees a transport deadline and replays the original proposal after reload", async ({
  page,
  request,
}) => {
  const id = await createRequest(request, true);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.transport");
  await button(page, "Подтвердить запрошенный срок").click();
  await expect(
    page.getByText("Первый подтверждённый срок", { exact: true }),
  ).toBeVisible();
  const history = page.getByRole("region", { name: "История заявки" });
  const endpoint = "**/api/requests/" + id + "/actions/propose_due";
  const offered = new Date(Date.now() + 3 * 86_400_000);
  const local = await page.evaluate((utc) => {
    const date = new Date(utc);
    return new Date(date.getTime() - date.getTimezoneOffset() * 60_000)
      .toISOString()
      .slice(0, 16);
  }, offered.toISOString());
  const expectedUtc = await page.evaluate(
    (value) => new Date(value).toISOString(),
    local,
  );
  let committed:
    | { key: string | undefined; eventId: string; entityId: string }
    | undefined;
  await page.route(
    endpoint,
    async (route) => {
      const response = await route.fetch();
      expect(response.ok()).toBe(true);
      const data = await response.json();
      committed = {
        key: route.request().headers()["idempotency-key"],
        eventId: data.eventId,
        entityId: data.entityId,
      };
      expect(committed.key).toBeTruthy();
      expect(route.request().postDataJSON().proposedDueAt).toBe(expectedUtc);
      await route.abort();
    },
    { times: 1 },
  );
  await page.getByLabel("Предлагаемый срок").fill(local);
  await page
    .getByLabel("Причина предложения")
    .fill("Транспорт будет доступен позже.");
  await button(page, "Предложить срок").click();
  await expect(page.getByRole("alert")).toContainText(
    "Результат отправки неизвестен",
  );
  await page.reload();
  await expect(page.getByLabel("Предлагаемый срок")).toHaveValue(local);
  const replay = page.waitForResponse((response) =>
    response.url().endsWith("/actions/propose_due"),
  );
  await button(page, "Повторить отправку").click();
  const replayed = await replay;
  expect(committed).toBeDefined();
  expect(replayed.request().headers()["idempotency-key"]).toBe(committed?.key);
  expect(await replayed.json()).toMatchObject({
    replayed: true,
    eventId: committed?.eventId,
    entityId: committed?.entityId,
  });
  await expect(
    history.getByText("Предложен новый срок", { exact: true }),
  ).toHaveCount(1);
  await expect(button(page, "Предложить срок")).toHaveCount(0);
  await expect(button(page, "Согласовать срок")).toHaveCount(0);
  await expect(
    page
      .locator("dt")
      .filter({ hasText: "Согласованный срок" })
      .locator("+ dd time"),
  ).not.toHaveAttribute("datetime", expectedUtc);

  await switchTo(page, "requester");
  await expect(button(page, "Отклонить срок")).toBeVisible();
  await button(page, "Согласовать срок").click();
  await expect(
    history.getByText("Новый срок согласован", { exact: true }),
  ).toBeVisible();
  await expect(
    page
      .locator("dt")
      .filter({ hasText: "Согласованный срок" })
      .locator("+ dd time"),
  ).toHaveAttribute("datetime", expectedUtc);
  await expect(
    page
      .locator("dt")
      .filter({ hasText: "Первый подтверждённый срок" })
      .locator("+ dd time"),
  ).not.toHaveAttribute("datetime", expectedUtc);
  await expect(button(page, "Отклонить срок")).toHaveCount(0);

  await switchTo(page, "manager.transport");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption("00000000-0000-4000-8000-000000000004");
  await button(page, "Назначить исполнителя").click();
  await page.getByLabel("Текст результата").fill("Транспорт подтверждён.");
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await expect(button(page, "Предложить срок")).toHaveCount(0);
  await switchTo(page, "requester");
  await button(page, "Принять результат").click();
  await expect(
    history.getByText("Результат принят", { exact: true }),
  ).toBeVisible();
});

test("shows the author that late transport refusal closed a pending deadline proposal", async ({
  page,
  request,
}) => {
  const id = await createRequest(request, true, 8_000);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.transport");
  const date = await page.evaluate(() => {
    const due = new Date(Date.now() + 3 * 86_400_000);
    return new Date(due.getTime() - due.getTimezoneOffset() * 60_000)
      .toISOString()
      .slice(0, 16);
  });
  await page.getByLabel("Предлагаемый срок").fill(date);
  await page
    .getByLabel("Причина предложения")
    .fill("Требуется дополнительная проверка.");
  await button(page, "Предложить срок").click();
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(
    history.getByText("Предложен новый срок", { exact: true }),
  ).toBeVisible();
  await expect
    .poll(
      async () =>
        (await (await request.get("/api/requests/" + id)).json()).openLate,
      {
        timeout: 15_000,
      },
    )
    .toBe(true);
  await page.getByLabel("Причина отказа").fill("Среда снята с эксплуатации.");
  await button(page, "Отказать").click();
  await expect(
    history.getByText("Предложение закрыто", { exact: false }),
  ).toBeVisible();
  await expect(
    history.getByText("С опозданием", { exact: false }),
  ).toBeVisible();
  await switchTo(page, "requester");
  await expect(
    history.getByText("Предложение закрыто", { exact: false }),
  ).toBeVisible();
  await expect(button(page, "Согласовать срок")).toHaveCount(0);
  await expect(
    page.getByText("Запрошенный срок", { exact: true }),
  ).toBeVisible();
});

test("keeps discussion scoped when the service refuses during clarification", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(firstExecutor);
  await button(page, "Назначить исполнителя").click();
  await page.getByLabel("Вопрос").fill("Какую среду проверить?");
  await button(page, "Запросить уточнение").click();
  await page.getByLabel("Видимость комментария").selectOption("INTERNAL");
  await page
    .getByLabel("Комментарий", { exact: true })
    .fill("Внутренняя диагностика.");
  await button(page, "Добавить комментарий").click();
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(
    history.getByText("Внутренний комментарий", { exact: true }),
  ).toBeVisible();
  await expect(history.getByText("Внутренняя диагностика.")).toBeVisible();

  await switchTo(page, "requester");
  await expect(history.getByText("Запрошено уточнение")).toBeVisible();
  await expect(history.getByText("Внутренняя диагностика.")).toHaveCount(0);
  await expect(page.getByLabel("Видимость комментария")).toHaveCount(0);
  await page
    .getByLabel("Комментарий", { exact: true })
    .fill("Публичная реплика.");
  await button(page, "Добавить комментарий").click();
  await expect(history.getByText("Публичная реплика.")).toBeVisible();
  await expect(button(page, "Отправить ответ")).toBeVisible();
  await expect(button(page, "Отказать")).toHaveCount(0);

  await switchTo(page, "manager.it");
  const reason = page.getByLabel("Причина отказа", { exact: true });
  await button(page, "Отказать").click();
  await expect(reason).toBeFocused();
  await expect(reason).toHaveAttribute("aria-invalid", "true");
  await reason.fill("Поддержка среды прекращена.");
  await button(page, "Отказать").click();
  await expect(page.getByText("Отказано", { exact: true })).toBeVisible();
  await expect(button(page, "Добавить комментарий")).toHaveCount(0);

  await switchTo(page, "requester");
  await expect(history.getByText("Поддержка среды прекращена.")).toBeVisible();
  await expect(history.getByText("Внутренняя диагностика.")).toHaveCount(0);
  await expect(button(page, "Отправить ответ")).toHaveCount(0);
  await expect(button(page, "Добавить комментарий")).toHaveCount(0);

  await switchTo(page, "org.manager");
  await expect(history.getByText("Внутренняя диагностика.")).toBeVisible();
  await expect(history.getByText("Публичная реплика.")).toBeVisible();
  await expect(button(page, "Добавить комментарий")).toHaveCount(0);
});

test("recovers a committed internal comment for the original account", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
  const endpoint = "**/api/requests/" + id + "/comments";
  let original:
    | {
        key: string | undefined;
        body: unknown;
        eventId: string;
        entityId: string;
      }
    | undefined;
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    expect(response.status()).toBe(201);
    original = {
      key: route.request().headers()["idempotency-key"],
      body: route.request().postDataJSON(),
      ...(await response.json()),
    };
    await route.abort();
  });
  await page.getByLabel("Видимость комментария").selectOption("INTERNAL");
  const field = page.getByLabel("Комментарий", { exact: true });
  await field.fill("  Только для службы.  ");
  await button(page, "Добавить комментарий").click();
  const retry = button(page, "Повторить отправку");
  await expect(retry).toBeEnabled();
  await expect(field).not.toBeEditable();
  expect(original?.body).toEqual({
    text: "Только для службы.",
    visibility: "INTERNAL",
  });
  await page.unroute(endpoint);
  await page.reload();
  await expect(retry).toBeEnabled();
  await expect(field).toHaveValue("Только для службы.");
  await switchTo(page, "requester");
  await expect(button(page, "Добавить комментарий")).toBeVisible();
  await expect(retry).toHaveCount(0);
  await expect(
    page.getByText("Только для службы.", { exact: true }),
  ).toHaveCount(0);
  await switchTo(page, "manager.it");
  await expect(retry).toBeEnabled();
  const response = page.waitForResponse(
    (response) =>
      response.url().endsWith("/comments") &&
      response.request().method() === "POST",
  );
  await retry.click();
  const replay = await response;
  expect(replay.status()).toBe(200);
  expect(replay.request().headers()["idempotency-key"]).toBe(original?.key);
  expect(replay.request().postDataJSON()).toEqual(original?.body);
  expect(await replay.json()).toMatchObject({
    eventId: original?.eventId,
    entityId: original?.entityId,
    replayed: true,
  });
  await expect(retry).toHaveCount(0);
  await expect(
    page.getByText("Только для службы.", { exact: true }),
  ).toHaveCount(1);
});

test("completes IT clarification, reassignment, return and explicit acceptance", async ({
  page,
  request,
  playwright,
}) => {
  const id = await createRequest(request);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(firstExecutor);
  await button(page, "Назначить исполнителя").click();
  await page.getByLabel("Вопрос").fill("Какую учётную запись проверить?");
  await button(page, "Запросить уточнение").click();
  await expect(
    page.getByText("Ожидается уточнение", { exact: true }),
  ).toBeVisible();
  await expect(button(page, "Передать результат")).toHaveCount(0);

  await switchTo(page, "requester");
  await expect(
    page.getByText("Какую учётную запись проверить?", { exact: true }),
  ).toBeVisible();
  const answer = page.getByLabel("Ответ на уточнение");
  const sendAnswer = button(page, "Отправить ответ");
  await sendAnswer.focus();
  await page.keyboard.press("Enter");
  await expect(answer).toBeFocused();
  await expect(answer).toHaveAttribute("aria-invalid", "true");
  await page.keyboard.type("demo");
  await sendAnswer.focus();
  await page.keyboard.press("Enter");
  await expect(page.getByText("В работе", { exact: true })).toBeVisible();

  await switchTo(page, "executor.it");
  await page.getByLabel("Текст результата").fill("Доступ восстановлен.");
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await expect(button(page, "Принять результат")).toHaveCount(0);
  await switchTo(page, "manager.it");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(secondExecutor);
  await button(page, "Переназначить исполнителя").click();
  await expect(
    page.getByText("Новый исполнитель: Второй ИТ-исполнитель"),
  ).toBeVisible();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();

  await switchTo(page, "executor.it");
  await expect(page.getByRole("alert")).toHaveText("Ресурс не найден.");
  await switchTo(page, "requester");
  const reason = page.getByLabel("Причина возврата");
  await reason.fill("Нужна инструкция по проверке.");
  const manager = await playwright.request.newContext({
    baseURL: new URL(page.url()).origin,
  });
  try {
    await loginApi(manager, "manager.it");
    const csrf = await (await manager.get("/api/auth/csrf")).json();
    const path = "/api/requests/" + id;
    const current = await (await manager.get(path)).json();
    const transfer = await manager.post(path + "/actions/reassign", {
      headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
      data: { assigneeId: firstExecutor, expectedVersion: current.version },
    });
    expect(transfer.ok()).toBe(true);
  } finally {
    await manager.dispose();
  }
  await button(page, "Вернуть на доработку").click();
  await expect(page.getByRole("alert")).toContainText(
    "подтвердите новое действие",
  );
  await expect(reason).toHaveValue("Нужна инструкция по проверке.");
  await button(page, "Вернуть на доработку").click();
  await expect(
    page.getByText("Доработать результат", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "executor.it");
  await page
    .getByLabel("Текст результата")
    .fill("Доступ восстановлен. Откройте страницу стенда.");
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "requester");
  await button(page, "Принять результат").click();
  await expect(page.getByText("Принята", { exact: true })).toBeVisible();
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(
    history.getByText("Результат принят", { exact: true }),
  ).toBeVisible();
  await expect(
    history.getByText("Доступ восстановлен.", { exact: true }),
  ).toBeVisible();
  await expect(
    history.getByText("Нужна инструкция по проверке.", { exact: true }),
  ).toBeVisible();
  await expect(button(page, "Вернуть на доработку")).toHaveCount(0);
});

test("keeps a rollback response retry bound to the author and the same return command", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  const path = `/api/requests/${id}`;
  await loginApi(request, "manager.it");
  const csrf = await (await request.get("/api/auth/csrf")).json();
  for (const [action, data] of [
    ["assign", { expectedVersion: 1, assigneeId: firstExecutor }],
    ["submit_result", { expectedVersion: 2, text: "Доступ восстановлен." }],
  ] as const) {
    const response = await request.post(`${path}/actions/${action}`, {
      headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
      data,
    });
    expect(response.status()).toBe(200);
  }
  await page.goto(`/requests/${id}`);
  await signIn(page, "requester");
  const reason = page.getByLabel("Причина возврата");
  const text = "Нужна инструкция по проверке доступа.";
  await reason.fill(text);
  const endpoint = `**${path}/actions/return`;
  const message = "Операция временно недоступна. Повторите отправку позже.";
  let original: { key: string | undefined; body: unknown } | undefined;
  await page.route(endpoint, async (route) => {
    original = {
      key: route.request().headers()["idempotency-key"],
      body: route.request().postDataJSON(),
    };
    await route.fulfill({
      status: 503,
      json: { code: "CLOCK_ROLLBACK", message, correlationId: randomUUID() },
    });
  });
  await button(page, "Вернуть на доработку").click();
  await expect(page.getByRole("alert")).toHaveText(message);
  expect(original?.key).toBeDefined();
  await expect(reason).toHaveValue(text);
  await expect(reason).not.toBeEditable();
  await page.unroute(endpoint);
  await page.reload();
  const retry = button(page, "Повторить отправку");
  await expect(retry).toBeEnabled();
  await switchTo(page, "org.manager");
  await expect(page.getByText("Режим чтения", { exact: true })).toBeVisible();
  await expect(retry).toHaveCount(0);
  await expect(reason).toHaveCount(0);
  await switchTo(page, "requester");
  await expect(reason).toHaveValue(text);
  const next = page.waitForResponse(
    (response) =>
      new URL(response.url()).pathname === `${path}/actions/return` &&
      response.request().method() === "POST",
  );
  await retry.click();
  const repeated = await next;
  expect(repeated.status()).toBe(200);
  expect(repeated.request().headers()["idempotency-key"]).toBe(original?.key);
  expect(repeated.request().postDataJSON()).toEqual(original?.body);
  await expect(retry).toHaveCount(0);
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(history.getByRole("listitem")).toHaveCount(4);
  await expect(history.getByText(text, { exact: false })).toBeVisible();
});

test("recovers a committed acceptance after reload and repeat sign-in", async ({
  page,
  request,
  context,
}) => {
  const id = await createRequest(request);
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(firstExecutor);
  await button(page, "Назначить исполнителя").click();
  await page.getByLabel("Текст результата").fill("Готово.");
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "requester");

  const endpoint = "**/api/requests/" + id + "/actions/accept";
  let original:
    | { key: string | undefined; body: unknown; eventId: string }
    | undefined;
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    expect(response.ok()).toBe(true);
    original = {
      key: route.request().headers()["idempotency-key"],
      body: route.request().postDataJSON(),
      eventId: (await response.json()).eventId,
    };
    await route.abort();
  });
  await button(page, "Принять результат").click();
  const retry = button(page, "Повторить отправку");
  await expect(retry).toBeEnabled();
  expect(original?.key).toBeDefined();
  await page.unroute(endpoint);
  await page.reload();
  await expect(page.getByText("Принята", { exact: true })).toBeVisible();
  await expect(retry).toBeEnabled();
  await switchTo(page, "org.manager");
  await expect(page.getByText("Принята", { exact: true })).toBeVisible();
  await expect(retry).toHaveCount(0);
  await switchTo(page, "requester");
  await expect(retry).toBeEnabled();
  const driftToken = await (await context.request.get("/api/auth/csrf")).json();
  const driftLogin = await context.request.post("/api/auth/login", {
    headers: { "X-CSRF-Token": driftToken.token },
    data: { username: "org.manager", password },
  });
  expect(driftLogin.ok()).toBe(true);
  const mismatchResponse = page.waitForResponse(
    (response) =>
      response.url().endsWith("/actions/accept") &&
      response.request().method() === "POST",
  );
  await retry.click();
  expect((await mismatchResponse).status()).toBe(403);
  await expect(page.getByText("Сеанс завершён. Войдите снова.")).toBeVisible();
  await signIn(page, "requester");
  await expect(retry).toBeEnabled();
  const response = page.waitForResponse(
    (response) =>
      response.url().endsWith("/actions/accept") &&
      response.request().method() === "POST",
  );
  await retry.click();
  const replay = await response;
  expect(replay.request().headers()["idempotency-key"]).toBe(original?.key);
  expect(replay.request().postDataJSON()).toEqual(original?.body);
  expect(await replay.json()).toMatchObject({
    eventId: original?.eventId,
    replayed: true,
  });
  await expect(retry).toHaveCount(0);
  await expect(page.getByText("Результат принят", { exact: true })).toHaveCount(
    1,
  );
});

test("accepts confirmed transport details only after refreshing a stale version", async ({
  page,
  request,
  playwright,
}) => {
  const id = await createRequest(request, true);
  const transportExecutor = "00000000-0000-4000-8000-000000000004";
  await page.goto("/requests/" + id);
  await signIn(page, "manager.transport");
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(transportExecutor);
  await button(page, "Назначить исполнителя").click();
  await page
    .getByLabel("Текст результата")
    .fill("Офис → выставка, выезд в 10:00, подтверждены 4 места.");
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "requester");
  const accept = button(page, "Принять результат");
  await expect(accept).toBeEnabled();

  const otherSession = await playwright.request.newContext({
    baseURL: new URL(page.url()).origin,
  });
  try {
    let csrf = await (await otherSession.get("/api/auth/csrf")).json();
    const login = await otherSession.post("/api/auth/login", {
      headers: { "X-CSRF-Token": csrf.token },
      data: { username: "requester", password },
    });
    expect(login.ok()).toBe(true);
    csrf = await (await otherSession.get("/api/auth/csrf")).json();
    const competingRequest = await (
      await otherSession.get("/api/requests/" + id)
    ).json();
    const returned = await otherSession.post(
      "/api/requests/" + id + "/actions/return",
      {
        headers: {
          "X-CSRF-Token": csrf.token,
          "Idempotency-Key": randomUUID(),
        },
        data: {
          resultId: competingRequest.result.id,
          expectedVersion: competingRequest.version,
          reason: "Подтвердите время встречи у входа.",
        },
      },
    );
    expect(returned.ok()).toBe(true);
  } finally {
    await otherSession.dispose();
  }
  await accept.click();
  await expect(page.getByRole("alert")).toContainText(
    "подтвердите новое действие",
  );
  await expect(accept).toHaveCount(0);
  await expect(
    page.getByText("Доработать результат", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "executor.transport");
  const result =
    "Выезд от офиса в 10:00, встреча у входа в 09:55. Маршрут до выставки, 4 места.";
  await page.getByLabel("Текст результата").fill(result);
  await button(page, "Передать результат").click();
  await expect(
    page.getByText("Ожидается приёмка", { exact: true }),
  ).toBeVisible();
  await switchTo(page, "requester");
  await expect(
    page
      .getByRole("region", { name: "Результат", exact: true })
      .getByText(result),
  ).toBeVisible();
  await accept.click();
  await expect(page.getByText("Принята", { exact: true })).toBeVisible();
});
