import { afterEach, describe, expect, it } from "vitest";
import {
  accraDaysAgo,
  accraToday,
  canIssueRefunds,
  canManageFinance,
  canViewMerchantKyb,
  computeCartTotals,
  hasVerifiedDestination,
  isDestinationReadyForPayout,
  isMerchantActive,
  isWaiterRole,
  kybStatusSummary,
  MAX_TAX_PERCENT,
  merchantStatusNotice,
  merchantTrackBadge,
  resolveMobileConfig,
  setExpoExtra,
  taxPercentToBps,
  type SettlementDestination,
} from "../index";

afterEach(() => {
  setExpoExtra(null);
});

function makeDest(overrides: Partial<SettlementDestination> = {}): SettlementDestination {
  return {
    id: "d1",
    type: "momo",
    network: "mtn",
    accountNumber: "0241234567",
    accountName: "Ama Mensah",
    verification: "verified",
    oobVerificationStatus: "confirmed",
    coolingOffUntil: null,
    ...overrides,
  };
}

describe("3-track merchant onboarding helpers", () => {
  it("distinguishes active vs inactive merchants and track badges", () => {
    expect(isMerchantActive("active")).toBe(true);
    expect(isMerchantActive("ACTIVE")).toBe(true);
    expect(isMerchantActive("pending_review")).toBe(false);
    expect(isMerchantActive("suspended")).toBe(false);

    expect(merchantTrackBadge("CUSTODIAL", false)).toBe("STORE");
    expect(merchantTrackBadge("NON_CUSTODIAL", false)).toBe("RESTAURANT");
    expect(merchantTrackBadge("NON_CUSTODIAL", true)).toBe("RESTAURANT PILOT");
  });

  it("checks payout destination readiness accurately", () => {
    const now = Date.parse("2026-12-21T12:00:00Z");
    expect(isDestinationReadyForPayout(makeDest(), now)).toBe(true);
    expect(isDestinationReadyForPayout(makeDest({ verification: "pending" }), now)).toBe(false);
    expect(isDestinationReadyForPayout(makeDest({ oobVerificationStatus: "pending" }), now)).toBe(false);
    expect(
      isDestinationReadyForPayout(makeDest({ coolingOffUntil: "2026-12-21T13:00:00Z" }), now),
    ).toBe(false);
    expect(
      isDestinationReadyForPayout(makeDest({ coolingOffUntil: "2026-12-21T11:00:00Z" }), now),
    ).toBe(true);

    expect(hasVerifiedDestination([], now)).toBe(false);
    expect(hasVerifiedDestination([makeDest({ verification: "pending" })], now)).toBe(false);
    expect(hasVerifiedDestination([makeDest()], now)).toBe(true);
  });

  it("restricts KYB fetches to owner/admin and normalizes finance/refund/waiter role allowlists", () => {
    expect(canViewMerchantKyb("owner")).toBe(true);
    expect(canViewMerchantKyb("admin")).toBe(true);
    expect(canViewMerchantKyb("cashier")).toBe(false);
    expect(canViewMerchantKyb("finance")).toBe(false);

    expect(canManageFinance("OWNER")).toBe(true);
    expect(canManageFinance("admin")).toBe(true);
    expect(canManageFinance("Finance")).toBe(true);
    expect(canManageFinance("cashier")).toBe(false);
    expect(canManageFinance("waiter")).toBe(false);

    expect(canIssueRefunds("owner")).toBe(true);
    expect(canIssueRefunds("finance")).toBe(true);
    expect(canIssueRefunds("cashier")).toBe(false);
    expect(canIssueRefunds("waiter")).toBe(false);

    expect(isWaiterRole("waiter")).toBe(true);
    expect(isWaiterRole(" Waiter ")).toBe(true);
    expect(isWaiterRole("cashier")).toBe(false);

    expect(merchantStatusNotice("active", "store")).toBeNull();
    expect(merchantStatusNotice("active", "restaurant")).toBeNull();

    const storeDraft = merchantStatusNotice("pending_review", "store", "DRAFT");
    expect(storeDraft?.tone).toBe("warn");
    expect(storeDraft?.body).toContain("Merchant Portal");
    expect(kybStatusSummary("CHANGES_REQUESTED")).toContain("updates");

    const restaurantPending = merchantStatusNotice("pending_review", "restaurant");
    expect(restaurantPending?.title).toBe("Application pending review");
    expect(restaurantPending?.body).toContain("Restaurant Manager");

    const suspended = merchantStatusNotice("suspended", "store");
    expect(suspended?.tone).toBe("danger");
  });

  it("honors configured timeZone in accraToday/accraDaysAgo and aligns 50% tax cap", () => {
    // 2026-12-21T23:30:00Z is already 2026-12-22 in Africa/Lagos (UTC+1) and still 2026-12-21 in Africa/Accra (UTC+0).
    const lateUtc = new Date("2026-12-21T23:30:00Z");
    setExpoExtra({ timeZone: "Africa/Accra" });
    expect(accraToday(lateUtc)).toBe("2026-12-21");
    expect(accraDaysAgo(1, lateUtc)).toBe("2026-12-20");

    setExpoExtra({ timeZone: "Africa/Lagos" });
    expect(accraToday(lateUtc)).toBe("2026-12-22");
    expect(accraDaysAgo(1, lateUtc)).toBe("2026-12-21");

    // Invalid timezone safely falls back to UTC.
    setExpoExtra({ timeZone: "Invalid/Zone_Name" });
    expect(accraToday(lateUtc)).toBe("2026-12-21");

    expect(MAX_TAX_PERCENT).toBe(50);
    expect(taxPercentToBps(50)).toBe(5000);
    expect(taxPercentToBps(51)).toBeNull();
    const cart = [{ variantId: "v1", label: "Item", unitPricePesewas: 1000, qty: 1 }];
    expect(computeCartTotals(cart, 0, 50).tax).toBe(500);
    expect(computeCartTotals(cart, 0, 51).tax).toBe(0);
    expect(resolveMobileConfig({ EXPO_PUBLIC_ELEPAY_DEFAULT_TAX_PERCENT: "60" }, {}).defaultTaxPercent).toBe("0");
  });
});
