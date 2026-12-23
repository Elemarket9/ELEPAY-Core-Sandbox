import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { DeliveryLogsView } from "./Developer";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

function renderLogs(data: object[] | null, error: string | null = null, loading = false) {
  vi.mocked(useApiQuery).mockReturnValue({ data, error, loading, reload: vi.fn() });
  return renderToStaticMarkup(<DeliveryLogsView merchantId="merchant-fixture" />);
}

describe("developer webhook delivery history", () => {
  it("shows loading without reporting that the merchant has no deliveries", () => {
    const html = renderLogs(null, null, true);
    expect(useApiQuery).toHaveBeenCalledWith("/v1/developer/merchants/merchant-fixture/webhooks/deliveries");
    expect(html).toContain("Loading delivery logs");
    expect(html).not.toContain("No delivery logs recorded yet");
    expect(html).not.toContain(">Replay<");
  });

  it("shows an unavailable list with refresh rather than an empty result", () => {
    const html = renderLogs(null, "timed out");
    expect(html).toContain("Delivery logs unavailable: timed out");
    expect(html).toContain('class="small secondary">Refresh Logs');
    expect(html).not.toContain("No delivery logs recorded yet");
  });

  it("offers actions for recorded rows and shows empty only after a successful read", () => {
    const html = renderLogs([{ id: "delivery-log", eventType: "checkout.paid", requestUrl: "https://example.test/webhook",
      status: "DELIVERED", durationMs: 12, responseCode: 204, createdAt: "2026-12-19T10:00:00Z" }]);
    expect(html).toContain("checkout.paid");
    expect(html).toContain(">Inspect<");
    expect(html).toContain(">Replay<");
    expect(renderLogs([])).toContain("No delivery logs recorded yet");
  });
});
