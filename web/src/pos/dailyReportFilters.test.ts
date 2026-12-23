import { describe, expect, it } from "vitest";
import { dailyReportMatches } from "./reportingHelpers";

describe("daily report selection", () => {
  const report = { merchantId: "m1", businessDate: "2026-12-19", branchId: "br-a" };
  it("accepts a matching report, including an implicit server-assigned branch", () => {
    expect(dailyReportMatches(report, "m1", "2026-12-19", "br-a")).toBe(true);
    expect(dailyReportMatches(report, "m1", "2026-12-19", "")).toBe(true);
  });
  it("rejects the previous date, another merchant or a different explicit branch", () => {
    expect(dailyReportMatches(report, "m1", "2026-12-20", "br-a")).toBe(false);
    expect(dailyReportMatches(report, "m2", "2026-12-19", "br-a")).toBe(false);
    expect(dailyReportMatches(report, "m1", "2026-12-19", "br-b")).toBe(false);
    expect(dailyReportMatches(null, "m1", "2026-12-19", "br-a")).toBe(false);
  });
});
