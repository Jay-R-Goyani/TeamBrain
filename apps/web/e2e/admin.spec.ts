import { expect, test } from "@playwright/test";
import { ADMIN_USER, signIn, signOut } from "./helpers";

test.describe("workspace admin", () => {
  test.skip(!ADMIN_USER, "set TB_E2E_ADMIN_USER to the Kayzen workspace admin (make seed prints it)");

  test("overview, connections with a real sync, and users", async ({ page }) => {
    await signIn(page, ADMIN_USER);
    await page.locator("aside").getByRole("button").last().click();
    await page.getByRole("menuitem", { name: "Workspace admin" }).click();

    // overview: real numbers, clearly a demo workspace
    await expect(page.getByRole("heading", { level: 1, name: "Overview" })).toBeVisible();
    await expect(page.getByText("Demo workspace.")).toBeVisible();
    await expect(page.getByText("Searchable documents")).toBeVisible();

    // connections: the sample data source is connected; syncing it runs a real sync
    await page.getByRole("link", { name: "Connections", exact: true }).click();
    const sample = page.locator("li").filter({ has: page.getByRole("heading", { level: 3, name: /Kayzen/ }) }).first();
    await expect(sample.getByText("Connected")).toBeVisible();
    await sample.getByRole("button", { name: "Sync now" }).click();
    await expect(sample.getByText(/Syncing|Connected/).first()).toBeVisible();
    await expect(sample.getByText("Connected")).toBeVisible({ timeout: 120_000 });

    // a source that needs the company's own OAuth app explains itself instead of faking a connection
    await page.getByRole("listitem").filter({ hasText: "Google Drive" }).getByRole("button", { name: "Connect" }).click();
    const dialog = page.getByRole("dialog");
    await expect(dialog.getByText("Read-only.")).toBeVisible();
    await expect(dialog.getByLabel(/Client ID/i)).toBeVisible();
    await dialog.getByRole("button", { name: "Cancel" }).click();
    await expect(page.getByRole("listitem").filter({ hasText: "GitHub" }).getByText("Coming soon")).toBeVisible();

    // users come from the identity provider, with their groups
    await page.getByRole("link", { name: "Users & groups" }).click();
    await page.getByLabel("Find people").fill("aadi");
    await page.getByRole("button", { name: "Search" }).click();
    await expect(page.getByRole("cell", { name: /aadi\.naik@kayzen\.tech/ })).toBeVisible();
    await signOut(page);
  });
});
