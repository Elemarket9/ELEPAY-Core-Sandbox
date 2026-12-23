import { describe, expect, it } from "vitest";
import { initialWaiterRestaurant } from "./WaiterWorkspace";

describe("waiter workspace links", () => {
  const waiters = [{ id: "counter-a" }, { id: "counter-b" }];

  it("opens the exact linked restaurant even when it is not the first", () => {
    expect(initialWaiterRestaurant(waiters, "counter-b")).toBe("counter-b");
  });

  it("does not open another restaurant for an unavailable or empty explicit link", () => {
    expect(initialWaiterRestaurant(waiters, "closed-restaurant")).toBe("");
    expect(initialWaiterRestaurant(waiters, "")).toBe("");
  });

  it("uses the first membership for the general waiter workspace", () => {
    expect(initialWaiterRestaurant(waiters, null)).toBe("counter-a");
    expect(initialWaiterRestaurant([], null)).toBe("");
  });
});
