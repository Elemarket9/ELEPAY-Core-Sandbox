import { describe, expect, it } from "vitest";
import { activeRegisterBranches, registerBranchReady } from "./PosTerminalBar";

describe("register branch directory", () => {
  const main = { id: "main", name: "Main", active: true };
  const closed = { id: "closed", name: "Closed", active: false };

  it("keeps registration disabled until a branch read succeeds", () => {
    expect(registerBranchReady(null, "")).toBe(false);
    expect(registerBranchReady(null, "main")).toBe(false);
    expect(registerBranchReady([], "")).toBe(true);
  });

  it("uses active branch choices and preserves the explicit counter-only option", () => {
    expect(activeRegisterBranches([main, closed])).toEqual([main]);
    expect(registerBranchReady([main, closed], "main")).toBe(true);
    expect(registerBranchReady([main, closed], "")).toBe(true);
  });

  it("asks for a new choice when a previously selected branch is no longer active", () => {
    expect(registerBranchReady([main, closed], "closed")).toBe(false);
    expect(registerBranchReady([], "main")).toBe(false);
  });
});
