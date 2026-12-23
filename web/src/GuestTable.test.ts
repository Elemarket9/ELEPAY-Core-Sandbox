import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { confirmedGuestRequest, guestOrderWasRejected } from "./GuestTable";

describe("guest order acknowledgement", () => {
  it("recognizes a rejection on the first attempt but does not clear a previously unconfirmed order", () => {
    const unavailable = new ApiError(404, "not_found", "Menu item is no longer available");
    expect(guestOrderWasRejected(unavailable, false)).toBe(true);
    expect(guestOrderWasRejected(unavailable, true)).toBe(false);
  });

  it("treats a timeout or connection loss as unknown, not as a rejection", () => {
    expect(guestOrderWasRejected(new TypeError("Connection dropped"), false)).toBe(false);
    expect(guestOrderWasRejected(new ApiError(408, "request_timeout", "Timed out"), false)).toBe(false);
  });

  it("requires a known status and reference to clear the local retry", () => {
    expect(confirmedGuestRequest({ id: "case-1", status: "ACCEPTED" })).toBe(true);
    expect(confirmedGuestRequest({ id: "", status: "PENDING" })).toBe(false);
    expect(confirmedGuestRequest(null)).toBe(false);
  });
});
