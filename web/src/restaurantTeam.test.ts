import { describe, expect, it } from "vitest";
import { restaurantBranchLabel } from "./RestaurantTeam";

describe("restaurant team branch labels", () => {
  it("does not misstate a missing branch name as unrestricted access", () => {
    expect(restaurantBranchLabel("unknown", null)).toBe("Assigned branch unavailable");
    expect(restaurantBranchLabel(null, [])).toBe("Not branch-assigned");
  });
  it("names the assigned branch and identifies inactive branches", () => {
    expect(restaurantBranchLabel("b", [{ id: "b", name: "Osu", active: false }])).toBe("Osu (inactive)");
  });
});
