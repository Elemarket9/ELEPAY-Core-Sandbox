import { describe, expect, it } from "vitest";
import { sandboxShowcases } from "./SandboxShowcase";
import { sandboxTarget } from "./sandboxNavigation";

describe("public homepage visual examples", () => {
  it("opens a published, role-matched sandbox workflow from every visual", () => {
    expect(sandboxShowcases.map(({ id, target }) => [id, sandboxTarget(target)?.track])).toEqual([
      ["payments", "merchant"], ["restaurant", "restaurant"], ["wallet", "customer"], ["developer", "developer"],
    ]);
  });

  it("uses distinct test-entry paths rather than a real checkout or operations route", () => {
    expect(new Set(sandboxShowcases.map(item => item.target)).size).toBe(sandboxShowcases.length);
    expect(sandboxShowcases.every(({ target }) => /^\/(merchant|app|developer)(?:\/|\?|$)/.test(target))).toBe(true);
  });
});
