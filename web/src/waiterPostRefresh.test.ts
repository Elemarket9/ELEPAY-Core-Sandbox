import { describe, expect, it, vi } from "vitest";
import { confirmWaiterSend } from "./WaiterWorkspace";

describe("confirmed waiter order and list refresh", () => {
  it("confirms the sent order before an ordinary refresh", async () => {
    const announce = vi.fn();
    const refresh = vi.fn(async () => {
      expect(announce).toHaveBeenCalledWith("Sent to kitchen: P-12");
    });
    await confirmWaiterSend("P-12", refresh, announce);
    expect(announce).toHaveBeenCalledTimes(1);
    expect(refresh).toHaveBeenCalledTimes(1);
  });

  it("keeps the order confirmation and tells the waiter not to send it again when the read fails", async () => {
    const announce = vi.fn();
    const refresh = vi.fn(async () => { throw new TypeError("Connection lost"); });
    await confirmWaiterSend("P-12", refresh, announce);
    expect(announce).toHaveBeenLastCalledWith(
      "Sent to kitchen: P-12. The list could not refresh yet; don’t send the order again.",
    );
    expect(refresh).toHaveBeenCalledTimes(1);
  });
});
