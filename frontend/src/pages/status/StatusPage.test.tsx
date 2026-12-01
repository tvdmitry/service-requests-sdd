import "@testing-library/jest-dom/vitest";
import {
  act,
  cleanup,
  fireEvent,
  render,
  screen,
} from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { StatusPage } from "./StatusPage";

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
});

it("reports loading and then the successful readiness response", async () => {
  let respond: (response: Response) => void = () => {
    throw new Error("The page did not request readiness");
  };
  const fetchReadiness = vi.fn(
    () => new Promise<Response>((resolve) => (respond = resolve)),
  );
  vi.stubGlobal("fetch", fetchReadiness);

  render(<StatusPage />);

  expect(screen.getByRole("status")).toHaveTextContent(
    "Проверяем доступность сервера",
  );
  expect(screen.getByRole("button")).toBeDisabled();
  expect(fetchReadiness).toHaveBeenCalledWith(
    "/actuator/health/readiness",
    expect.objectContaining({ cache: "no-store" }),
  );

  await act(async () => respond(Response.json({ status: "UP" })));
  expect(screen.getByRole("status")).toHaveTextContent("Сервер готов к работе");
});

it("can retry when the API returns 503", async () => {
  const fetchReadiness = vi
    .fn()
    .mockResolvedValueOnce(Response.json({ status: "DOWN" }, { status: 503 }))
    .mockResolvedValueOnce(Response.json({ status: "UP" }));
  vi.stubGlobal("fetch", fetchReadiness);

  render(<StatusPage />);

  await screen.findByText("Сервер временно недоступен");
  fireEvent.click(screen.getByRole("button", { name: "Проверить снова" }));
  await screen.findByText("Сервер готов к работе");
  expect(fetchReadiness).toHaveBeenCalledTimes(2);
});
