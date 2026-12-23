import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { payrollCalculationError } from "./MerchantTools";

describe("payroll calculation recovery", () => {
  it("does not claim a lost response means that nothing was created", () => {
    expect(payrollCalculationError(new Error("connection reset"))).toContain("Check the refreshed payroll list");
    expect(payrollCalculationError(new ApiError(408, "request_timeout", "timeout"))).toContain("Check the refreshed payroll list");
  });

  it("directs staff to an existing draft and preserves explicit validation errors", () => {
    expect(payrollCalculationError(new ApiError(409, "payroll_exists", "Exists"))).toContain("Open it from the refreshed payroll list");
    expect(payrollCalculationError(new ApiError(400, "period_invalid", "Choose a valid month and year"))).toBe("Choose a valid month and year");
  });
});
