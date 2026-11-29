import { expect, type Page } from "@playwright/test";

// Kayzen demo users (make seed sets TEAMBRAIN_DEMO_PASSWORD for all of them)
export const HR_USER = process.env.TB_E2E_HR_USER ?? "aditya.shanker@kayzen.tech";
export const ENG_USER = process.env.TB_E2E_ENG_USER ?? "aadi.naik@kayzen.tech";
// a workspace admin of the Kayzen demo workspace (make seed prints it); admin tests skip without it
export const ADMIN_USER = process.env.TB_E2E_ADMIN_USER ?? "";
// a user of a second tenant; skipped unless set (see docs/development/local-development.md)
export const OTHER_TENANT_USER = process.env.TB_E2E_OTHER_TENANT_USER ?? "";
export const PASSWORD = process.env.TB_E2E_PASSWORD ?? "";

export async function signIn(page: Page, email: string) {
  if (!PASSWORD) throw new Error("set TB_E2E_PASSWORD (the TEAMBRAIN_DEMO_PASSWORD from .env)");
  await page.goto("/");
  await page.getByRole("button", { name: "Sign in with your company account" }).click();
  await page.locator("#username").fill(email);
  await page.locator("#password").fill(PASSWORD);
  await page.locator("#kc-login").click();
  await expect(page.getByRole("heading", { level: 1 })).toContainText("What would you like to know about");
}

export async function signOut(page: Page) {
  // the user menu sits at the bottom of the sidebar (or of the admin page)
  await page.goto("/");
  await page.locator("aside").getByRole("button").last().click();
  await page.getByRole("menuitem", { name: "Sign out" }).click();
  // back from Keycloak's logout endpoint: the session there is gone
  await expect(page.getByRole("button", { name: "Sign in with your company account" })).toBeVisible();
  await page.waitForLoadState("networkidle");
}
