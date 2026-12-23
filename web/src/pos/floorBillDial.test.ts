import { describe, expect, it } from "vitest";
import { billPrintActionsDisabled, isCurrentBillDialRequest } from "./FloorPlanView";

describe("printed USSD bill response guard", () => {
  it("accepts a response that matches the active preview sequence and order", () => {
    expect(isCurrentBillDialRequest(3, 3, "order-a", "order-a")).toBe(true);
  });

  it("rejects a late response from an earlier bill", () => {
    expect(isCurrentBillDialRequest(4, 3, "order-b", "order-a")).toBe(false);
    expect(isCurrentBillDialRequest(4, 3, "order-a", "order-a")).toBe(false);
  });

  it("rejects a late response after the bill preview is closed", () => {
    expect(isCurrentBillDialRequest(4, 3, null, "order-a")).toBe(false);
  });

  it("disables Print bill and Mark printed while preparing a USSD code", () => {
    expect(billPrintActionsDisabled(true, null)).toEqual({ printDisabled: true, markPrintedDisabled: true });
    expect(billPrintActionsDisabled(false, "table-1")).toEqual({ printDisabled: false, markPrintedDisabled: true });
    expect(billPrintActionsDisabled(false, null)).toEqual({ printDisabled: false, markPrintedDisabled: false });
  });
});
