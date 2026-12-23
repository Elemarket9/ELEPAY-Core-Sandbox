import { describe, expect, it } from "vitest";
import {
  formatRoleLabel,
  hasRequiredRole,
  isNavItemActive,
  isOpsRoutePath,
  isPublicShellRoute,
  isSafeRelativePath,
  normalizePathname,
  OPS_ROLES,
  resolveLoginContext,
  resolveLoginNextPath,
  resolveReceiptOrPaymentPath,
  resolveShellMeta,
  type CallerProfile,
} from "./shellNav";

const customer: CallerProfile = {
  subject: "ama@example.com",
  fullName: "Ama Mensah",
  roles: ["user"],
  primaryRole: "user",
  isOps: false,
  isOpsAdmin: false,
};

const opsAdmin: CallerProfile = {
  subject: "ops@elepay.example",
  fullName: "Kwame Boateng",
  roles: ["ops_admin", "main_admin"],
  primaryRole: "ops_admin",
  isOps: true,
  isOpsAdmin: true,
};

describe("public header and workspace shell separation", () => {
  it("shows only public entry points to unauthenticated visitors on / and /help", () => {
    for (const path of ["/", "/help", "/help/", "/login"]) {
      const shell = resolveShellMeta(path, null, false);
      expect(shell.variant).toBe("public");
      expect(shell.badge).toBe("");
      expect(shell.navItems.map((i) => i.href)).toEqual(["/#pay", "/help", "/login"]);
      expect(shell.navItems.some((i) => i.href.startsWith("/ops"))).toBe(false);
      expect(shell.navItems.some((i) => i.href.startsWith("/kitchen"))).toBe(false);
    }
  });

  it("hides Operations from signed-in non-ops accounts across every shell", () => {
    for (const path of ["/", "/app", "/merchant", "/developer", "/help"]) {
      const shell = resolveShellMeta(path, customer, false);
      expect(shell.navItems.some((i) => i.href === "/ops")).toBe(false);
      expect(shell.navItems.some((i) => i.href === "/kitchen")).toBe(false);
    }
  });

  it("shows Operations only when sessionProfile.isOps is true", () => {
    for (const path of ["/", "/app", "/merchant", "/developer"]) {
      const shell = resolveShellMeta(path, opsAdmin, false);
      expect(shell.navItems.some((i) => i.href === "/ops")).toBe(true);
    }
  });

  it("assigns distinct variants and context badges per workspace", () => {
    expect(resolveShellMeta("/", null, false)).toMatchObject({ variant: "public", badge: "" });
    expect(resolveShellMeta("/app", customer, false)).toMatchObject({ variant: "wallet", badge: "Wallet" });
    expect(resolveShellMeta("/merchant", customer, false)).toMatchObject({ variant: "merchant", badge: "Merchant" });
    expect(resolveShellMeta("/merchant", customer, true)).toMatchObject({
      variant: "merchant",
      badge: "Marketplace Finance",
      navItems: [
        { href: "/merchant", label: "Marketplace Finance", activePrefix: "/merchant" },
        { href: "/help", label: "Help", activePrefix: "/help" },
      ],
    });
    expect(resolveShellMeta("/merchant/waiter", customer, false)).toMatchObject({ variant: "merchant", badge: "Waiter" });
    expect(resolveShellMeta("/developer", customer, false)).toMatchObject({ variant: "developer", badge: "Developer" });
    expect(resolveShellMeta("/ops", opsAdmin, false)).toMatchObject({ variant: "ops", badge: "Operations", showIdentityRole: true });
    expect(resolveShellMeta("/ops/restaurant-pilot", opsAdmin, false)).toMatchObject({ variant: "ops", badge: "Pilot Ops" });
  });

  it("matches exact and prefix nav active states cleanly", () => {
    const payItem = { href: "/#pay", label: "Pay", activePrefix: "/", exact: true };
    const merchantItem = { href: "/merchant", label: "Merchant", activePrefix: "/merchant" };
    expect(isNavItemActive("/", payItem)).toBe(true);
    expect(isNavItemActive("/help", payItem)).toBe(false);
    expect(isNavItemActive("/merchant/orders", merchantItem)).toBe(true);
    expect(isNavItemActive("/merchants", merchantItem)).toBe(false);
  });

  it("normalizes trailing slashes and identifies public shell routes", () => {
    expect(normalizePathname("/")).toBe("/");
    expect(normalizePathname("/help///")).toBe("/help");
    expect(isPublicShellRoute("/")).toBe(true);
    expect(isPublicShellRoute("/help/")).toBe(true);
    expect(isPublicShellRoute("/login")).toBe(true);
    expect(isPublicShellRoute("/ops")).toBe(false);
    expect(isPublicShellRoute("/merchant")).toBe(false);
  });
});

describe("fail-closed role verification and labels", () => {
  it("denies access when profile is missing (never fails open)", () => {
    expect(hasRequiredRole(["ops"], null)).toBe(false);
    expect(hasRequiredRole(["ops_admin"], null)).toBe(false);
    expect(hasRequiredRole([], null)).toBe(true);
  });

  it("recognizes every backend StaffRole including main_admin", () => {
    expect(OPS_ROLES.has("main_admin")).toBe(true);
    expect(OPS_ROLES.has("auditor")).toBe(true);
    expect(OPS_ROLES.has("disputes_officer")).toBe(true);
    expect(OPS_ROLES.size).toBe(12);
    expect(hasRequiredRole(["ops"], customer)).toBe(false);
    expect(hasRequiredRole(["ops"], opsAdmin)).toBe(true);
    expect(hasRequiredRole(["ops"], { ...customer, roles: ["main_admin"], isOps: false })).toBe(true);
  });

  it("formats role labels cleanly", () => {
    expect(formatRoleLabel("user")).toBe("Customer");
    expect(formatRoleLabel("ops_admin")).toBe("Operations Admin");
    expect(formatRoleLabel("main_admin")).toBe("Main Admin");
    expect(formatRoleLabel("custom_role")).toBe("Custom Role");
  });
});

describe("safe redirects and public receipt/payment lookup", () => {
  it("allows only safe same-origin relative paths for login next param", () => {
    expect(isSafeRelativePath("/merchant")).toBe(true);
    expect(isSafeRelativePath("/app?tab=activity")).toBe(true);
    expect(isSafeRelativePath("/login-help")).toBe(true);
    expect(isSafeRelativePath("//evil.example")).toBe(false);
    expect(isSafeRelativePath("https://evil.example/app")).toBe(false);
    expect(isSafeRelativePath("/\\evil")).toBe(false);
    expect(isSafeRelativePath("/%2fevil.example")).toBe(false);
    expect(isSafeRelativePath("/%2F/evil.example")).toBe(false);
    expect(isSafeRelativePath("/%5cevil.example")).toBe(false);
    expect(isSafeRelativePath("/%5Cevil.example")).toBe(false);
    expect(isSafeRelativePath("/app%2f..%2fops")).toBe(false);
    expect(isSafeRelativePath("/login")).toBe(false);
    expect(isSafeRelativePath("/LOGIN")).toBe(false);
    expect(isSafeRelativePath("/Login?next=/app")).toBe(false);
    expect(isSafeRelativePath("/login#section")).toBe(false);
    expect(isSafeRelativePath("/login/")).toBe(false);
    expect(isSafeRelativePath("/LOGIN/reset")).toBe(false);
    expect(resolveLoginNextPath("?next=%2Fmerchant")).toBe("/merchant");
    expect(resolveLoginNextPath("?next=%2F%252fevil.example")).toBeNull();
    expect(resolveLoginNextPath("?next=%2F%255cevil.example")).toBeNull();
    expect(resolveLoginNextPath("?next=%2FLOGIN%23x")).toBeNull();
    expect(resolveLoginNextPath("?next=https%3A%2F%2Fevil.example")).toBeNull();
  });

  it("resolves payment references, receipt tokens, and pasted links safely", () => {
    expect(resolveReceiptOrPaymentPath("EP-12345", "payment")).toBe("/pay/EP-12345");
    expect(resolveReceiptOrPaymentPath("rcpt_abc-99", "receipt")).toBe("/receipt/rcpt_abc-99");
    expect(resolveReceiptOrPaymentPath("https://pay.elepay.example/pay/m/123456", "payment")).toBe("/pay/m/123456");
    expect(resolveReceiptOrPaymentPath("https://pay.elepay.example/receipt/tok_42", "payment")).toBe("/receipt/tok_42");
    expect(resolveReceiptOrPaymentPath("/ops", "payment")).toBeNull();
    expect(resolveReceiptOrPaymentPath("https://evil.example/ops", "receipt")).toBeNull();
    expect(resolveReceiptOrPaymentPath("bad/../../ops", "payment")).toBeNull();
    expect(resolveReceiptOrPaymentPath("   ", "receipt")).toBeNull();
  });

  it("resolves track-specific login context labels and hints for all onboarding tracks", () => {
    expect(resolveLoginContext("/restaurant-manager/apply")).toMatchObject({ label: "Restaurant Application", isOps: false });
    expect(resolveLoginContext("/restaurant-manager")).toMatchObject({ label: "Restaurant Manager", isOps: false });
    expect(resolveLoginContext("/merchant")).toMatchObject({ label: "Store & Merchant Portal", isOps: false });
    expect(resolveLoginContext("/developer")).toMatchObject({ label: "Developer API Portal", isOps: false });
    expect(resolveLoginContext("/app")).toMatchObject({ label: "Customer Wallet", isOps: false });
    expect(resolveLoginContext("/merchant/waiter-invite")).toMatchObject({ label: "Waiter Invitation", isOps: false });
    expect(resolveLoginContext("/merchant/waiter")).toMatchObject({ label: "Restaurant Waiter Workspace", isOps: false });
    expect(resolveLoginContext("/ops")).toMatchObject({ label: "Operations & Risk Console", isOps: true });
    expect(resolveLoginContext("/ops/restaurant-pilot")).toMatchObject({ label: "Restaurant Pilot Operations", isOps: true });
  });

  it("derives login context from safe ?next= targets on /login and ignores unsafe ones", () => {
    expect(resolveLoginContext("/login", "?next=%2Frestaurant-manager%2Fapply")).toMatchObject({
      label: "Restaurant Application",
      isOps: false,
    });
    expect(resolveLoginContext("/login", "?next=%2Fdeveloper")).toMatchObject({
      label: "Developer API Portal",
      isOps: false,
    });
    expect(resolveLoginContext("/login", "?next=%2Fmerchant")).toMatchObject({
      label: "Store & Merchant Portal",
      isOps: false,
    });
    expect(resolveLoginContext("/login", "?next=%2Fops")).toMatchObject({
      label: "Operations & Risk Console",
      isOps: true,
    });
    expect(resolveLoginContext("/login", "?next=https%3A%2F%2Fevil.example%2Fops")).toMatchObject({
      label: "Your ELEPAY account",
      isOps: false,
    });
    expect(isOpsRoutePath("/ops")).toBe(true);
    expect(isOpsRoutePath("/ops/restaurant-pilot")).toBe(true);
    expect(isOpsRoutePath("/opsfoo")).toBe(false);
  });
});
