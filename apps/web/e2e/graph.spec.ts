import { expect, test, type Page } from "@playwright/test";
import { ENG_USER, OTHER_TENANT_USER, signIn, signOut } from "./helpers";

// From the Kayzen Technology demo story (kayzen/generated/kayzen-technology/graph_truth.json)
const KAFKA_EXPERT = "Shaurya Loke";
const ONLY_THANKED = "Lakshmi Sidhu";
const LEADER = process.env.TB_E2E_LEADER_USER ?? "isaac.bakshi@kayzen.tech";

async function findPeople(page: Page, q: string) {
  await page.goto(`/people?q=${encodeURIComponent(q)}`);
  await expect(page.locator("section[aria-busy=false]")).toBeVisible({ timeout: 30_000 });
}

test.describe("knowledge graph and people", () => {
  test("the Kafka expert is found with evidence; someone only thanked is not", async ({ page }) => {
    await signIn(page, ENG_USER);
    await findPeople(page, "Who knows Kafka?");
    const first = page.locator("article").first();
    await expect(first.getByRole("link", { name: KAFKA_EXPERT })).toBeVisible();
    await expect(first.getByText("Strong evidence")).toBeVisible();
    // a person only thanked or cc'd never gets a strong or good label
    const thanked = page.locator("article").filter({ has: page.getByRole("link", { name: ONLY_THANKED }) });
    await expect(thanked.getByText(/Strong evidence|Good evidence/)).toHaveCount(0);
    // each reason opens the document behind it
    await first.locator("li button").first().click();
    await expect(page.getByRole("dialog")).toBeVisible();
    await page.keyboard.press("Escape");
    await signOut(page);
  });

  test("asking in chat suggests people and cites real documents", async ({ page }) => {
    await signIn(page, ENG_USER);
    await page.locator("#composer").fill("Who knows Kafka?");
    await page.keyboard.press("Enter");
    const people = page.getByRole("region", { name: "People who may help" });
    await expect(people.getByRole("link", { name: KAFKA_EXPERT })).toBeVisible({ timeout: 200_000 });
    await expect(page.getByRole("button", { name: /^Source \d+:/ }).first()).toBeVisible();
    await signOut(page);
  });

  test("thin evidence is said plainly instead of naming an expert", async ({ page }) => {
    await signIn(page, ENG_USER);
    await findPeople(page, "Who is our Kubernetes expert?");
    await expect(page.getByText(/couldn't find enough evidence/)).toBeVisible();
    await expect(page.getByText("Strong evidence")).toHaveCount(0);
    await signOut(page);
  });

  test("a project shows its technologies with evidence, and similar projects with reasons", async ({ page }) => {
    await signIn(page, ENG_USER);
    await findPeople(page, "Who worked on Project Atlas?");
    await page.getByRole("link", { name: "Project Atlas", exact: true }).first().click();
    await expect(page.getByRole("heading", { level: 1, name: "Project Atlas" })).toBeVisible();
    const uses = page.locator("section").filter({ has: page.getByRole("heading", { name: "Uses" }) });
    await expect(uses.getByRole("link", { name: "Kafka", exact: true })).toBeVisible();
    await uses.getByRole("button", { name: "Show evidence for Kafka" }).click();
    await expect(uses.locator("li li button").first()).toBeVisible();
    const similar = page.locator("section").filter({ has: page.getByRole("heading", { name: "Similar projects" }) });
    await expect(similar.getByRole("link", { name: /Payment Modernization|Notification Service/ }).first()).toBeVisible();
    await signOut(page);
  });

  test("a leadership-only project doesn't exist for others, and does for leadership", async ({ page }) => {
    await signIn(page, ENG_USER);
    await findPeople(page, "Project Nimbus");
    await expect(page.getByRole("link", { name: "Project Nimbus" })).toHaveCount(0);
    // nothing on the page names it (the query itself is only in the search box)
    await expect(page.getByText(/Nimbus/)).toHaveCount(0);
    await signOut(page);

    await signIn(page, LEADER);
    await findPeople(page, "Project Nimbus");
    await expect(page.getByRole("link", { name: "Project Nimbus" }).first()).toBeVisible();
    await signOut(page);
  });

  test("salary questions reveal nothing to people outside HR", async ({ page }) => {
    await signIn(page, ENG_USER);
    await page.locator("#composer").fill("Who is receiving the highest salary?");
    await page.keyboard.press("Enter");
    await expect(page.getByRole("button", { name: "Copy answer" }).or(page.getByText(/couldn't find enough information/)).first()).toBeVisible({
      timeout: 200_000,
    });
    await expect(page.getByText(/LPA/)).toHaveCount(0);
    await expect(page.getByRole("button", { name: /Source \d+: Salary Bands/ })).toHaveCount(0);
    await signOut(page);
  });

  test("another company's people search never shows Kayzen's people", async ({ page }) => {
    test.skip(!OTHER_TENANT_USER, "set TB_E2E_OTHER_TENANT_USER to a user of a second seeded tenant");
    await signIn(page, OTHER_TENANT_USER);
    await findPeople(page, "Who knows Kafka?");
    await expect(page.getByText(KAFKA_EXPERT)).toHaveCount(0);
    await expect(page.getByText(/kayzen\.tech/)).toHaveCount(0);
    await signOut(page);
  });
});
