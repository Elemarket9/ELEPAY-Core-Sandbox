import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { Transactions } from "./Merchant";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));
const reload = vi.fn();

describe("merchant transaction history", () => {
  it("does not claim there are no transactions while loading or if the fetch failed", () => {
    vi.mocked(useApiQuery).mockReturnValueOnce({ data: null, loading: true, error: null, reload })
      .mockReturnValueOnce({ data: null, loading: false, error: "Connection lost", reload });
    const pending = renderToStaticMarkup(<Transactions id="merchant-a" />);
    expect(pending).toContain("Loading transactions");
    expect(pending).not.toContain("No transactions found");
    const failed = renderToStaticMarkup(<Transactions id="merchant-a" />);
    expect(failed).toContain("Retry transactions");
    expect(failed).not.toContain("No transactions found");
    expect(vi.mocked(useApiQuery)).toHaveBeenCalledWith("/v1/merchants/merchant-a/transactions");
  });

  it("shows the correct empty state for an empty successful response", () => {
    vi.mocked(useApiQuery).mockReturnValue({ data: [], loading: false, error: null, reload });
    expect(renderToStaticMarkup(<Transactions id="merchant-a" />)).toContain("No transactions found");
  });
});
