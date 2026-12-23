import { ApiError, type ElepayClient } from "./api";
import { getMobileConfig } from "./config";

/** Whether ELEPAY may collect and hold this merchant's funds (licensed) or only records its sales. */
export type CustodyMode = "NON_CUSTODIAL" | "CUSTODIAL";

/**
 * The merchant's custody mode. Deployments without the POS module answer 404: those are payments-core
 * deployments, so they are treated as custodial and keep the balance, collect and withdraw screens.
 */
export async function fetchCustodyMode(client: ElepayClient, merchantId: string): Promise<CustodyMode> {
  try {
    const o = await client.call<{ custodyMode: CustodyMode }>(
      `/v1/pos/payment-options?merchantId=${encodeURIComponent(merchantId)}`,
    );
    return o.custodyMode === "CUSTODIAL" ? "CUSTODIAL" : "NON_CUSTODIAL";
  } catch (error) {
    if (error instanceof ApiError && error.status === 404) return "CUSTODIAL";
    throw error;
  }
}

function formatBusinessDate(date: Date): string {
  const timeZone = getMobileConfig().timeZone;
  try {
    return new Intl.DateTimeFormat("en-CA", {
      timeZone,
      year: "numeric",
      month: "2-digit",
      day: "2-digit",
    }).format(date);
  } catch {
    return date.toISOString().slice(0, 10);
  }
}

/** Today's business date in the configured time zone (default Africa/Accra) as YYYY-MM-DD. */
export function accraToday(now: Date = new Date()): string {
  return formatBusinessDate(now);
}

/** Returns the YYYY-MM-DD business date N days before `now` in the configured time zone. */
export function accraDaysAgo(days: number, now: Date = new Date()): string {
  const today = accraToday(now);
  const [y, m, d] = today.split("-").map(Number);
  const shifted = new Date(Date.UTC(y, m - 1, d));
  shifted.setUTCDate(shifted.getUTCDate() - days);
  return shifted.toISOString().slice(0, 10);
}

export const TENDER_LABELS: Record<string, string> = {
  CASH: "Cash",
  EXTERNAL_MOMO: "Own mobile money",
  EXTERNAL_CARD: "Card machine",
  EXTERNAL_POS: "Other terminal",
  BANK_TRANSFER: "Bank transfer",
  MOMO: "ELEPAY mobile money",
  CARD: "ELEPAY Card",
  GHQR: "ELEPAY GhQR",
  WALLET: "ELEPAY Wallet",
};

export function tenderLabel(tenderType: string): string {
  return TENDER_LABELS[tenderType] ?? tenderType;
}

/** Payments the restaurant declares at end of day, in the order the form shows them. */
export const DECLARABLE_TENDERS = ["CASH", "EXTERNAL_MOMO", "EXTERNAL_CARD", "EXTERNAL_POS", "BANK_TRANSFER"] as const;
export type DeclarableTender = (typeof DECLARABLE_TENDERS)[number];

export interface DailyTender { tenderType: string; count: number; amountPesewas: number }

export interface DailyReportSummary {
  businessDate: string;
  sales: { netSalesPesewas: number; totalCollectedPesewas: number; paidOrderCount: number; openOrderCount: number };
  tenderMix: DailyTender[];
}

export interface ReconciliationLine {
  tenderType: string;
  settlementChannel: string;
  recordedPesewas: number;
  recordedCount: number;
  referencedCount: number;
  declaredPesewas: number;
  variancePesewas: number;
  /** What the till records show for this payment type now. */
  recordedNowPesewas: number;
}

export interface Reconciliation {
  id: string;
  branchId: string | null;
  businessDate: string;
  status: "MATCHED" | "VARIANCE";
  recordedTotalPesewas: number;
  declaredTotalPesewas: number;
  varianceTotalPesewas: number;
  tolerancePesewas: number;
  revision: number;
  notes: string | null;
  submittedBy: string;
  lines: ReconciliationLine[];
  recordedNowTotalPesewas: number;
  /** A sale, void, refund or synced offline sale for this day landed after it was signed off. */
  changedSinceSignOff: boolean;
}

export interface ReconciliationPreviewTender {
  tenderType: string;
  settlementChannel: string;
  recordedPesewas: number;
  recordedCount: number;
  referencedCount: number;
}

export interface ReconciliationPreview {
  merchantId: string;
  branchId: string | null;
  businessDate: string;
  tenders: ReconciliationPreviewTender[];
  recordedTotalPesewas: number;
}

export type RecordedTenderMap = Record<string, { amount: number; count: number }>;

export function recordedFromReconciliationPreview(
  preview: Pick<ReconciliationPreview, "tenders">,
): RecordedTenderMap {
  const next: RecordedTenderMap = {};
  for (const t of preview.tenders) {
    next[t.tenderType] = { amount: t.recordedPesewas, count: t.recordedCount };
  }
  return next;
}

export function resolveReconciliationPreviewLoad(
  outcome: { ok: true; preview: Pick<ReconciliationPreview, "tenders"> } | { ok: false },
): RecordedTenderMap | null {
  return outcome.ok ? recordedFromReconciliationPreview(outcome.preview) : null;
}

export function canSaveReconciliation(
  recorded: RecordedTenderMap | null,
  busy: boolean,
  refreshing: boolean,
): boolean {
  return recorded !== null && !busy && !refreshing;
}

export function visibleDeclarableTenders(
  recorded: RecordedTenderMap | null,
  declared: Record<string, string>,
): DeclarableTender[] {
  return DECLARABLE_TENDERS.filter(
    (t) =>
      t === "CASH" ||
      t === "EXTERNAL_MOMO" ||
      (recorded?.[t]?.amount ?? 0) !== 0 ||
      (recorded?.[t]?.count ?? 0) > 0 ||
      (declared[t] ?? "") !== "",
  );
}

export function formatRecordedPreviewMeta(
  recorded: RecordedTenderMap | null,
  tender: DeclarableTender,
  formatAmount: (pesewas: number) => string,
): string {
  if (recorded === null) return "· recorded amount unavailable";
  return `· recorded ${formatAmount(recorded[tender]?.amount ?? 0)} (${recorded[tender]?.count ?? 0})`;
}

export interface TractionSummary {
  from: string;
  to: string;
  summary: {
    recordedGmvPesewas: number;
    paymentCount: number;
    paidOrderCount: number;
    averageOrderValuePesewas: number;
    cashPesewas: number;
    externalPesewas: number;
    referencedSharePercent: number;
  };
  reconciliation: { matchedDays: number; varianceDays: number; matchedSharePercent: number };
  disclosure: string;
}
