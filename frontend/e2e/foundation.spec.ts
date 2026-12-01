import { expect, test } from "@playwright/test";

test("the packaged SPA reads readiness from its own origin", async ({
  page,
  request,
}) => {
  const liveness = await request.get("/actuator/health/liveness");
  expect(liveness.ok()).toBe(true);
  expect(await liveness.json()).toEqual({ status: "UP" });

  const readiness = page.waitForResponse(
    (response) =>
      new URL(response.url()).pathname === "/actuator/health/readiness",
  );
  await page.goto("/");
  await expect(
    page.getByRole("heading", { name: "Заявки внутренних служб" }),
  ).toBeVisible();
  const response = await readiness;
  expect(new URL(response.url()).origin).toBe(new URL(page.url()).origin);
  expect(response.ok()).toBe(true);
  expect(await response.json()).toEqual({ status: "UP" });
  await expect(page.getByRole("status")).toHaveText("Сервер готов к работе");
});
