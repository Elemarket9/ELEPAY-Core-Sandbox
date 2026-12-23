import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { Complaints } from "./Complaints";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

describe("complaint queue", () => {
  const render = () => renderToStaticMarkup(<Complaints canDecide ask={vi.fn()} />);

  it("loads active complaints by default and offers the finished view", () => {
    vi.mocked(useApiQuery).mockReturnValue({ data: [], error: null, loading: false, reload: vi.fn() });
    const html = render();
    expect(useApiQuery).toHaveBeenCalledWith("/v1/ops/complaints?openOnly=true");
    expect(html).toContain('<option value="finished">Finished</option>');
    expect(html).toContain("No complaints waiting.");
  });

  it("does not mistake a read failure for an empty queue", () => {
    vi.mocked(useApiQuery).mockReturnValue({ data: null, error: "offline", loading: false, reload: vi.fn() });
    const html = render();
    expect(html).toContain("Complaint history unavailable: offline");
    expect(html).not.toContain("No complaints waiting.");
  });

  it("shows a reopened case's saved decision as historical", () => {
    vi.mocked(useApiQuery).mockReturnValue({ data: [{ id: "case-fixture", type: "SERVICE_ERROR",
      status: "REOPENED", resolution: "Prior resolution", fromDispute: false, createdAt: "2026-12-18T10:00:00Z" }],
    error: null, loading: false, reload: vi.fn() });
    expect(render()).toContain("Previous decision: Prior resolution");
  });
});
