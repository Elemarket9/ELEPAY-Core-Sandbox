import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import {
  canManageUssdBinding,
  canViewUssdBinding,
  formatCoolingOffTimestamp,
  formatUssdMsisdn,
  isSameUssdPhone,
  maskUssdMsisdn,
  normalizeUssdBindingPhone,
  resolveUssdBindingLoad,
  UssdBindingCard,
  ussdBindingStatus,
} from "./UssdBindingCard";
import { Payouts } from "./Merchant";
import { useApiQuery } from "./useApiQuery";

vi.mock("./useApiQuery", () => ({ useApiQuery: vi.fn() }));

describe("USSD binding role permissions", () => {
  it("allows owner, admin, and finance to view the bound USSD SIM", () => {
    expect(canViewUssdBinding("owner")).toBe(true);
    expect(canViewUssdBinding("admin")).toBe(true);
    expect(canViewUssdBinding("finance")).toBe(true);
    expect(canViewUssdBinding(" OWNER ")).toBe(true);
  });

  it("hides the bound USSD SIM from cashiers, waiters, api keys, and missing roles", () => {
    expect(canViewUssdBinding("cashier")).toBe(false);
    expect(canViewUssdBinding("waiter")).toBe(false);
    expect(canViewUssdBinding("api_key")).toBe(false);
    expect(canViewUssdBinding("")).toBe(false);
    expect(canViewUssdBinding(null)).toBe(false);
    expect(canViewUssdBinding(undefined)).toBe(false);
  });

  it("allows only the owner role to update the bound USSD SIM", () => {
    expect(canManageUssdBinding("owner")).toBe(true);
    expect(canManageUssdBinding("Owner")).toBe(true);
    expect(canManageUssdBinding("admin")).toBe(false);
    expect(canManageUssdBinding("finance")).toBe(false);
    expect(canManageUssdBinding("cashier")).toBe(false);
    expect(canManageUssdBinding(null)).toBe(false);
  });
});

describe("USSD MSISDN helpers", () => {
  it("normalizes Ghana local and international numbers matching backend References.msisdn", () => {
    expect(normalizeUssdBindingPhone("0241234567")).toBe("233241234567");
    expect(normalizeUssdBindingPhone("+233 24 123 4567")).toBe("233241234567");
    expect(normalizeUssdBindingPhone("233551112233")).toBe("233551112233");
    expect(normalizeUssdBindingPhone("0001234567")).toBeNull();
    expect(normalizeUssdBindingPhone("233012345678")).toBeNull();
    expect(normalizeUssdBindingPhone("12345")).toBeNull();
  });

  it("formats and masks MSISDNs cleanly", () => {
    expect(formatUssdMsisdn("233241234567")).toBe("+233 24 123 4567");
    expect(formatUssdMsisdn("0241234567")).toBe("+233 24 123 4567");
    expect(formatUssdMsisdn("")).toBe("Not configured");
    expect(formatUssdMsisdn(null)).toBe("Not configured");
    expect(maskUssdMsisdn("233241234567")).toBe("024***4567");
    expect(maskUssdMsisdn("")).toBe("—");
  });

  it("detects when a candidate phone matches the current bound SIM", () => {
    expect(isSameUssdPhone("233241234567", "024 123 4567")).toBe(true);
    expect(isSameUssdPhone("233241234567", "+233241234567")).toBe(true);
    expect(isSameUssdPhone("233241234567", "0551234567")).toBe(false);
    expect(isSameUssdPhone("233241234567", "invalid")).toBe(false);
  });
});

describe("USSD binding cooling-off status", () => {
  const now = Date.parse("2026-12-22T12:00:00Z");

  it("reports Active — SIM locked when active and no future cooling-off", () => {
    expect(ussdBindingStatus({ active: true, coolingOffUntil: null }, now)).toEqual({
      tone: "ok",
      label: "Active — SIM locked",
      isCoolingOff: false,
      unlocksAtLabel: null,
    });

    expect(ussdBindingStatus({ active: true, coolingOffUntil: "2026-12-22T11:59:59Z" }, now)).toEqual({
      tone: "ok",
      label: "Active — SIM locked",
      isCoolingOff: false,
      unlocksAtLabel: null,
    });
  });

  it("reports cooling-off with formatted unlock timestamp using dynamic coolingOffHours", () => {
    const futureIso = "2026-12-23T12:00:00Z";
    const status24 = ussdBindingStatus({ active: false, coolingOffUntil: futureIso, coolingOffHours: 24 }, now);
    expect(status24.tone).toBe("warn");
    expect(status24.isCoolingOff).toBe(true);
    expect(status24.unlocksAtLabel).toBe(formatCoolingOffTimestamp(futureIso));
    expect(status24.label).toContain("24h cooling-off until ");

    const status48 = ussdBindingStatus({ active: false, coolingOffUntil: futureIso, coolingOffHours: 48 }, now);
    expect(status48.label).toContain("48h cooling-off until ");

    const statusGeneric = ussdBindingStatus({ active: false, coolingOffUntil: futureIso }, now);
    expect(statusGeneric.label).toContain("Cooling-off until ");
  });

  it("falls back safely when coolingOffUntil is unparseable or active is false without timestamp", () => {
    expect(ussdBindingStatus({ active: false, coolingOffUntil: "not-a-date", coolingOffHours: 48 }, now)).toEqual({
      tone: "warn",
      label: "48h cooling-off active",
      isCoolingOff: true,
      unlocksAtLabel: null,
    });

    expect(ussdBindingStatus({ active: false, coolingOffUntil: null }, now)).toEqual({
      tone: "warn",
      label: "Cooling-off active",
      isCoolingOff: true,
      unlocksAtLabel: null,
    });
  });
});

describe("UssdBindingCard rendering", () => {
  it("renders nothing for unauthorized roles", () => {
    expect(renderToStaticMarkup(<UssdBindingCard merchantId="m-1" role="cashier" />)).toBe("");
    expect(renderToStaticMarkup(<UssdBindingCard merchantId="m-1" role="waiter" />)).toBe("");
  });

  it("renders the single-SIM card shell and 4. My Business explanation for owner, admin, and finance", () => {
    for (const role of ["owner", "admin", "finance"]) {
      const html = renderToStaticMarkup(<UssdBindingCard merchantId="m-1" role={role} />);
      expect(html).toContain("Bound USSD Withdrawal SIM");
      expect(html).toContain("4. My Business");
      expect(html).toContain("Loading bound USSD SIM");
    }
  });

  it("only mounts inside Payouts for owner, admin, and finance roles", () => {
    vi.mocked(useApiQuery).mockReturnValue({ data: [], error: null, loading: false, reload: vi.fn() });
    expect(renderToStaticMarkup(<Payouts id="m-1" role="owner" isOwner canManage />)).toContain("Bound USSD Withdrawal SIM");
    expect(renderToStaticMarkup(<Payouts id="m-1" role="finance" />)).toContain("Bound USSD Withdrawal SIM");
    expect(renderToStaticMarkup(<Payouts id="m-1" role="cashier" />)).not.toContain("Bound USSD Withdrawal SIM");
    expect(renderToStaticMarkup(<Payouts id="m-1" />)).not.toContain("Bound USSD Withdrawal SIM");
  });
});

describe("resolveUssdBindingLoad", () => {
  it("returns loaded binding on success and clears stale state to null on failure", () => {
    const view = {
      merchantId: "m-1",
      ussdWithdrawalPhone: "233241234567",
      coolingOffUntil: null,
      active: true,
      coolingOffHours: 24,
    };
    expect(resolveUssdBindingLoad({ ok: true, data: view })).toEqual(view);
    expect(resolveUssdBindingLoad({ ok: false })).toBeNull();
  });

  it("blocks stale SIM-binding save responses after switching stores or unmounting", async () => {
    const { isCurrentUssdBindingSave } = await import("./UssdBindingCard");
    expect(isCurrentUssdBindingSave("store-a", "store-a", true)).toBe(true);
    expect(isCurrentUssdBindingSave("store-b", "store-a", true)).toBe(false);
    expect(isCurrentUssdBindingSave("store-a", "store-a", false)).toBe(false);
  });
});
