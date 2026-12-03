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

async function createRequest(api: APIRequestContext): Promise<string> {
  await loginApi(api, "requester");
  const csrf = await (await api.get("/api/auth/csrf")).json();
  const created = await api.post("/api/requests", {
    headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
    data: {
      projectId: "00000000-0000-4000-8000-000000000101",
      serviceCode: "IT_SUPPORT",
      description: "Назначение для теста " + randomUUID(),
      requestedDueAt: new Date(Date.now() + 86_400_000).toISOString(),
      details: {
        issueType: "ACCESS",
        locationOrSystem: "Стенд",
        impact: "Нужен доступ",
      },
    },
  });
  expect(created.status()).toBe(201);
  return (await created.json()).requestId;
}

async function signIn(page: Page, username: string) {
  await page.getByLabel("Логин").fill(username);
  await page.getByLabel("Пароль").fill(password);
  await page.getByRole("button", { name: "Войти", exact: true }).click();
}

async function signOut(page: Page) {
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
}

test("assigns from the service queue and transfers the card and full history", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  const path = "/requests/" + id;
  await page.goto("/requests");
  await signIn(page, "manager.it");
  await page.locator(`a[href="${path}"]`).click();
  const candidate = page.getByLabel("Исполнитель", { exact: true });
  const assign = page.getByRole("button", { name: "Назначить исполнителя" });
  await expect(candidate).toBeEnabled();
  await assign.focus();
  await page.keyboard.press("Enter");
  await expect(candidate).toBeFocused();
  await expect(candidate).toHaveAttribute("aria-invalid", "true");
  await candidate.selectOption(firstExecutor);
  await assign.focus();
  await page.keyboard.press("Enter");
  await expect(page.getByText("В работе", { exact: true })).toBeVisible();
  await expect(
    page.getByText("Выполнить заявку", { exact: true }),
  ).toBeVisible();
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(history.getByRole("listitem")).toHaveCount(2);
  await expect(history.getByText("Назначен исполнитель")).toBeVisible();

  await signOut(page);
  await signIn(page, "executor.it");
  await expect(history.getByRole("listitem")).toHaveCount(2);
  await expect(candidate).toHaveCount(0);
  await signOut(page);
  await signIn(page, "manager.it");
  await candidate.selectOption(secondExecutor);
  await page.getByRole("button", { name: "Переназначить исполнителя" }).click();
  await expect(history.getByRole("listitem")).toHaveCount(3);

  await signOut(page);
  await signIn(page, "executor.it");
  await expect(page.getByRole("alert")).toHaveText("Ресурс не найден.");
  await expect(history).toHaveCount(0);
  await page.getByRole("link", { name: "Назначенные мне" }).click();
  await expect(page.locator(`a[href="${path}"]`)).toHaveCount(0);
  await signOut(page);
  await signIn(page, "executor.it.second");
  await page.locator(`a[href="${path}"]`).click();
  await expect(history.getByRole("listitem")).toHaveCount(3);
  await expect(
    history.getByText("Прежний исполнитель: ИТ-исполнитель"),
  ).toBeVisible();
  await expect(
    history.getByText("Новый исполнитель: Второй ИТ-исполнитель"),
  ).toBeVisible();
});

test("replays the exact assignment after reload and restores it only for its manager", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  const endpoint = "**/api/requests/" + id + "/actions/assign";
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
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
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(firstExecutor);
  await page.getByRole("button", { name: "Назначить исполнителя" }).click();
  const retry = page.getByRole("button", { name: "Повторить отправку" });
  await expect(retry).toBeEnabled();
  expect(original?.key).toBeDefined();
  await page.unroute(endpoint);
  await page.reload();
  await expect(retry).toBeEnabled();
  await expect(page.getByLabel("Исполнитель", { exact: true })).toBeDisabled();
  await signOut(page);
  await signIn(page, "manager.transport");
  await expect(page.getByRole("alert")).toHaveText("Ресурс не найден.");
  await expect(retry).toHaveCount(0);
  await signOut(page);
  await signIn(page, "manager.it");
  const replayResponse = page.waitForResponse(
    (response) =>
      new URL(response.url()).pathname ===
        "/api/requests/" + id + "/actions/assign" &&
      response.request().method() === "POST",
  );
  await retry.click();
  const replay = await replayResponse;
  expect(replay.request().headers()["idempotency-key"]).toBe(original?.key);
  expect(replay.request().postDataJSON()).toEqual(original?.body);
  expect(await replay.json()).toMatchObject({
    eventId: original?.eventId,
    replayed: true,
  });
  await expect(retry).toHaveCount(0);
  await expect(
    page.getByRole("region", { name: "История заявки" }).getByRole("listitem"),
  ).toHaveCount(2);
});

test("refreshes a stale card and requires a new confirmation", async ({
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
  const csrf = await (await context.request.get("/api/auth/csrf")).json();
  const competing = await context.request.post(
    "/api/requests/" + id + "/actions/assign",
    {
      headers: { "X-CSRF-Token": csrf.token, "Idempotency-Key": randomUUID() },
      data: { assigneeId: secondExecutor, expectedVersion: 1 },
    },
  );
  expect(competing.ok()).toBe(true);
  await page.getByRole("button", { name: "Назначить исполнителя" }).click();
  await expect(page.getByRole("alert")).toContainText(
    "подтвердите новое действие",
  );
  await expect(page.getByText("В работе", { exact: true })).toBeVisible();
  await expect(page.getByLabel("Исполнитель", { exact: true })).toHaveValue("");
  const history = page.getByRole("region", { name: "История заявки" });
  await expect(history.getByRole("listitem")).toHaveCount(2);
  await page
    .getByLabel("Исполнитель", { exact: true })
    .selectOption(firstExecutor);
  await page.getByRole("button", { name: "Переназначить исполнителя" }).click();
  await expect(history.getByRole("listitem")).toHaveCount(3);
});

test("shows loading, failure and an empty catalog before the manager can retry", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  let release!: () => void;
  const response = new Promise<void>((resolve) => {
    release = resolve;
  });
  let calls = 0;
  await page.route("**/api/catalog/assignees", async (route) => {
    calls++;
    if (calls === 1) {
      await response;
      await route.fulfill({
        status: 503,
        json: { message: "Каталог временно недоступен." },
      });
    } else if (calls === 2) {
      await route.fulfill({ json: { assignees: [] } });
    } else {
      await route.continue();
    }
  });
  await page.goto("/requests/" + id);
  await signIn(page, "manager.it");
  const assign = page.getByRole("button", { name: "Назначить исполнителя" });
  const retry = page.getByRole("button", {
    name: "Обновить список исполнителей",
  });
  try {
    await expect(page.getByText("Загружаем исполнителей…")).toBeVisible();
    await expect(assign).toHaveCount(0);
  } finally {
    release();
  }
  await expect(page.getByRole("alert")).toHaveText(
    "Каталог временно недоступен.",
  );
  await retry.click();
  await expect(
    page.getByText("В службе нет активных исполнителей."),
  ).toBeVisible();
  await expect(assign).toHaveCount(0);
  await retry.click();
  const candidate = page.getByLabel("Исполнитель", { exact: true });
  await candidate.selectOption({ label: "Второй ИТ-исполнитель" });
  await expect(candidate).toHaveValue(secondExecutor);
  await expect(assign).toBeEnabled();
});

test("explains a denied assignment and refreshes the current role", async ({
  page,
  request,
}) => {
  const id = await createRequest(request);
  const path = `/api/requests/${id}`;
  await loginApi(request, "org.manager");
  await page.goto(`/requests/${id}`);
  await signIn(page, "manager.it");
  const assignee = page.getByLabel("Исполнитель", { exact: true });
  await assignee.selectOption(firstExecutor);
  const manager = await (await page.request.get("/api/me")).json();
  const director = await (await request.get("/api/me")).json();
  const csrf = await (await request.get("/api/auth/csrf")).json();

  // The account changes role while the form is open. The refusal and card
  // projection come from the API using the director's permissions.
  let deniedMessage = "";
  await page.route("**/api/me", (route) =>
    route.fulfill({ json: { ...manager, role: director.role } }),
  );
  await page.route(`**${path}`, async (route) =>
    route.fulfill({ response: await request.get(path) }),
  );
  await page.route(`**${path}/actions/assign`, async (route) => {
    const key = route.request().headers()["idempotency-key"];
    if (!key) throw new Error("Missing assignment idempotency key");
    const denied = await request.post(`${path}/actions/assign`, {
      headers: {
        "X-CSRF-Token": csrf.token,
        "Idempotency-Key": key,
      },
      data: route.request().postDataJSON(),
    });
    expect(denied.status()).toBe(403);
    const error = await denied.json();
    expect(error.code).toBe("FORBIDDEN");
    deniedMessage = error.message;
    await route.fulfill({ response: denied });
  });

  await page.getByRole("button", { name: "Назначить исполнителя" }).click();
  await expect(page.getByText("Режим чтения", { exact: true })).toBeVisible();
  await expect(page.getByRole("alert")).toHaveText(deniedMessage);
  await expect(assignee).toHaveCount(0);
  await expect(page.getByRole("button", { name: "Выйти" })).toBeVisible();
  expect((await (await request.get(path)).json()).version).toBe(1);
});
