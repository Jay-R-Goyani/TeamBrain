import { describe, expect, it } from "vitest";
import { sourceLabel, sourceType } from "./sources";

describe("sources", () => {
  it("names a workspace's second connection of a type after the type and its own name", () => {
    expect(sourceType("jira.eu")).toBe("jira");
    expect(sourceType("gitlab-handbook")).toBe("gitlab-handbook");
    expect(sourceLabel("jira")).toBe("Jira");
    expect(sourceLabel("jira.eu")).toBe("Jira (eu)");
    expect(sourceLabel("unknown")).toBe("unknown");
  });
});
