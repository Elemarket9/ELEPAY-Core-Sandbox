import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { ApiError } from "./api";
import { ReceiptReadError, receiptReadProblem } from "./SharedReceipt";

describe("shared receipt read recovery", () => {
  it.each([new TypeError("Failed to fetch"), new ApiError(503, "unavailable", "Temporary issue")])(
    "shows a retry after a temporary read failure: %s", (error) => {
      const html = renderToStaticMarkup(<ReceiptReadError problem={receiptReadProblem(error)} onRetry={() => {}} />);
      expect(html).toContain('role="alert"');
      expect(html).toContain("Try again");
    },
  );

  it("sends customers back to the shop for an unavailable link", () => {
    const error = new ApiError(404, "not_found", "Receipt not found");
    const html = renderToStaticMarkup(<ReceiptReadError problem={receiptReadProblem(error)} onRetry={() => {}} />);
    expect(html).toContain("Ask the shop for the correct receipt link.");
    expect(html).not.toContain("Try again");
  });
});
