import { describe, expect, it } from "vitest";
import { ApiError } from "../api";
import { readOrderReceipt } from "./orderReceiptRead";

describe("POS saved receipt lookup", () => {
  it("shows an existing receipt for the current order", async () => {
    const receipt = { orderId: "order-a", receiptNumber: "REC-1" };
    await expect(readOrderReceipt("order-a", async () => receipt)).resolves.toEqual({ state: "found", receipt });
    await expect(readOrderReceipt("order-b", async () => receipt)).resolves.toEqual({ state: "unavailable" });
  });

  it("distinguishes a missing receipt from an unavailable read", async () => {
    await expect(readOrderReceipt("order-a", async () => { throw new ApiError(404, "", "Not found"); }))
      .resolves.toEqual({ state: "missing" });
    await expect(readOrderReceipt("order-a", async () => { throw new ApiError(503, "", "Temporarily unavailable"); }))
      .resolves.toEqual({ state: "unavailable" });
    await expect(readOrderReceipt("order-a", async () => { throw new Error("Network unavailable"); }))
      .resolves.toEqual({ state: "unavailable" });
  });
});
