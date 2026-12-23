import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { confirmedConversion, definiteConversionError, quoteConversionNotice } from "./quoteConversion";

const attempt = { merchantId: "merchant-a", quoteId: "quote-a" };
const invoice = { id: "invoice-a", invoiceNumber: "INV-001" };

describe("quote conversion recovery", () => {
  it("recognizes a complete confirmation only for the selected merchant", () => {
    expect(confirmedConversion({ ...invoice, merchantId: "merchant-a" }, "merchant-a")).toBe("INV-001");
    expect(confirmedConversion({ ...invoice, merchantId: "merchant-b" }, "merchant-a")).toBeUndefined();
    expect(confirmedConversion({ merchantId: "merchant-a", invoiceNumber: "INV-001" }, "merchant-a")).toBeUndefined();
    expect(quoteConversionNotice({ ...attempt, invoiceNumber: invoice.invoiceNumber }, "merchant-b", [], [], false)).toBeUndefined();
  });

  it("recognizes the linked invoice from refreshed lists after a dropped response", () => {
    expect(quoteConversionNotice(attempt, "merchant-a", [], [], true)?.text).toContain("Checking");
    expect(quoteConversionNotice(attempt, "merchant-a", [{ id: "quote-a", convertedInvoiceId: "invoice-a" }], [invoice], false)?.text)
      .toBe("Invoice INV-001 is ready.");
  });

  it("never claims success from an unrelated invoice or unavailable lists", () => {
    expect(quoteConversionNotice(attempt, "merchant-a", [{ id: "quote-b", convertedInvoiceId: "invoice-a" }], [invoice], false)?.kind)
      .toBe("error");
    expect(quoteConversionNotice(attempt, "merchant-a", [], [], false)?.kind).toBe("error");
  });

  it("treats already-converted and connection errors as uncertain but retains an explicit rejection", () => {
    expect(definiteConversionError(new ApiError(409, "quote_already_converted", "Already converted"))).toBeUndefined();
    expect(definiteConversionError(new Error("Connection reset"))).toBeUndefined();
    expect(definiteConversionError(new ApiError(409, "quote_expired", "Expired quote"))).toBe("Expired quote");
  });
});
