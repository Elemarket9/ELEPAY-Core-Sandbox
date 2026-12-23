import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import {
  activityAmount,
  activityCounterparty,
  buildWalletStatementCsv,
  ExportStatements,
  formatTransactionSummary,
  walletActivityAvailable,
  walletBalanceDisplay,
} from "./Wallet";

vi.mock("./config", async (original) => {
  const actual = await original<typeof import("./config")>();
  return { ...actual, config: { ...actual.config, defaultCurrency: "USD", defaultCurrencySymbol: "US$", walletOperationsLimit: 2 } };
});

const account = { code: "test-wallet", bucket: "available", balance: 1234, currency: "GHS" };
const transactions = [
  { reference: "test-1", kind: "topup", amount: 100, status: "completed", counterparty: null, createdAt: "2026-11-01T00:00:00Z" },
  { reference: "test-2", kind: "topup", amount: 100, status: "completed", counterparty: null, createdAt: "2026-11-02T00:00:00Z" },
];

describe("wallet history and balance accuracy", () => {
  it("shows outgoing payments and transfers as debits, without flipping incoming amounts", () => {
    expect(activityAmount({ kind: "payment", amount: 500 })).toBe(-500);
    expect(activityAmount({ kind: "transfer_out", amount: -500 })).toBe(-500);
    expect(activityAmount({ kind: "transfer_in", amount: 500 })).toBe(500);
    expect(activityCounterparty({ kind: "transfer_in", counterparty: null })).toBe("Counterparty not recorded");
    expect(activityCounterparty({ kind: "transfer_out", counterparty: "Test merchant" })).toBe("Test merchant");
  });
  it("formats the balance using the account currency rather than the UI default", () => {
    expect(walletBalanceDisplay([account], "available", false, false)).toBe("GH₵12.34");
  });
  it("does not present a stale balance after wallet loading fails", () => {
    expect(walletBalanceDisplay([account], "available", false, true)).toBe("Unavailable");
  });
  it("does not enable exports for failed or disabled wallet reads", () => {
    expect(walletActivityAvailable(false, null, "wallet unavailable", false)).toBe(false);
    expect(walletActivityAvailable(false, null, null, true)).toBe(false);
    expect(walletActivityAvailable(false, "history unavailable", null, false)).toBe(false);
    expect(walletActivityAvailable(false, null, null, false)).toBe(true);
  });
  it("states the actual loaded record count and does not claim the export is bank-grade", () => {
    const html = renderToStaticMarkup(<ExportStatements operations={transactions} currency="GHS" />);
    expect(html).toContain("2 loaded operations");
    expect(html).toContain("Older history may be omitted");
    expect(html).not.toContain("bank-grade");
  });
  it("exports CSV rows matching UI debit signs, account currency, counterparty, and status labels", () => {
    const ops = [
      { reference: "pay-1", kind: "payment", amount: 2500, status: "completed", counterparty: "Cafe", createdAt: "2026-11-01T00:00:00Z" },
      { reference: "out-1", kind: "transfer_out", amount: 1500, status: "completed", counterparty: null, createdAt: "2026-11-02T00:00:00Z" },
      { reference: "wd-1", kind: "withdrawal", amount: 3000, status: "completed", counterparty: "Bank", createdAt: "2026-11-03T00:00:00Z" },
      { reference: "man-1", kind: "mandate_charge", amount: 500, status: "completed", counterparty: "Sub", createdAt: "2026-11-04T00:00:00Z" },
      { reference: "in-1", kind: "transfer_in", amount: 4000, status: "completed", counterparty: null, createdAt: "2026-11-05T00:00:00Z" },
      { reference: "top-1", kind: "topup", amount: 1000, status: "returned", counterparty: null, createdAt: "2026-11-06T00:00:00Z" },
    ];
    const lines = buildWalletStatementCsv(ops, "all", "GHS").split("\n");
    expect(lines[0]).toBe("Reference,Type,Counterparty,Amount (Minor),Amount (GHS),Status,CreatedAt");
    expect(lines[1]).toBe(`"pay-1","payment","Cafe","'-2500","'-25.00","completed","2026-11-01T00:00:00Z"`);
    expect(lines[2]).toBe(`"out-1","transfer_out","Counterparty not recorded","'-1500","'-15.00","completed","2026-11-02T00:00:00Z"`);
    expect(lines[3]).toBe(`"wd-1","withdrawal","Bank","'-3000","'-30.00","completed","2026-11-03T00:00:00Z"`);
    expect(lines[4]).toBe(`"man-1","mandate_charge","Sub","'-500","'-5.00","completed","2026-11-04T00:00:00Z"`);
    expect(lines[5]).toBe(`"in-1","transfer_in","Counterparty not recorded","4000","40.00","completed","2026-11-05T00:00:00Z"`);
    expect(lines[6]).toBe(`"top-1","topup","—","1000","10.00","returned to sender","2026-11-06T00:00:00Z"`);
  });
  it("formats text transaction summaries with wallet currency, debit sign, and status label", () => {
    const outSummary = formatTransactionSummary(
      { reference: "pay-1", kind: "payment", amount: 2500, status: "completed", counterparty: "Cafe", createdAt: "2026-11-01T00:00:00Z" },
      "GHS",
    );
    expect(outSummary).toContain("Amount: -GH₵25.00");
    expect(outSummary).not.toContain("US$");
    expect(outSummary).toContain("Status: COMPLETED");

    const returnedTopup = formatTransactionSummary(
      { reference: "top-1", kind: "topup", amount: 1000, status: "returned", counterparty: null, createdAt: "2026-11-06T00:00:00Z" },
      "GHS",
    );
    expect(returnedTopup).toContain("Amount: GH₵10.00");
    expect(returnedTopup).toContain("Status: RETURNED TO SENDER");
  });
});
