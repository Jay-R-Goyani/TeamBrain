import { defineConfig, devices } from "@playwright/test";

// End-to-end against the real local stack: Keycloak, the core API and the web app (make e2e
// starts what's missing). Answers come from the configured model, so allow for slow local LLMs.
export default defineConfig({
  testDir: "./e2e",
  timeout: 240_000,
  expect: { timeout: 20_000 },
  fullyParallel: false,
  workers: 1,
  reporter: [["list"], ["html", { open: "never", outputFolder: "playwright-report" }]],
  use: {
    baseURL: process.env.TB_WEB_URL ?? "http://localhost:5173",
    // a staging rehearsal on *.localhost uses Caddy's internal CA (TB_E2E_INSECURE_TLS=true)
    ignoreHTTPSErrors: process.env.TB_E2E_INSECURE_TLS === "true",
    trace: "retain-on-failure",
    screenshot: "only-on-failure",
  },
  projects: [{ name: "chromium", use: { ...devices["Desktop Chrome"] } }],
});
