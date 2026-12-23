import { describe, expect, it, vi } from "vitest";
import fs from "node:fs";
import path from "node:path";
import {
  ApiError,
  createLatestRequestGuard,
  ElepayClient,
  fetchCustodyMode,
  isShiftForTerminal,
  resolveShopQr,
  type PosShift,
  type PushDeviceListResponse,
} from "../index";

function readAppFile(relPath: string): string {
  return fs.readFileSync(path.resolve(__dirname, "../../..", relPath), "utf8");
}

describe("mobile apps audit regressions", () => {
  it("fetchCustodyMode treats 404 as CUSTODIAL and rethrows non-404 errors", async () => {
    const client = new ElepayClient("https://api.example.com", "tok");
    const callSpy = vi.spyOn(client, "call");

    callSpy.mockRejectedValueOnce(new ApiError(404, "not_found", "Not found"));
    await expect(fetchCustodyMode(client, "m1")).resolves.toBe("CUSTODIAL");

    callSpy.mockResolvedValueOnce({ custodyMode: "NON_CUSTODIAL" });
    await expect(fetchCustodyMode(client, "m1")).resolves.toBe("NON_CUSTODIAL");

    callSpy.mockRejectedValueOnce(new ApiError(503, "unavailable", "Service down"));
    await expect(fetchCustodyMode(client, "m1")).rejects.toMatchObject({ status: 503 });

    callSpy.mockRejectedValueOnce(new TypeError("Network request failed"));
    await expect(fetchCustodyMode(client, "m1")).rejects.toThrow("Network request failed");
  });

  it("PushDeviceListResponse matches backend pushEnabled contract", () => {
    const sample: PushDeviceListResponse = { pushEnabled: true, devices: [] };
    expect(sample.pushEnabled).toBe(true);
    expect(sample.devices).toEqual([]);
  });

  it("guards against late shift responses when switching POS terminals", () => {
    const guard = createLatestRequestGuard();
    const tillARequest = guard.begin();
    const tillBRequest = guard.begin();

    expect(guard.isCurrent(tillARequest)).toBe(false);
    expect(guard.isCurrent(tillBRequest)).toBe(true);

    guard.invalidate();
    expect(guard.isCurrent(tillBRequest)).toBe(false);

    const shiftA: PosShift = {
      id: "s1",
      terminalId: "till-a",
      cashierId: "c1",
      merchantId: "m1",
      openingBalancePesewas: 10000,
      closingBalancePesewas: null,
      cashDiscrepancyPesewas: null,
      status: "OPEN",
    };
    expect(isShiftForTerminal(shiftA, "till-a")).toBe(true);
    expect(isShiftForTerminal(shiftA, "till-b")).toBe(false);
    expect(isShiftForTerminal(shiftA, null)).toBe(false);
    expect(isShiftForTerminal(null, "till-b")).toBe(true);

    const posRegister = readAppFile("restaurant-pos/src/screens/PosRegisterScreen.tsx");
    expect(posRegister).toContain("createLatestRequestGuard");
    expect(posRegister).toContain("isShiftForTerminal");
  });

  it("falls back to hosted checkout URL when shop QR omits EMVCo qrPayload", () => {
    expect(resolveShopQr({ qrPayload: "000201...", payload: "https://pay.example.com/pay/m/123456" })).toEqual({
      value: "000201...",
      mode: "emvco",
    });
    expect(resolveShopQr({ qrPayload: "  ", payload: "https://pay.example.com/pay/m/123456" })).toEqual({
      value: "https://pay.example.com/pay/m/123456",
      mode: "hosted",
    });
    expect(resolveShopQr({ payload: "https://pay.example.com/pay/m/123456" })).toEqual({
      value: "https://pay.example.com/pay/m/123456",
      mode: "hosted",
    });
    expect(resolveShopQr({})).toEqual({ value: null, mode: null });

    const collectScreen = readAppFile("merchant-app/src/screens/CollectScreen.tsx");
    expect(collectScreen).toContain("resolveShopQr");
    expect(collectScreen).toContain("open your checkout page");
  });

  it("keeps production UI free of internal/debug leaks and preserves external tender labels", () => {
    const posRegister = readAppFile("restaurant-pos/src/screens/PosRegisterScreen.tsx");
    expect(posRegister).not.toContain("Will sync via /v1/pos/sync");
    expect(posRegister).not.toContain("Void / New Order");

    const tenderModal = readAppFile("restaurant-pos/src/components/TenderModal.tsx");
    expect(tenderModal).not.toContain("Record Bank Transfer (");
    expect(tenderModal).toContain("Record {EXTERNAL_META[mode].label}");
    expect(tenderModal).toContain("setUssdDial(null)");
    expect(tenderModal).toContain("setTapArmed(false)");
    expect(tenderModal).toContain("canClearPendingTenderAfterCancel");
    expect(tenderModal).toContain("isCurrentTenderModalRequest");
    expect(tenderModal).toContain("const cleared = await cancelPending()");

    const kdsBoard = readAppFile("kitchen-kds/src/screens/KitchenBoardScreen.tsx");
    expect(kdsBoard).not.toContain("Signing problem (${e.code})");
    expect(kdsBoard).toContain("REVOKED");

    const withdraw = readAppFile("merchant-app/src/screens/WithdrawScreen.tsx");
    expect(withdraw).not.toContain("VERIFY OOB");
    expect(withdraw).not.toContain("(${d.oobVerificationStatus})");

    const merchantSignIn = readAppFile("merchant-app/src/screens/SignInScreen.tsx");
    const posSignIn = readAppFile("restaurant-pos/src/screens/SignInScreen.tsx");
    const waiterApp = readAppFile("waiter-app/App.tsx");
    expect(merchantSignIn).not.toContain('(["login", "register", "token"] as Mode[])');
    expect(posSignIn).not.toContain('(["login", "register", "token"] as Mode[])');
    expect(waiterApp).toContain("isDevSignInEnabled(__DEV__)");
  });

  it("blocks clearing pending USSD tenders until cancellation is confirmed and guards stale modal responses", async () => {
    const { canClearPendingTenderAfterCancel, isCurrentTenderModalRequest } = await import("../posHelpers");
    expect(canClearPendingTenderAfterCancel(true, false)).toBe(false);
    expect(canClearPendingTenderAfterCancel(true, true)).toBe(true);
    expect(canClearPendingTenderAfterCancel(false, false)).toBe(true);
    expect(isCurrentTenderModalRequest(2, 2, true)).toBe(true);
    expect(isCurrentTenderModalRequest(3, 2, true)).toBe(false);
    expect(isCurrentTenderModalRequest(2, 2, false)).toBe(false);
  });
});
