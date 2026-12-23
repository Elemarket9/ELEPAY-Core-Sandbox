import { describe, expect, it, vi } from "vitest";
import { renderToStaticMarkup } from "react-dom/server";
import { EndOfDayReconciliation, matchesRefreshedDeclaration, unconfirmedDeclarationError, type Reconciliation } from "./LaunchViews";
import { ApiError } from "../api";
import { useApiQuery } from "../useApiQuery";
import { todayInAccra } from "./reportingHelpers";

vi.mock("../useApiQuery", () => ({ useApiQuery: vi.fn() }));
const date = todayInAccra();
const saved: Reconciliation = {
  id: "test-check", merchantId: "test-merchant", branchId: null, businessDate: date, status: "VARIANCE",
  recordedTotalPesewas: 1000, declaredTotalPesewas: 980, varianceTotalPesewas: -20,
  tolerancePesewas: 10, revision: 2, notes: "Test count", submittedBy: "Test staff", submittedAt: "2026-11-01T00:00:00Z",
  lines: [{ tenderType: "CASH", settlementChannel: "CASH", recordedPesewas: 1000, recordedCount: 1, referencedCount: 0, declaredPesewas: 980, variancePesewas: -20, recordedNowPesewas: 1000 }],
  recordedNowTotalPesewas: 1000, changedSinceSignOff: false,
};

function renderEndOfDay(report: object | null, error: string | null, history: object[] | null = [], historyError: string | null = null, selected: object[] | null = history, selectedError: string | null = historyError) {
  vi.mocked(useApiQuery).mockImplementation((path) => {
    const preview = path?.includes("/reconciliations/preview");
    const hist = !preview && path?.includes("/reconciliations");
    const exactDay = hist && path?.includes("from=");
    const data = preview ? report : exactDay ? selected : hist ? history : [];
    const err = preview ? error : exactDay ? selectedError : hist ? historyError : null;
    return { data, error: err, loading: data === null && err === null, reload: vi.fn() };
  });
  return renderToStaticMarkup(<EndOfDayReconciliation merchantId="test-merchant" />);
}
describe("end-of-day statement accuracy", () => {
  it("does not display zero recorded takings while the report is loading", () => {
    const html = renderEndOfDay(null, null);
    expect(html).toContain("Loading recorded takings");
    expect(html).not.toContain("recorded GH₵0.00");
    expect(html).toMatch(/<button[^>]*disabled[^>]*>Save end of day/);
  });
  it("reports unavailable takings instead of a zero report", () => {
    const html = renderEndOfDay(null, "timeout");
    expect(html).toContain("Recorded takings unavailable");
    expect(html).not.toContain("recorded GH₵0.00");
  });
  it("does not present empty reconciliation history after a failed read", () => {
    const html = renderEndOfDay({ tenders: [] }, null, null, "timeout");
    expect(html).toContain("Reconciliation history unavailable");
    expect(html).not.toContain("No end-of-day checks yet");
  });
  it("loads saved selected-day data independently of the recent history list", () => {
    const html = renderEndOfDay({ branchId: null, tenders: [] }, null, [], null, [saved]);
    expect(useApiQuery).toHaveBeenCalledWith(expect.stringContaining("/v1/pos/reconciliations/preview?"));
    expect(useApiQuery).toHaveBeenCalledWith(expect.stringContaining(`from=${date}&to=${date}`));
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
  });
  it("tells the manager to recount a signed-off day whose takings changed afterwards", () => {
    const stale = { ...saved, changedSinceSignOff: true, recordedNowTotalPesewas: 400 };
    const html = renderEndOfDay({ branchId: null, tenders: [] }, null, [stale], null, [stale]);
    expect(html).toContain("Changed since sign-off");
    expect(html).toContain("Money for this day moved after it was signed off");
    expect(html).toContain("Count again and update the end of day");
    expect(renderEndOfDay({ branchId: null, tenders: [] }, null, [saved], null, [saved])).not.toContain("Changed since sign-off");
  });
  it("uses the server-resolved branch when selecting the saved declaration", () => {
    const html = renderEndOfDay({ branchId: "test-branch", tenders: [] }, null, [], null, [{ ...saved, branchId: "test-branch" }]);
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
  });
  it("prefills the actual saved declaration, tolerance and notes when updating", () => {
    const html = renderEndOfDay({ tenders: [{ tenderType: "CASH", recordedPesewas: 1000, recordedCount: 1 }] }, null, [saved]);
    expect(html).toContain("Update end of day");
    expect(html).toContain('value="9.80"');
    expect(html).toContain('value="0.10"');
    expect(html).toContain('value="Test count"');
    expect(html).toContain("recorded GH₵10.00");
  });
  it("shows net negative or refunded tenders from the reconciliation preview", () => {
    const html = renderEndOfDay({
      tenders: [{ tenderType: "EXTERNAL_CARD", recordedPesewas: -500, recordedCount: 0, referencedCount: 0 }],
    }, null, []);
    expect(html).toContain("External Card POS");
    expect(html).toContain("recorded -GH₵5.00");
  });
});


describe("unconfirmed end-of-day submission", () => {
  const attempt = { revisionBefore: 1, declared: { CASH: 980 }, tolerancePesewas: 10, notes: "Test count" };
  it("requires a newer saved revision with matching entered totals, tolerance and notes", () => {
    expect(matchesRefreshedDeclaration(saved, attempt)).toBe(true);
    expect(matchesRefreshedDeclaration({ ...saved, revision: 1 }, attempt)).toBe(false);
    expect(matchesRefreshedDeclaration({ ...saved, notes: "New note" }, attempt)).toBe(false);
    expect(matchesRefreshedDeclaration(saved, { ...attempt, declared: { CASH: 1000 } })).toBe(false);
    expect(matchesRefreshedDeclaration(saved, { ...attempt, tolerancePesewas: 0 })).toBe(false);
    expect(matchesRefreshedDeclaration(undefined, attempt)).toBe(false);
  });
  it("treats interruption as uncertain but preserves definite validation errors", () => {
    expect(unconfirmedDeclarationError(new TypeError("Connection lost"))).toBe(true);
    expect(unconfirmedDeclarationError(new ApiError(503, "unavailable", "Unavailable"))).toBe(true);
    expect(unconfirmedDeclarationError(new ApiError(400, "invalid_tolerance", "Invalid tolerance"))).toBe(false);
  });
});
