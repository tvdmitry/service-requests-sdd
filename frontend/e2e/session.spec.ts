import { expect, test } from "@playwright/test";

test("a requester can sign in, reload the catalog and sign out", async ({
  page,
}) => {
  await page.goto("/");

  await page.getByLabel("Логин").fill("requester");
  await page.getByLabel("Пароль").fill("wrong");
  await page.getByRole("button", { name: "Войти", exact: true }).click();
  await expect(page.getByRole("alert")).toHaveText(
    "Неверный логин или пароль.",
  );

  await page.getByLabel("Пароль").fill("Demo-T02-2026!");
  await page.getByRole("button", { name: "Войти", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "Демо-заявитель" }),
  ).toBeVisible();
  await expect(
    page.getByText("Технический форум", { exact: true }),
  ).toBeVisible();
  await expect(page.getByText("ИТ-поддержка", { exact: true })).toBeVisible();
  await expect(
    page.getByText("Логистический пилот", { exact: true }),
  ).toHaveCount(0);

  await page.reload();
  await expect(
    page.getByText("Обучение команд", { exact: true }),
  ).toBeVisible();
  await page.getByRole("button", { name: "Выйти", exact: true }).click();
  await expect(
    page.getByRole("heading", { name: "Вход", exact: true }),
  ).toBeVisible();
  await expect(
    page.getByText("Технический форум", { exact: true }),
  ).toHaveCount(0);
  await page.reload();
  await expect(
    page.getByRole("heading", { name: "Вход", exact: true }),
  ).toBeVisible();
});
