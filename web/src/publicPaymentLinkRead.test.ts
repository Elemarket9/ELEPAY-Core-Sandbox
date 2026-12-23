import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { paymentLinkReadError } from "./Checkout";

describe("public payment link metadata", () => {
  it("allows a fresh read after a connection or temporary server failure", () => {
    expect(paymentLinkReadError(new TypeError("Connection lost")).retryable).toBe(true);
    expect(paymentLinkReadError(new ApiError(503, "unavailable", "")).retryable).toBe(true);
  });
  it("directs a customer with a missing or inactive link to the merchant", () => {
    expect(paymentLinkReadError(new ApiError(404, "not_found", ""))).toEqual({
      text: "This payment link is unavailable. Ask the merchant for a new link.",
      retryable: false,
    });
  });
});
