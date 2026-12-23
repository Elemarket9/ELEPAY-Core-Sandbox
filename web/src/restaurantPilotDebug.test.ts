import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { kitchenLaunchMerchant, kitchenLaunchPath } from "./kds/setup";
import { confirmedPilotDecision, confirmedPilotReviewStatus, uncertainPilotReview } from "./pilotReviewRecovery";

describe("restaurant pilot handoff recovery", () => {
  it("selects the intended restaurant when an owner has multiple businesses", () => {
    const merchants = [{ id: "a" }, { id: "b" }];
    expect(kitchenLaunchPath("b")).toBe("/kitchen?shop=b");
    expect(kitchenLaunchMerchant(merchants, "b")).toEqual({ id: "b" });
    expect(kitchenLaunchMerchant(merchants, "unavailable")).toBeNull();
    expect(kitchenLaunchMerchant(merchants, null)).toEqual({ id: "a" });
  });
  it("only treats separately read state for the intended application as confirmation", () => {
    const saved = { id: "a", status: "active", restaurantPilot: true };
    expect(confirmedPilotDecision(saved, "a", "approve")).toBe(true);
    expect(confirmedPilotDecision(saved, "b", "approve")).toBe(false);
    expect(confirmedPilotDecision({ ...saved, status: "pending_review" }, "a", "approve")).toBe(false);
    expect(confirmedPilotDecision({ ...saved, status: "rejected" }, "a", "reject")).toBe(true);
    expect(confirmedPilotReviewStatus({ ...saved, status: "suspended" }, "a")).toBe(true);
    expect(confirmedPilotReviewStatus({ ...saved, status: "pending_review" }, "a")).toBe(false);
  });
  it("separates a dropped reply from a confirmed screening hold", () => {
    expect(uncertainPilotReview(new ApiError(408, "request_timeout", "Request timed out"))).toBe(true);
    expect(uncertainPilotReview(new TypeError("Connection lost"))).toBe(true);
    expect(uncertainPilotReview(new ApiError(409, "screening_hold", "Screening hold"))).toBe(false);
  });
});
