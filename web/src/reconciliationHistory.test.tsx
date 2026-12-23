import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { Reconciliation } from "./ReconciliationHistory";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

describe("reconciliation history", () => {
  it("shows stored statement counts even when FX history is unavailable", () => {
    vi.mocked(useApiQuery).mockImplementation((path) => path?.endsWith("/statements")
      ? { data: [{ id: "upload-1", rail: "fixture-rail", filename: "fixture.csv", uploaded_at: "2026-12-19T10:00:00Z",
        total_lines: 11, matched_lines: 7, proposed_lines: 3, unmatched_lines: 1 }], error: null, loading: false, reload: vi.fn() }
      : { data: null, error: "timeout", loading: false, reload: vi.fn() });
    const html = renderToStaticMarkup(<Reconciliation />);
    expect(vi.mocked(useApiQuery).mock.calls.map(([path]) => path)).toEqual([
      "/v1/ops/reconciliation/statements", "/v1/ops/reconciliation/runs",
    ]);
    expect(html).toContain("fixture.csv");
    expect(html).toContain('<td class="num">11</td><td class="num">7</td><td class="num">3</td><td class="num">1</td>');
    expect(html).toContain("FX run history unavailable: timeout");
    expect(html).not.toContain("No FX reconciliation runs found");
  });

  it("does not confuse loading rail data with a successful empty FX result", () => {
    vi.mocked(useApiQuery).mockImplementation((path) => path?.endsWith("/statements")
      ? { data: null, error: null, loading: true, reload: vi.fn() }
      : { data: [], error: null, loading: false, reload: vi.fn() });
    const html = renderToStaticMarkup(<Reconciliation />);
    expect(html).toContain("Loading rail statements");
    expect(html).not.toContain("No rail statements imported yet");
    expect(html).toContain("No FX reconciliation runs found");
  });
});
