import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { customerRegistrationRecovery } from "./MerchantTools";

describe("customer registration follow-up", () => {
  it.each([new TypeError("Connection lost"), new ApiError(503, "unavailable", "Unavailable"),
    new ApiError(408, "timeout", "Timed out"), new ApiError(200, "invalid_response", "Invalid response")])(
    "directs staff to the refreshed customer list when the save outcome is uncertain", (error) => {
      expect(customerRegistrationRecovery(error)).toMatch(/check the refreshed customer list.*before trying again/i);
    },
  );

  it("distinguishes an existing customer from a form error", () => {
    expect(customerRegistrationRecovery(new ApiError(409, "duplicate_phone", "Already exists")))
      .toMatch(/already exists.*refreshed customer list/i);
    expect(customerRegistrationRecovery(new ApiError(400, "phone_invalid", "Invalid phone"))).toBeNull();
  });
});
