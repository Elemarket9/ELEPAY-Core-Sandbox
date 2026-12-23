import { describe, expect, it } from "vitest";
import { beginOrderDetail } from "./orderDetailSelection";

describe("selected order details", () => {
  it("ignores a prior order completing after the new selection", async () => {
    const scope = { current: 0 };
    const old = beginOrderDetail(scope);
    let finishOld!: (value: string) => void;
    const delayed = new Promise<string>((resolve) => { finishOld = resolve; });
    let shown = "";
    const previous = delayed.then((value) => { if (old()) shown = value; });
    const current = beginOrderDetail(scope);
    if (current()) shown = "Receipt B";
    finishOld("Receipt A");
    await previous;
    expect(shown).toBe("Receipt B");
  });

  it("invalidates pending results after closing and reopening the same order", () => {
    const scope = { current: 0 };
    const first = beginOrderDetail(scope);
    ++scope.current;
    expect(first()).toBe(false);
    const reopened = beginOrderDetail(scope);
    expect(first()).toBe(false);
    expect(reopened()).toBe(true);
  });
});
