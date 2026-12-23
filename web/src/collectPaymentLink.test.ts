import { describe, expect, it } from "vitest";
import { validatedCollectionLink } from "./Merchant";

describe("merchant payment-link amount", () => {
  const payUrl = "https://pay.example.test/pay/synthetic";
  it("accepts a returned checkout for the submitted subtotal", () => {
    expect(validatedCollectionLink({ payUrl, subtotal: 2500 }, 2500)).toBe(payUrl);
  });
  it("does not share a link for a different subtotal or invalid URL", () => {
    expect(validatedCollectionLink({ payUrl, subtotal: 2500 }, 4000)).toBeNull();
    expect(validatedCollectionLink({ payUrl: "/unconfirmed", subtotal: 4000 }, 4000)).toBeNull();
  });
});
