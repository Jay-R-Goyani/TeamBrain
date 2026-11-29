import { expect, test, type Page } from "@playwright/test";
import { ENG_USER, signIn, signOut } from "./helpers";

// a real model can take a while on a laptop
const ANSWER = 200_000;

async function ask(page: Page, question: string) {
  await page.locator("#composer").fill(question);
  await page.keyboard.press("Enter");
}

const answered = (page: Page) => page.getByRole("button", { name: "Copy answer" }).or(page.getByText(/couldn't find enough information/));

test.describe("employee chat", () => {
  test("ask, read sources, follow up, then rename, reopen and delete the chat", async ({ page }) => {
    const name = `Travel allowance ${Date.now()}`;
    await signIn(page, ENG_USER);
    await expect(page.getByRole("button", { name: "What is our leave policy?", exact: true })).toBeVisible();

    await ask(page, "What is the daily allowance for domestic travel?");
    // the answer streams in, then the validated version with numbered sources replaces it
    await expect(page.getByRole("button", { name: "Stop generating" })).toBeVisible();
    await expect(answered(page).first()).toBeVisible({ timeout: ANSWER });
    await expect(page).toHaveURL(/\/c\/[0-9a-f-]{36}$/);
    const sources = page.getByRole("button", { name: /^Source \d+:/ });
    await expect(sources.first()).toBeVisible();

    // a citation opens a preview of the cited passage, checked against the user's access
    await sources.first().click();
    const preview = page.getByRole("dialog");
    await expect(preview).toBeVisible();
    await preview.getByRole("button", { name: "Close preview" }).click();

    await page.getByRole("button", { name: "Good answer" }).click();
    await expect(page.getByText("Thanks for the feedback.")).toBeVisible();

    // follow-up: same chat, both turns on screen
    const url = page.url();
    await ask(page, "and how do I book flights?");
    await expect(answered(page).nth(1)).toBeVisible({ timeout: ANSWER });
    expect(page.url()).toBe(url);
    await expect(page.locator("main").getByText("What is the daily allowance for domestic travel?")).toHaveCount(1);
    await expect(page.locator("main").getByText("and how do I book flights?")).toHaveCount(1);

    // the chat is in the history (the current one is marked); rename it
    const item = page.locator('aside a[aria-current="page"]');
    await expect(item).toHaveText("What is the daily allowance for domestic travel?");
    await item.hover();
    await item.locator("xpath=..").getByRole("button", { name: /^Options for/ }).click();
    await page.getByRole("menuitem", { name: "Rename" }).click();
    await page.getByLabel("Chat name").fill(name);
    await page.keyboard.press("Enter");
    await expect(page.locator("aside").getByRole("link", { name })).toBeVisible();

    // a new chat, then back to the renamed one: its turns come from the server
    await page.getByRole("link", { name: "New chat" }).first().click();
    await expect(page.getByRole("heading", { level: 1 })).toContainText("What would you like to know about");
    await page.locator("aside").getByRole("link", { name }).click();
    await expect(page.getByText("and how do I book flights?")).toBeVisible();

    // delete it
    await page.locator("aside").getByRole("link", { name }).hover();
    await page.locator("aside").getByRole("button", { name: `Options for ${name}` }).click();
    await page.getByRole("menuitem", { name: "Delete" }).click();
    await page.getByRole("dialog").getByRole("button", { name: "Delete" }).click();
    await expect(page.locator("aside").getByRole("link", { name })).toHaveCount(0);
    await expect(page).toHaveURL(/\/$/);
    await signOut(page);
  });

  test("stop ends an answer that's being written", async ({ page }) => {
    await signIn(page, ENG_USER);
    await ask(page, "Summarize everything about our deployment process in detail");
    await page.getByRole("button", { name: "Stop generating" }).click();
    await expect(page.getByText("Stopped.")).toBeVisible();
    await expect(page.getByRole("button", { name: "Send message" })).toBeVisible();
    await signOut(page);
  });

  test("search pages forward and back without repeats, and the app logs no errors", async ({ page }) => {
    const errors: string[] = [];
    page.on("console", (m) => m.type() === "error" && errors.push(m.text()));
    page.on("pageerror", (e) => errors.push(e.message));
    await signIn(page, ENG_USER);
    await page.getByRole("link", { name: "Search company knowledge" }).click();
    const box = page.getByRole("combobox", { name: "Search company knowledge" });
    await box.fill("travel");
    await box.press("Enter");
    const results = page.locator("ol[aria-busy]");
    const titles = async () => {
      await expect(results).toHaveAttribute("aria-busy", "false");
      // whole entries: the sample data has different documents with the same title
      return results.locator(":scope > li").allInnerTexts();
    };
    const pager = page.getByRole("navigation", { name: "Pages" });
    await expect(pager.getByText("Page 1")).toBeVisible();
    const first = await titles();
    await page.getByRole("button", { name: "Next" }).click();
    await expect(pager.getByText("Page 2")).toBeVisible();
    const second = await titles();
    expect(second.length).toBeGreaterThan(0);
    expect(second.filter((t) => first.includes(t))).toEqual([]);
    await page.goto(page.url());
    await page.getByRole("button", { name: "Previous" }).click();
    await expect(pager.getByText("Page 1")).toBeVisible();
    expect(await titles()).toEqual(first);
    await signOut(page);
    expect(errors).toEqual([]);
  });
});
