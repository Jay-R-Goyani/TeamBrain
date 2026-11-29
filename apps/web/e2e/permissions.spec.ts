import { expect, test, type Page } from "@playwright/test";
import { ENG_USER, HR_USER, OTHER_TENANT_USER, signIn, signOut } from "./helpers";

const RESTRICTED = "Salary Bands FY2026";

async function askAndWait(page: Page, question: string) {
  await page.locator("#composer").fill(question);
  await page.keyboard.press("Enter");
  await expect(page.getByRole("button", { name: "Copy answer" }).or(page.getByText(/couldn't find enough information/)).first()).toBeVisible({
    timeout: 200_000,
  });
}

test.describe("permissions and tenants", () => {
  test("an HR-only document can't be searched, cited or opened by engineering, and can by HR", async ({ page }) => {
    await signIn(page, ENG_USER);
    await page.goto(`/search?q=${encodeURIComponent(RESTRICTED)}`);
    await expect(page.getByRole("status").filter({ hasText: /Page 1|No results/ })).toBeVisible();
    await expect(page.getByRole("button", { name: RESTRICTED })).toHaveCount(0);
    await page.goto("/");
    await askAndWait(page, "What are the salary bands for FY2026?");
    await expect(page.getByRole("button", { name: new RegExp(`Source \\d+: ${RESTRICTED}`) })).toHaveCount(0);
    await expect(page.getByText(/LPA/)).toHaveCount(0);
    await signOut(page);

    await signIn(page, HR_USER);
    await page.goto(`/search?q=${encodeURIComponent(RESTRICTED)}`);
    await expect(page.getByRole("button", { name: RESTRICTED }).first()).toBeVisible();
    await signOut(page);
  });

  test("a document the user can't read can't be opened by its URL", async ({ page }) => {
    await signIn(page, HR_USER);
    const id = await page.evaluate(async (title) => {
      const key = Object.keys(sessionStorage).find((k) => k.startsWith("oidc.user:"))!;
      const token = JSON.parse(sessionStorage.getItem(key)!).access_token;
      const res = await fetch(`/api/v1/search?q=${encodeURIComponent(title)}&size=5`, { headers: { Authorization: `Bearer ${token}` } });
      const body = await res.json();
      return body.results.find((r: { title: string }) => r.title === title).documentId as string;
    }, RESTRICTED);
    await page.goto(`/documents/${id}`);
    await expect(page.getByRole("heading", { level: 1, name: RESTRICTED })).toBeVisible();
    await signOut(page);

    await signIn(page, ENG_USER);
    await page.goto(`/documents/${id}`);
    await expect(page.getByText("This document isn't available")).toBeVisible();
    await expect(page.getByText(/LPA/)).toHaveCount(0);
    await signOut(page);
  });

  test("a user of another company sees only their own company's content", async ({ page }) => {
    test.skip(!OTHER_TENANT_USER, "set TB_E2E_OTHER_TENANT_USER to a user of a second seeded tenant");
    await signIn(page, OTHER_TENANT_USER);
    await expect(page.getByRole("heading", { level: 1 })).not.toContainText("Kayzen");
    await page.goto(`/search?q=${encodeURIComponent(RESTRICTED)}`);
    await expect(page.getByRole("status").filter({ hasText: /Page 1|No results/ })).toBeVisible();
    await expect(page.getByRole("button", { name: RESTRICTED })).toHaveCount(0);
    await expect(page.getByText(/kayzen\.tech/)).toHaveCount(0);
    await page.goto("/");
    await askAndWait(page, "What are Kayzen Technology's product priorities?");
    // Globex has its own (generated) roadmap; nothing of Kayzen's (authors, emails, previews) may show up
    await expect(page.getByText(/kayzen\.tech/)).toHaveCount(0);
    await signOut(page);
  });

  test("employees don't get the admin area", async ({ page }) => {
    await signIn(page, ENG_USER);
    await page.locator("aside").getByRole("button").last().click();
    await expect(page.getByRole("menuitem", { name: "Workspace admin" })).toHaveCount(0);
    await page.keyboard.press("Escape");
    await page.goto("/admin");
    await expect(page.getByText("Workspace admins only")).toBeVisible();
    await signOut(page);
  });
});
