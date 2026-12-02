import { randomUUID } from "node:crypto";
import { expect, test, type Page, type Response } from "@playwright/test";

const project = "Технический форум";
const browserOptions = { timezoneId: "Europe/Moscow" };
test.use(browserOptions);

async function signIn(page: Page, username: string) {
  await page.getByLabel("Логин").fill(username);
  await page.getByLabel("Пароль").fill("Demo-T02-2026!");
  await page.getByRole("button", { name: "Войти", exact: true }).click();
}

async function startRequest(page: Page, service: string) {
  await page.getByRole("link", { name: "Создать заявку" }).click();
  await page
    .getByLabel("Проект", { exact: true })
    .selectOption({ label: project });
  await page
    .getByLabel("Услуга", { exact: true })
    .selectOption({ label: service });
}

function localDates() {
  const localDay = new Date(Date.now() + 3 * 86_400_000)
    .toISOString()
    .slice(0, 10);
  return {
    due: `${localDay}T00:15`,
    trip: `${localDay}T07:30`,
    dueUtc: new Date(Date.parse(`${localDay}T00:15:00+03:00`)).toISOString(),
  };
}

function isCreateResponse(response: Response) {
  return (
    new URL(response.url()).pathname === "/api/requests" &&
    response.request().method() === "POST"
  );
}

async function fillTransportForm(page: Page, description: string) {
  await startRequest(page, "Транспорт");
  await page.getByLabel("Описание", { exact: true }).fill(description);
  await page.getByLabel("Готовность к").fill(localDates().due);
  await page.getByLabel("Откуда", { exact: true }).fill("Пункт А");
  await page.getByLabel("Куда", { exact: true }).fill("Пункт Б");
  await page.getByLabel("Время поездки").fill(localDates().trip);
  await page.getByLabel("Пассажиры").fill("2");
}

test("creates an IT request and reopens it from the requester list", async ({
  page,
}) => {
  const description = `Доступ к стенду ${randomUUID()}`;
  await page.goto("/");
  await signIn(page, "requester");
  await startRequest(page, "ИТ-поддержка");
  await expect(page.getByText("Часовой пояс: Europe/Moscow")).toBeVisible();
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  await expect(page.getByLabel("Описание", { exact: true })).toBeFocused();
  await expect(page.getByLabel("Описание", { exact: true })).toHaveAttribute(
    "aria-invalid",
    "true",
  );
  await page.getByLabel("Описание", { exact: true }).fill(description);
  await page.getByLabel("Готовность к").fill(localDates().due);
  await page.getByLabel("Тип проблемы").selectOption("ACCESS");
  await page.getByLabel("Место или система").fill("Демонстрационный стенд");
  await page.getByLabel("Влияние").fill("Команда не может начать репетицию");
  const outgoing = page.waitForRequest(
    (request) =>
      new URL(request.url()).pathname === "/api/requests" &&
      request.method() === "POST",
  );
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  expect((await outgoing).postDataJSON().requestedDueAt).toBe(
    localDates().dueUtc,
  );
  await expect(
    page.getByRole("heading", { name: "Карточка заявки" }),
  ).toBeVisible();
  await expect(page.getByText(description, { exact: true })).toBeVisible();
  await expect(page.getByText("Без назначения", { exact: true })).toBeVisible();
  await expect(
    page.getByText("Демонстрационный стенд", { exact: true }),
  ).toBeVisible();
  const detailUrl = page.url();
  await page.reload();
  await expect(page.getByText(description, { exact: true })).toBeVisible();
  await page.getByRole("link", { name: "Мои заявки" }).click();
  await page
    .getByRole("link", { name: "ИТ-поддержка", exact: true })
    .and(page.locator(`[href="${new URL(detailUrl).pathname}"]`))
    .click();
  await expect(page).toHaveURL(detailUrl);
  await expect(
    page.getByText("Назначить исполнителя", { exact: true }),
  ).toBeVisible();
});

test("rejects equivalent transport addresses before sending the request", async ({
  page,
}) => {
  const description = `Проверка адресов ${randomUUID()}`;
  let submissions = 0;
  page.on("request", (request) => {
    if (
      new URL(request.url()).pathname === "/api/requests" &&
      request.method() === "POST"
    ) {
      submissions++;
    }
  });
  await page.goto("/");
  await signIn(page, "requester");
  await fillTransportForm(page, description);
  const pickup = page.getByLabel("Откуда", { exact: true });
  const destination = page.getByLabel("Куда", { exact: true });
  const submit = page.getByRole("button", { name: "Отправить заявку" });
  await pickup.fill("\u00a0ΟΣ ");
  await destination.fill("Οσ");
  await submit.click();
  await expect(destination).toBeFocused();
  await expect(destination).toHaveAttribute("aria-invalid", "true");
  await expect(
    page.getByText("Адреса отправления и назначения должны различаться."),
  ).toBeVisible();
  expect(submissions).toBe(0);

  await destination.fill("\u00a0ΟΔ ");
  const created = page.waitForResponse(isCreateResponse);
  await submit.click();
  const response = await created;
  expect(response.status()).toBe(201);
  expect(response.request().postDataJSON().details).toMatchObject({
    pickup: "ΟΣ",
    destination: "ΟΔ",
  });
  await expect(page.getByText(description, { exact: true })).toBeVisible();
  expect(submissions).toBe(1);
});

test("restores transport intent after a lost response and isolates it by account", async ({
  page,
}) => {
  const description = `Поездка команды ${randomUUID()}`;
  let requestId = "";
  let originalKey = "";
  let originalBody: unknown;
  const endpoint = "**/api/requests";
  await page.route(endpoint, async (route) => {
    if (route.request().method() !== "POST") {
      await route.continue();
      return;
    }
    const response = await route.fetch();
    expect(response.status()).toBe(201);
    requestId = (await response.json()).requestId;
    originalKey = route.request().headers()["idempotency-key"] ?? "";
    originalBody = route.request().postDataJSON();
    await route.abort();
  });
  await page.goto("/");
  await signIn(page, "requester");
  await fillTransportForm(page, description);
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  await expect(
    page.getByRole("button", { name: "Повторить отправку" }),
  ).toBeEnabled();
  expect(originalKey).toMatch(/^[a-f0-9-]{36}$/);
  await page.unroute(endpoint);
  await page.reload();
  await expect(page.getByLabel("Описание", { exact: true })).toHaveValue(
    description,
  );
  await expect(page.getByLabel("Описание", { exact: true })).toBeDisabled();
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
  await signIn(page, "requester.other");
  await expect(
    page.getByRole("heading", { name: "Новая заявка" }),
  ).toBeVisible();
  await expect(page.getByLabel("Описание", { exact: true })).toHaveValue("");
  await expect(
    page.getByRole("button", { name: "Повторить отправку" }),
  ).toHaveCount(0);
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
  await signIn(page, "requester");
  await expect(page.getByLabel("Описание", { exact: true })).toHaveValue(
    description,
  );

  const repeated = page.waitForResponse(isCreateResponse);
  await page.getByRole("button", { name: "Повторить отправку" }).click();
  const replay = await repeated;
  expect(replay.status()).toBe(200);
  expect(replay.request().headers()["idempotency-key"]).toBe(originalKey);
  expect(replay.request().postDataJSON()).toEqual(originalBody);
  expect(await replay.json()).toMatchObject({ requestId, replayed: true });
  await expect(page).toHaveURL(new RegExp(`/requests/${requestId}$`));
  await expect(page.getByText("Пункт Б", { exact: true })).toBeVisible();
  await page.getByRole("link", { name: "Мои заявки" }).click();
  await expect(page.locator(`a[href="/requests/${requestId}"]`)).toHaveCount(1);
  await page.getByRole("link", { name: "Создать заявку" }).click();
  await expect(
    page.getByRole("button", { name: "Повторить отправку" }),
  ).toHaveCount(0);
});

test("keeps a pending submission with its author when the shared session changes", async ({
  page,
  context,
}) => {
  const description = "Поездка из исходной вкладки " + randomUUID();
  const endpoint = "**/api/requests";
  let original:
    | { key: string; input: unknown; requestId: string; eventId: string }
    | undefined;
  await page.route(endpoint, async (route) => {
    const response = await route.fetch();
    expect(response.status()).toBe(201);
    const { requestId, eventId } = await response.json();
    const key = route.request().headers()["idempotency-key"];
    if (!key) throw new Error("Missing original idempotency key");
    original = {
      key,
      input: route.request().postDataJSON(),
      requestId,
      eventId,
    };
    await route.abort();
  });
  await page.goto("/");
  await signIn(page, "requester");
  await fillTransportForm(page, description);
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  const retry = page.getByRole("button", { name: "Повторить отправку" });
  await expect(retry).toBeEnabled();
  if (!original) throw new Error("Missing original mutation");
  await page.unroute(endpoint);

  const secondTab = await context.newPage();
  await secondTab.goto("/");
  const csrfEndpoint = "**/api/auth/csrf";
  const accountEndpoint = "**/api/me";
  let switched = false;
  await page.route(csrfEndpoint, async (route) => {
    if (switched) {
      await route.continue();
      return;
    }
    switched = true;
    const oldToken = await route.fetch();
    // Let the already-started retry reach the server before the SPA can verify the new session.
    await page.route(accountEndpoint, (accountCheck) => accountCheck.abort());
    await secondTab.getByRole("button", { name: "Выйти", exact: true }).click();
    await signIn(secondTab, "requester.other");
    await expect(secondTab.getByText("Заявитель пилота")).toBeVisible();
    await route.fulfill({ response: oldToken });
  });
  const oldCsrf = page.waitForResponse(isCreateResponse);
  const refreshedCsrf = page.waitForResponse(
    async (response) =>
      isCreateResponse(response) &&
      (await response.json()).code !== "CSRF_INVALID",
  );
  await retry.click();
  const stale = await oldCsrf;
  expect(stale.status()).toBe(403);
  expect(await stale.json()).toMatchObject({ code: "CSRF_INVALID" });
  const rejected = await refreshedCsrf;
  expect(rejected.status()).toBe(403);
  expect(await rejected.json()).toMatchObject({ code: "FORBIDDEN" });
  expect(rejected.request().headers()["idempotency-key"]).toBe(original.key);
  expect(rejected.request().postDataJSON()).toEqual(original.input);
  await page.unroute(csrfEndpoint);

  await expect(
    page.getByRole("button", { name: "Войти", exact: true }),
  ).toBeVisible();
  await expect(page.getByLabel("Описание", { exact: true })).toHaveCount(0);
  await page.unroute(accountEndpoint);
  await secondTab.getByRole("button", { name: "Выйти", exact: true }).click();
  await expect(secondTab.getByRole("heading", { name: "Вход" })).toBeVisible();
  await page.bringToFront();
  await signIn(page, "requester");
  await expect(
    page.getByRole("heading", { name: "Демо-заявитель" }),
  ).toBeVisible();
  await expect(page.getByLabel("Описание", { exact: true })).toHaveValue(
    description,
  );
  await expect(page.getByLabel("Описание", { exact: true })).toBeDisabled();
  const repeated = page.waitForResponse(isCreateResponse);
  await retry.click();
  const replay = await repeated;
  expect(replay.status()).toBe(200);
  expect(replay.request().headers()["idempotency-key"]).toBe(original.key);
  expect(replay.request().postDataJSON()).toEqual(original.input);
  expect(await replay.json()).toMatchObject({
    requestId: original.requestId,
    eventId: original.eventId,
    replayed: true,
  });
  const history = await page.request.get(
    "/api/requests/" + original.requestId + "/history",
  );
  expect(history.ok()).toBe(true);
  expect(await history.json()).toMatchObject({
    total: 1,
    items: [{ id: original.eventId, type: "CREATED" }],
  });
});

test("hides a draft after logout in another tab and restores it only for its author", async ({
  page,
  context,
}) => {
  const description = `Черновик заявителя ${randomUUID()}`;
  const endpoint = "**/api/requests";
  let originalKey = "";
  let originalBody: unknown;
  await page.route(endpoint, async (route) => {
    originalKey = route.request().headers()["idempotency-key"] ?? "";
    originalBody = route.request().postDataJSON();
    await route.abort();
  });
  await page.goto("/");
  await signIn(page, "requester");
  await fillTransportForm(page, description);
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  const retry = page.getByRole("button", { name: "Повторить отправку" });
  const descriptionField = page.getByLabel("Описание", { exact: true });
  const logout = (tab: Page) =>
    tab.getByRole("button", { name: "Выйти", exact: true });
  await expect(retry).toBeEnabled();
  expect(originalKey).toMatch(/^[a-f0-9-]{36}$/);
  await page.unroute(endpoint);

  const secondTab = await context.newPage();
  await secondTab.goto("/");
  await secondTab.bringToFront();
  await logout(secondTab).click();
  await expect(secondTab.getByRole("heading", { name: "Вход" })).toBeVisible();
  // The old tab must discard its authenticated view even before it regains focus.
  await expect(descriptionField).toHaveCount(0);
  await page.bringToFront();
  await expect(page.getByRole("heading", { name: "Вход" })).toBeVisible();

  await secondTab.bringToFront();
  await signIn(secondTab, "requester.other");
  await expect(
    secondTab.getByRole("heading", { name: "Заявитель пилота" }),
  ).toBeVisible();
  await page.bringToFront();
  await expect(
    page.getByRole("heading", { name: "Заявитель пилота" }),
  ).toBeVisible();
  await expect(descriptionField).toHaveValue("");
  await expect(retry).toHaveCount(0);

  await secondTab.bringToFront();
  await logout(secondTab).click();
  await page.bringToFront();
  await signIn(page, "requester");
  await expect(descriptionField).toHaveValue(description);
  await expect(descriptionField).toBeDisabled();
  const repeated = page.waitForResponse(isCreateResponse);
  await retry.click();
  const replay = await repeated;
  expect(replay.status()).toBe(201);
  expect(replay.request().headers()["idempotency-key"]).toBe(originalKey);
  expect(replay.request().postDataJSON()).toEqual(originalBody);
});

test("keeps a draft concealed while checking the session on return to a tab", async ({
  page,
  context,
}) => {
  const description = `Черновик до смены сеанса ${randomUUID()}`;
  await page.route("**/api/requests", (route) => route.abort());
  await page.goto("/");
  await signIn(page, "requester");
  await fillTransportForm(page, description);
  await page.getByRole("button", { name: "Отправить заявку" }).click();
  const retry = page.getByRole("button", { name: "Повторить отправку" });
  const descriptionField = page.getByLabel("Описание", { exact: true });
  await expect(retry).toBeEnabled();
  const secondTab = await context.newPage();
  await secondTab.goto("/");
  await secondTab.bringToFront();

  // Change the real shared cookie without a notification from the other SPA tab.
  const csrf = await (await secondTab.request.get("/api/auth/csrf")).json();
  const login = await secondTab.request.post("/api/auth/login", {
    headers: { "X-CSRF-Token": csrf.token },
    data: { username: "requester.other", password: "Demo-T02-2026!" },
  });
  expect(login.ok()).toBe(true);

  let finishVerification!: () => void;
  const verifySession = new Promise<void>((resolve) => {
    finishVerification = resolve;
  });
  let checks = 0;
  await page.route("**/api/me", async (route) => {
    checks++;
    await verifySession;
    await route.continue();
  });
  try {
    await page.evaluate(() => {
      const sample = () => {
        const draft = document.querySelector("#request-description");
        document.documentElement.dataset.draftAtFocus = String(
          Boolean(draft?.getClientRects().length),
        );
      };
      window.addEventListener("focus", sample, { once: true });
    });
    await page.bringToFront();
    // Headless Chromium can emulate focus without dispatching a window event.
    await page.evaluate(() => {
      if (document.documentElement.dataset.draftAtFocus === undefined) {
        window.dispatchEvent(new FocusEvent("focus"));
      }
    });
    await expect(page.locator("html")).toHaveAttribute(
      "data-draft-at-focus",
      "false",
    );
    await expect.poll(() => checks).toBeGreaterThan(0);
    await expect(
      page.getByText("Проверяем сеанс…", { exact: true }),
    ).toBeVisible();
    await expect(descriptionField).toBeHidden();
    await expect(retry).toBeHidden();
  } finally {
    finishVerification();
  }
  await expect(
    page.getByRole("heading", { name: "Заявитель пилота" }),
  ).toBeVisible();
  await expect(descriptionField).toHaveValue("");
  await expect(retry).toHaveCount(0);
});
