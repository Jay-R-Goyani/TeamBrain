import { describe, expect, it, vi } from "vitest";

vi.mock("@/auth/oidc", () => ({ userManager: { getUser: async () => null } }));

const { connectorsRefetchInterval, watchSync } = await import("./workspace");
type C = Parameters<typeof connectorsRefetchInterval>[0];

const connector = (id: string, status: string) => ({ id, status }) as unknown as NonNullable<C>[number];

describe("connector polling", () => {
  it("polls while a source syncs and stops when nothing does", () => {
    expect(connectorsRefetchInterval([connector("a", "syncing")])).toBe(3000);
    expect(connectorsRefetchInterval([connector("a", "connected")])).toBe(false);
  });

  it("keeps checking after Sync now until the run shows up, for a minute at most", () => {
    const now = 1_000_000;
    watchSync("a", now);
    expect(connectorsRefetchInterval([connector("a", "connected")], now + 1000)).toBe(3000);
    expect(connectorsRefetchInterval([connector("a", "connected")], now + 61_000)).toBe(false);
    watchSync("a", now);
    // seen syncing: from here on its status decides
    connectorsRefetchInterval([connector("a", "syncing")], now + 2000);
    expect(connectorsRefetchInterval([connector("a", "connected")], now + 4000)).toBe(false);
  });
});
