import { describe, expect, it } from "vitest";
import { merchantOnboardingPath } from "./Ops";
import { restaurantManagerMemberships, restaurantMemberForLink, restaurantSetupPath,
  restaurantWorkspaceStatus, type RestaurantMembership } from "./restaurantManagerRoutes";

const owner: RestaurantMembership = { id: "pilot-a", tradingName: "Pilot A", kind: "merchant", role: "owner",
  status: "pending_review", restaurantPilot: true };

describe("restaurant pilot routing", () => {
  it("selects only pilot restaurants managed by the signed-in account", () => {
    const admin = { ...owner, id: "pilot-b", role: "admin" };
    expect(restaurantManagerMemberships([owner, admin, { ...owner, role: "waiter" }, { ...owner, role: "cashier" },
      { ...owner, role: "finance" }, { ...owner, restaurantPilot: false }, { ...owner, kind: "marketplace" }]))
      .toEqual([owner, admin]);
  });
  it("does not substitute a different restaurant for an unavailable linked restaurant", () => {
    expect(restaurantMemberForLink([owner], "pilot-b")).toBeNull();
    expect(restaurantMemberForLink([owner], "pilot-a")).toEqual(owner);
    expect(restaurantSetupPath(owner.id)).toBe("/restaurant-manager?restaurant=pilot-a&view=setup");
  });
  it("keeps pending and inactive merchants out of the working dashboard", () => {
    expect(restaurantWorkspaceStatus(owner)).toBe("pending");
    expect(restaurantWorkspaceStatus({ ...owner, status: "active" })).toBe("active");
    expect(restaurantWorkspaceStatus({ ...owner, status: "suspended" })).toBe("unavailable");
    expect(restaurantWorkspaceStatus({ ...owner, status: "rejected" })).toBe("unavailable");
  });
  it("filters the pilot queue before the backend result cap and leaves the general queue available", () => {
    expect(merchantOnboardingPath("pending_review", true)).toBe("/v1/ops/merchants?status=pending_review&restaurantPilot=true");
    expect(merchantOnboardingPath("active", true)).toBe("/v1/ops/merchants?status=active&restaurantPilot=true");
    expect(merchantOnboardingPath("all", false)).toBe("/v1/ops/merchants");
  });
});
