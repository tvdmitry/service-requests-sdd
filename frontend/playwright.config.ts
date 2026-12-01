import { defineConfig, devices } from "@playwright/test";

export default defineConfig({
  testDir: "./e2e",
  forbidOnly: true,
  use: {
    ...devices["Desktop Chrome"],
    baseURL: process.env.APP_URL ?? "http://127.0.0.1:8080",
  },
});
