import { describe, expect, it } from "vitest";
import { restaurantTodayReport, restaurantTodayReportPath } from "./RestaurantManager";
import type { DailyReport } from "./pos/reportingHelpers";

describe("restaurant Today report", () => {
  const report = { merchantId: "shop", branchId: null, businessDate: "2026-12-20" } as DailyReport;

  it("lets the report service choose today's business date", () => {
    const url = new URL(restaurantTodayReportPath("shop & cafe"), "https://test.invalid");
    expect(url.pathname).toBe("/v1/pos/reports/daily");
    expect(url.searchParams.get("merchantId")).toBe("shop & cafe");
    expect(url.searchParams.has("date")).toBe(false);
  });

  it("uses the report date from the server only for this whole restaurant", () => {
    expect(restaurantTodayReport(report, "shop")).toBe(report);
    expect(restaurantTodayReport({ ...report, branchId: "branch" }, "shop")).toBeNull();
    expect(restaurantTodayReport(report, "another shop")).toBeNull();
  });
});
