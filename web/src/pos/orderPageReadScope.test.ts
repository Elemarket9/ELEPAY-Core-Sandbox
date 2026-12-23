import { describe, expect, it } from "vitest";
import { createOrderPageReadScope } from "./orderPageReadScope";

describe("order history reads", () => {
  it("does not let a poll run while an older page is loading", () => {
    const scope = createOrderPageReadScope();
    const older = scope.begin()!;
    expect(scope.begin()).toBeNull();
    expect(older.isCurrent()).toBe(true);
    older.finish();
    expect(scope.begin()?.isCurrent()).toBe(true);
  });

  it("discards a late result from the previous filter", async () => {
    const old = createOrderPageReadScope();
    const request = old.begin()!;
    let shown = "";
    const pending = Promise.resolve("Previous filter").then((value) => {
      if (request.isCurrent()) shown = value;
    });
    old.invalidate();
    const next = createOrderPageReadScope().begin()!;
    if (next.isCurrent()) shown = "Current filter";
    await pending;
    expect(shown).toBe("Current filter");
  });

  it("does not let a cleaned-up request release a later read", () => {
    const scope = createOrderPageReadScope();
    const first = scope.begin()!;
    scope.invalidate();
    const second = scope.begin()!;
    first.finish();
    expect(second.isCurrent()).toBe(true);
  });
});
