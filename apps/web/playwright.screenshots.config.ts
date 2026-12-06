import { defineConfig, devices } from "@playwright/test";

// README screenshots from the real local stack (`make docs-screenshots`). Not part of `make e2e`:
// these assert only enough to know the screen is ready, then save a PNG to docs/images.
export default defineConfig({
  testDir: "./screenshots",
  timeout: 300_000,
  expect: { timeout: 20_000 },
  workers: 1,
  reporter: "list",
  use: {
    baseURL: process.env.TB_WEB_URL ?? "http://localhost:5173",
    ...devices["Desktop Chrome"],
    viewport: { width: 1280, height: 800 },
    colorScheme: "light",
  },
});
