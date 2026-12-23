/**
 * Which payment buttons a till shows. The server decides from admin switches in the Ops dashboard
 * (GET /v1/pos/tenders/available); cash is always available.
 */

export type TillTender =
  | "CASH"
  | "MOMO"
  | "GHQR"
  | "CARD"
  | "BANK_TRANSFER"
  | "EXTERNAL_MOMO"
  | "EXTERNAL_CARD"
  | "EXTERNAL_POS";

export interface AvailableTenders {
  momoNetworks?: string[];
  /** Dial to pay: a customer pays the bill from any phone by USSD. */
  ussdBillPayments?: boolean;
  tenders: string[];
  elepayPayments: boolean;
  recordedPayments: boolean;
}

/** Cash only: what a till offers until the server confirms more, or when it cannot be reached. */
export const CASH_ONLY: AvailableTenders = { tenders: ["CASH"], elepayPayments: false, recordedPayments: false };

/** Keeps the given buttons (in their order) that the server allows. Cash is always kept. */
export function allowedTenderModes<T extends string>(modes: readonly T[], available: AvailableTenders | null): T[] {
  const allowed = new Set((available ?? CASH_ONLY).tenders);
  allowed.add("CASH");
  // Tap to pay opens ELEPAY checkout on the customer's phone, so it follows the ELEPAY payments switch.
  if (available?.elepayPayments) allowed.add("TAP");
  // Dial to pay needs both ELEPAY payments and merchant USSD to be switched on.
  if (available?.elepayPayments && available.ussdBillPayments) allowed.add("USSD");
  return modes.filter((m) => allowed.has(m));
}
