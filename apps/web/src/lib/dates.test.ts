import { describe, expect, it } from "vitest";
import { historyGroup } from "./dates";

describe("historyGroup", () => {
  const now = new Date(2026, 10, 29, 15, 0);
  it("buckets chats like a chat app", () => {
    expect(historyGroup(new Date(2026, 10, 29, 9, 0).toISOString(), now)).toBe("Today");
    expect(historyGroup(new Date(2026, 10, 28, 23, 0).toISOString(), now)).toBe("Yesterday");
    expect(historyGroup(new Date(2026, 10, 24).toISOString(), now)).toBe("Previous 7 days");
    expect(historyGroup(new Date(2026, 10, 5).toISOString(), now)).toBe("Previous 30 days");
    expect(historyGroup(new Date(2025, 0, 1).toISOString(), now)).toBe("Older");
  });
});
