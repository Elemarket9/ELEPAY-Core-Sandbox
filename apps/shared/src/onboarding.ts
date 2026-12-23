import type { CustodyMode } from "./launch";
import type { SettlementDestination } from "./types";

export interface OnboardingNotice {
  tone: "info" | "warn" | "danger";
  title: string;
  body: string;
}

export function isMerchantActive(status?: string | null): boolean {
  return (status ?? "").trim().toLowerCase() === "active";
}

export function isDestinationReadyForPayout(dest: SettlementDestination, nowMs = Date.now()): boolean {
  const verified = dest.verification === "verified";
  const inCoolingOff = Boolean(dest.coolingOffUntil && Date.parse(dest.coolingOffUntil) > nowMs);
  const oobPending = Boolean(dest.oobVerificationStatus && dest.oobVerificationStatus !== "confirmed");
  return verified && !inCoolingOff && !oobPending;
}

export function hasVerifiedDestination(
  destinations: readonly SettlementDestination[],
  nowMs = Date.now(),
): boolean {
  return destinations.some((d) => isDestinationReadyForPayout(d, nowMs));
}

export function canViewMerchantKyb(role?: string | null): boolean {
  const r = (role ?? "").trim().toLowerCase();
  return r === "owner" || r === "admin";
}

/** Matches MerchantAccess.ROLES permissions FINANCE_VIEW / WITHDRAW / PAYOUT. */
export function canManageFinance(role?: string | null): boolean {
  const r = (role ?? "").trim().toLowerCase();
  return r === "owner" || r === "admin" || r === "finance";
}

/** Matches MerchantAccess.ROLES permission REFUND. */
export function canIssueRefunds(role?: string | null): boolean {
  const r = (role ?? "").trim().toLowerCase();
  return r === "owner" || r === "admin" || r === "finance";
}

/** Matches MerchantAccess.ROLES role `waiter`. */
export function isWaiterRole(role?: string | null): boolean {
  return (role ?? "").trim().toLowerCase() === "waiter";
}

export function kybStatusSummary(kybStatus?: string | null): string | null {
  switch ((kybStatus ?? "").trim().toUpperCase()) {
    case "DRAFT":
      return "Finish your business details and upload required documents in the Merchant Portal on the web, then submit for review.";
    case "SUBMITTED":
      return "Your business verification file has been submitted and is waiting for ELEPAY review.";
    case "CHANGES_REQUESTED":
      return "ELEPAY requested updates to your verification file. Open the Merchant Portal on the web to review the notes and resubmit.";
    case "REJECTED":
      return "Your verification file was not approved. Open the Merchant Portal on the web for details or contact support.";
    case "APPROVED":
      return "Your verification documents are approved. Waiting for account activation.";
    default:
      return null;
  }
}

export function merchantStatusNotice(
  status: string | null | undefined,
  track: "store" | "restaurant",
  kybStatus?: string | null,
): OnboardingNotice | null {
  const norm = (status ?? "").trim().toLowerCase();
  if (!norm || norm === "active") return null;

  const dashboardName = track === "restaurant" ? "Restaurant Manager" : "Merchant Portal";
  const kybDetail = track === "store" ? kybStatusSummary(kybStatus) : null;

  if (norm === "pending_review") {
    return {
      tone: "warn",
      title: track === "restaurant" ? "Application pending review" : "Verification pending",
      body:
        kybDetail ??
        (track === "restaurant"
          ? `Your restaurant application is awaiting approval. You can finish setup (branches, menu, tables, and team) in ${dashboardName} on the web.`
          : `Complete your business verification in the ${dashboardName} on the web to start collecting payments and withdrawing funds.`),
    };
  }
  if (norm === "rejected") {
    return {
      tone: "danger",
      title: "Account not approved",
      body:
        kybDetail ??
        `This account was not approved. Open ${dashboardName} on the web to review any feedback or contact support.`,
    };
  }
  if (norm === "suspended") {
    return {
      tone: "danger",
      title: "Account paused",
      body: `Collections and payouts are paused for this account. Open ${dashboardName} on the web or contact ELEPAY support.`,
    };
  }
  return {
    tone: "info",
    title: "Setup in progress",
    body: `Complete account setup in ${dashboardName} on the web before taking live payments.`,
  };
}

export function merchantTrackBadge(custodyMode: CustodyMode, restaurantPilot?: boolean): string {
  if (custodyMode === "NON_CUSTODIAL") {
    return restaurantPilot ? "RESTAURANT PILOT" : "RESTAURANT";
  }
  return "STORE";
}
