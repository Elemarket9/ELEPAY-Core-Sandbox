import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { KitchenDeviceListStatus } from "./Merchant";

describe("paired kitchen device list", () => {
  const reload = vi.fn();

  it("shows distinct loading and read failure states, with a retry", () => {
    const loading = renderToStaticMarkup(<KitchenDeviceListStatus loading error={null} empty={false} reload={reload} />);
    expect(loading).toContain("Loading paired devices");
    expect(loading).not.toContain("No paired devices");
    const failed = renderToStaticMarkup(<KitchenDeviceListStatus loading={false} error="Connection lost" empty={false} reload={reload} />);
    expect(failed).toContain("Retry devices");
    expect(failed).not.toContain("No paired devices");
  });

  it("shows the empty message only after a successful empty read", () => {
    expect(renderToStaticMarkup(<KitchenDeviceListStatus loading={false} error={null} empty reload={reload} />))
      .toContain("No paired devices yet.");
    expect(renderToStaticMarkup(<KitchenDeviceListStatus loading={false} error={null} empty={false} reload={reload} />))
      .toBe("");
  });
});
