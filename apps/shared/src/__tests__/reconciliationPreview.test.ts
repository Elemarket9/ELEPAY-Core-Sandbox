import { describe, expect, it } from "vitest";
import {
  canSaveReconciliation,
  formatRecordedPreviewMeta,
  recordedFromReconciliationPreview,
  resolveReconciliationPreviewLoad,
  visibleDeclarableTenders,
} from "../launch";

describe("reconciliation preview mapping", () => {
  it("preserves refund-adjusted negative and zero net amounts and counts", () => {
    const mapped = recordedFromReconciliationPreview({
      tenders: [
        { tenderType: "CASH", settlementChannel: "CASH", recordedPesewas: 2000, recordedCount: 1, referencedCount: 0 },
        { tenderType: "EXTERNAL_CARD", settlementChannel: "EXTERNAL", recordedPesewas: -500, recordedCount: 0, referencedCount: 0 },
        { tenderType: "EXTERNAL_MOMO", settlementChannel: "EXTERNAL", recordedPesewas: 0, recordedCount: 2, referencedCount: 1 },
      ],
    });
    expect(mapped).toEqual({
      CASH: { amount: 2000, count: 1 },
      EXTERNAL_CARD: { amount: -500, count: 0 },
      EXTERNAL_MOMO: { amount: 0, count: 2 },
    });
  });

  it("maps successful preview loads and clears stale state to null on failure", () => {
    const loaded = resolveReconciliationPreviewLoad({
      ok: true,
      preview: {
        tenders: [
          { tenderType: "CASH", settlementChannel: "CASH", recordedPesewas: -250, recordedCount: 1, referencedCount: 0 },
        ],
      },
    });
    expect(loaded).toEqual({ CASH: { amount: -250, count: 1 } });
    expect(resolveReconciliationPreviewLoad({ ok: false })).toBeNull();
  });

  it("blocks saving when preview is null, busy, or refreshing, and allows a loaded zero-sales day", () => {
    expect(canSaveReconciliation(null, false, false)).toBe(false);
    expect(canSaveReconciliation({ CASH: { amount: 100, count: 1 } }, true, false)).toBe(false);
    expect(canSaveReconciliation({ CASH: { amount: 100, count: 1 } }, false, true)).toBe(false);
    expect(canSaveReconciliation({}, false, false)).toBe(true);
    expect(canSaveReconciliation({ CASH: { amount: 0, count: 0 } }, false, false)).toBe(true);
  });

  it("shows recorded amount unavailable instead of zero when preview is null", () => {
    const formatAmount = (pesewas: number) => `GH₵${(pesewas / 100).toFixed(2)}`;
    expect(formatRecordedPreviewMeta(null, "CASH", formatAmount)).toBe("· recorded amount unavailable");
    expect(formatRecordedPreviewMeta({}, "CASH", formatAmount)).toBe("· recorded GH₵0.00 (0)");
    expect(formatRecordedPreviewMeta({ EXTERNAL_MOMO: { amount: 1250, count: 3 } }, "EXTERNAL_MOMO", formatAmount)).toBe(
      "· recorded GH₵12.50 (3)",
    );
  });

  it("shows default tenders when unavailable and includes recorded or declared extras", () => {
    expect(visibleDeclarableTenders(null, {})).toEqual(["CASH", "EXTERNAL_MOMO"]);
    expect(
      visibleDeclarableTenders(
        {
          EXTERNAL_CARD: { amount: -500, count: 0 },
          EXTERNAL_POS: { amount: 0, count: 1 },
        },
        { BANK_TRANSFER: "100.00" },
      ),
    ).toEqual(["CASH", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS", "BANK_TRANSFER"]);
  });
});
