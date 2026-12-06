import { expect, test, type Page } from "@playwright/test";
import { ADMIN_USER, ENG_USER, HR_USER, signIn } from "../e2e/helpers";

const OUT = "../../docs/images";
const ANSWER = 240_000;

async function ask(page: Page, text: string) {
  await page.locator("#composer").fill(text);
  await page.keyboard.press("Enter");
}

const answered = (page: Page) =>
  page.getByRole("button", { name: "Copy answer" }).or(page.getByText(/couldn't find enough information/));

async function shot(page: Page, name: string) {
  await page.waitForLoadState("networkidle");
  await page.screenshot({ path: `${OUT}/${name}.png` });
}

test("answer with citations", async ({ page }) => {
  await signIn(page, ENG_USER);
  await ask(page, "When is the mobile app launching, and what's blocking it?");
  await expect(answered(page).first()).toBeVisible({ timeout: ANSWER });
  await expect(page.getByRole("button", { name: /^Source \d+:/ }).first()).toBeVisible();
  await shot(page, "answer-with-citations");
});

test("same question, two users", async ({ page }) => {
  const question = "What are the salary bands?";
  await signIn(page, ENG_USER);
  await ask(page, question);
  await expect(answered(page).first()).toBeVisible({ timeout: ANSWER });
  await shot(page, "permissions-engineer");

  await page.context().clearCookies();
  await page.evaluate(() => { sessionStorage.clear(); localStorage.clear(); });
  await signIn(page, HR_USER);
  await ask(page, question);
  await expect(answered(page).first()).toBeVisible({ timeout: ANSWER });
  await shot(page, "permissions-hr");
});

test("expert finder", async ({ page }) => {
  await signIn(page, ENG_USER);
  await page.goto(`/people?q=${encodeURIComponent("Kafka")}`);
  await expect(page.locator("section[aria-busy=false]")).toBeVisible({ timeout: 30_000 });
  await expect(page.getByText("Strong evidence").first()).toBeVisible();
  await shot(page, "expert-finder");
});

test("approved action", async ({ page }) => {
  await signIn(page, ENG_USER);
  await ask(page, "Create a Jira task for the reporting pipeline issue.");
  const card = page.getByRole("article", { name: /Proposed action: Create Jira issue/ });
  await expect(card).toBeVisible({ timeout: ANSWER });
  await expect(card.getByRole("button", { name: /Approve/ })).toBeVisible();
  // the card is taller than the window: capture the card itself
  await page.setViewportSize({ width: 1280, height: 1600 });
  await page.waitForLoadState("networkidle");
  await card.screenshot({ path: `${OUT}/approved-action.png` });
});

test("request trace", async ({ page }) => {
  test.skip(!ADMIN_USER, "set TB_E2E_ADMIN_USER to the Kayzen workspace admin (make seed prints it)");
  await signIn(page, ADMIN_USER);
  await page.goto("/admin/requests");
  await expect(page.getByText("Requests, last 24 h")).toBeVisible();
  const rows = page.getByRole("table", { name: "Requests" }).locator("tbody tr");
  await expect(rows.first()).toBeVisible();
  await rows.first().getByRole("link").click();
  await page.waitForLoadState("networkidle");
  await shot(page, "request-trace");
});

test("sensitive-data panel", async ({ page }) => {
  test.skip(!ADMIN_USER, "set TB_E2E_ADMIN_USER to the Kayzen workspace admin (make seed prints it)");
  await signIn(page, ADMIN_USER);
  await page.goto("/admin");
  const panel = page.locator("section").filter({ has: page.getByRole("heading", { name: "Sensitive data" }) });
  await expect(panel).toBeVisible();
  await page.waitForLoadState("networkidle");
  await panel.screenshot({ path: `${OUT}/sensitive-data.png` });
});
