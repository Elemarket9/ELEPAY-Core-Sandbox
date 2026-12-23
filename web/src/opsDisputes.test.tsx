import { renderToStaticMarkup } from "react-dom/server";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { Disputes, submitDisputeDecision } from "./Ops";
import { api } from "./api";
import { useApiQuery } from "./useApiQuery";

vi.mock("./api", async (importOriginal) => ({
  ...await importOriginal<typeof import("./api")>(),
  api: vi.fn(),
}));

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderQueue(data: object[] | null, loading = false, error: string | null = null) {
  vi.mocked(useApiQuery).mockReturnValue({ data, loading, error, reload: vi.fn() });
  return renderToStaticMarkup(<Disputes canOpen canResolve />);
}

describe("operations dispute queue", () => {
  it("allows reloading a failed read without implying the queue is empty", () => {
    const html = renderQueue(null, false, "connection lost");
    expect(useApiQuery).toHaveBeenCalledWith("/v1/ops/disputes");
    expect(html).toContain("Dispute queue unavailable: connection lost");
    expect(html).toContain('class="small secondary">Refresh disputes');
    expect(html).not.toContain("No open disputes.");
    expect(html).not.toContain("Merchant won");
  });

  it("does not offer decisions while a replacement read is in flight", () => {
    const html = renderQueue(null, true);
    expect(html).toContain("Loading disputes");
    expect(html).not.toContain("No open disputes.");
    expect(html).not.toContain("Customer won");
  });

  it("shows decisions only for loaded rows and describes the returned count", () => {
    const html = renderQueue([{ id: "case-1", checkout: "chk_demo", line: 0, merchant: "Demo", amount: 250, reason: "Test case" }]);
    expect(html).toContain("1 open dispute shown");
    expect(html).toContain("chk_demo");
    expect(html).toContain("Merchant won");
    expect(html).toContain("Customer won");
    expect(renderQueue([])).toContain("No open disputes.");
  });
});

describe("submitting decisions from the operations dispute queue", () => {
  beforeEach(() => vi.mocked(api).mockReset());
  it("refreshes after a lost response without sending the decision again", async () => {
    const refresh = vi.fn();
    vi.mocked(api).mockRejectedValueOnce(new TypeError("Connection lost"));
    await expect(submitDisputeDecision("case-1", "customer_won", refresh)).rejects.toThrow("Connection lost");
    expect(api).toHaveBeenCalledWith("/v1/ops/disputes/case-1/resolve", {
      body: { outcome: "customer_won", note: "Resolved in console" },
    });
    expect(api).toHaveBeenCalledTimes(1);
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it("keeps an approval proposal distinct from a confirmed resolution", async () => {
    const refresh = vi.fn();
    vi.mocked(api).mockResolvedValueOnce({ code: "pending_approval" }).mockResolvedValueOnce({
      id: "case-1", status: "merchant_won",
    });
    await expect(submitDisputeDecision("case-1", "merchant_won", refresh)).resolves.toContain("Pending dual-control approval");
    await expect(submitDisputeDecision("case-1", "merchant_won", refresh)).resolves.toBe("Dispute resolved");
    expect(refresh).toHaveBeenCalledTimes(2);
  });

  it("checks the reply identifies the selected case and outcome before reporting success", async () => {
    const refresh = vi.fn();
    vi.mocked(api).mockResolvedValueOnce({ id: "case-2", status: "merchant_won" }).mockResolvedValueOnce(null);
    await expect(submitDisputeDecision("case-1", "merchant_won", refresh)).rejects.toThrow("did not confirm");
    await expect(submitDisputeDecision("case-1", "merchant_won", refresh)).rejects.toThrow("did not confirm");
    expect(refresh).toHaveBeenCalledTimes(2);
  });
});
