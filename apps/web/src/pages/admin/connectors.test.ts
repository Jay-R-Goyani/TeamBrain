import { describe, expect, it } from "vitest";
import type { Field } from "@/api/workspace";
import { oauthError, runCounts, selectDefaults } from "./connectors";

const field = (f: Partial<Field> & { key: string }): Field => ({ label: f.key, required: false, secret: false, type: "text", ...f });

describe("connector helpers", () => {
  it("seeds every select with its first option so the shown value is sent", () => {
    expect(
      selectDefaults([
        field({ key: "region", type: "select", options: ["eu", "us"] }),
        field({ key: "site" }),
        field({ key: "empty", type: "select", options: [] }),
      ]),
    ).toEqual({ region: "eu" });
  });

  it("turns OAuth callback reasons into readable text", () => {
    expect(oauthError("authorization was not granted: access_denied")).toMatch(/wasn't approved/);
    expect(oauthError("missing state or code")).toMatch(/^Connecting failed: /);
    expect(oauthError("<b>weird</b>")).not.toMatch(/[<>]/);
  });

  it("summarises a run's counts, leaving out zeros", () => {
    expect(runCounts({ created: 12, updated: 0, deleted: 2, pages: 4 })).toBe("12 new · 2 removed");
    expect(runCounts(null)).toBe("");
  });
});
