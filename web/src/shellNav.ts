export interface CallerProfile {
  subject: string;
  roles: string[];
  primaryRole: string;
  isOps: boolean;
  isOpsAdmin: boolean;
  fullName?: string;
  email?: string;
  phone?: string;
}

/** Staff role codes kept in sync with backend com.elepay.identity.StaffRole. */
export const OPS_ROLES = new Set([
  "ops",
  "ops_admin",
  "main_admin",
  "support_agent",
  "onboarding_officer",
  "finance_ops",
  "risk_compliance",
  "support_supervisor",
  "help_editor",
  "disputes_officer",
  "technical_ops",
  "auditor",
]);

const ROLE_LABELS: Record<string, string> = {
  user: "Customer",
  ops: "General Operations",
  ops_admin: "Operations Admin",
  main_admin: "Main Admin",
  onboarding_officer: "Merchant Support",
  support_agent: "Support Agent",
  support_supervisor: "Support Supervisor",
  technical_ops: "Technical Ops",
  finance_ops: "Finance Ops",
  risk_compliance: "Risk & Compliance",
  disputes_officer: "Disputes Officer",
  help_editor: "Help Editor",
  auditor: "Auditor (view only)",
};

export function formatRoleLabel(role: string | null | undefined): string {
  if (!role) return "Customer";
  const mapped = ROLE_LABELS[role];
  if (mapped) return mapped;
  return role.replace(/_/g, " ").replace(/\b\w/g, (c) => c.toUpperCase());
}

/**
 * Fail-closed role check backed strictly by the server-verified `/v1/auth/me` profile.
 * Never parses untrusted tokens client-side or grants access when the profile is missing.
 */
export function hasRequiredRole(required: string[], profile: CallerProfile | null): boolean {
  if (required.length === 0) return true;
  if (!profile) return false;
  if (required.includes("ops") && (profile.isOps || profile.roles.some((role) => OPS_ROLES.has(role)))) {
    return true;
  }
  return required.some((role) => profile.roles.includes(role));
}

export function normalizePathname(pathname: string): string {
  if (!pathname || pathname === "/") return "/";
  const trimmed = pathname.replace(/\/+$/, "");
  return trimmed || "/";
}

export function isPublicShellRoute(pathname: string): boolean {
  const path = normalizePathname(pathname);
  return path === "/" || path === "/help" || path === "/login";
}

/** Ensures redirect targets stay strictly on this origin and avoid loops back to /login. */
export function isSafeRelativePath(target: string | null | undefined): target is string {
  if (!target) return false;
  if (!target.startsWith("/") || target.startsWith("//")) return false;
  if (/[\\\u0000-\u001f\u007f]/.test(target)) return false;
  const pathOnly = target.split(/[?#]/, 1)[0].toLowerCase();
  if (/(?:%2f|%5c)/i.test(pathOnly)) return false;
  if (pathOnly === "/login" || pathOnly.startsWith("/login/")) return false;
  return true;
}

export function resolveLoginNextPath(search: string): string | null {
  const next = new URLSearchParams(search).get("next");
  return isSafeRelativePath(next) ? next : null;
}

/**
 * Resolves a payer-entered payment reference, shared receipt token, or pasted link
 * into a safe same-origin route. Returns null if the input is invalid.
 */
export function resolveReceiptOrPaymentPath(
  raw: string,
  mode: "payment" | "receipt",
): string | null {
  const value = raw.trim();
  if (!value) return null;

  // Allow pasting a full payment or receipt URL/path and extract only known safe routes.
  let candidatePath = value;
  if (/^https?:\/\//i.test(value)) {
    try {
      const parsed = new URL(value);
      candidatePath = parsed.pathname;
    } catch {
      return null;
    }
  }
  if (candidatePath.startsWith("/")) {
    const clean = normalizePathname(candidatePath);
    if (/^\/pay\/(?:[lmt]\/)?[\w-]+$/.test(clean)) return clean;
    if (/^\/receipt\/[\w-]+$/.test(clean)) return clean;
    return null;
  }

  if (!/^[\w-]+$/.test(value)) return null;
  return mode === "receipt" ? `/receipt/${encodeURIComponent(value)}` : `/pay/${encodeURIComponent(value)}`;
}

export const LOGIN_NEXT_STORAGE_KEY = "elepay.loginNext";

export function isOpsRoutePath(pathname: string): boolean {
  const path = normalizePathname(pathname);
  return path === "/ops" || path.startsWith("/ops/");
}

export interface LoginContext {
  label: string;
  hint: string;
  isOps: boolean;
}

export function resolveLoginContext(pathname: string, search = ""): LoginContext {
  const normalized = normalizePathname(pathname);
  const target = normalized === "/login"
    ? normalizePathname(resolveLoginNextPath(search) ?? "/")
    : normalized;

  if (target === "/ops/restaurant-pilot") {
    return {
      label: "Restaurant Pilot Operations",
      hint: "Staff console for reviewing restaurant pilot applications.",
      isOps: true,
    };
  }
  if (isOpsRoutePath(target)) {
    return {
      label: "Operations & Risk Console",
      hint: "Restricted staff console for reviews, risk, and support.",
      isOps: true,
    };
  }
  if (target === "/restaurant-manager/apply") {
    return {
      label: "Restaurant Application",
      hint: "Sign in with the owner account to apply and set up branches, menu, tables, and kitchen.",
      isOps: false,
    };
  }
  if (target.startsWith("/restaurant-manager")) {
    return {
      label: "Restaurant Manager",
      hint: "Manage your restaurant branches, menu, tables, kitchen, and team.",
      isOps: false,
    };
  }
  if (target === "/merchant/waiter-invite") {
    return {
      label: "Waiter Invitation",
      hint: "Sign in or create an account to accept your restaurant invitation.",
      isOps: false,
    };
  }
  if (target === "/merchant/waiter") {
    return {
      label: "Restaurant Waiter Workspace",
      hint: "Sign in with your invited waiter account to take table orders.",
      isOps: false,
    };
  }
  if (target.startsWith("/developer")) {
    return {
      label: "Developer API Portal",
      hint: "Manage API keys, webhooks, checkout domain verification, and store plugins.",
      isOps: false,
    };
  }
  if (target.startsWith("/merchant")) {
    return {
      label: "Store & Merchant Portal",
      hint: "Set up your store, Shop QR, pay code, POS register, KYB, and payouts.",
      isOps: false,
    };
  }
  if (target.startsWith("/app")) {
    return {
      label: "Customer Wallet",
      hint: "Send money, pay businesses, and view your payment activity.",
      isOps: false,
    };
  }
  return {
    label: "Your ELEPAY account",
    hint: "Sign in or create an account to continue.",
    isOps: false,
  };
}

export type ShellVariant = "public" | "wallet" | "merchant" | "developer" | "ops";

export interface NavItem {
  href: string;
  label: string;
  activePrefix: string;
  exact?: boolean;
  cta?: boolean;
}

export interface ShellMeta {
  variant: ShellVariant;
  badge: string;
  brandHref: string;
  navItems: NavItem[];
  loginSubtitle: string;
  loginHint: string;
  showIdentityRole: boolean;
}

export function isNavItemActive(pathname: string, item: NavItem): boolean {
  const path = normalizePathname(pathname);
  if (item.exact) return path === item.activePrefix;
  return path === item.activePrefix || path.startsWith(`${item.activePrefix}/`);
}

export function resolveShellMeta(
  pathname: string,
  profile: CallerProfile | null,
  marketHeader: boolean,
): ShellMeta {
  const path = normalizePathname(pathname);
  const canAccessOps = Boolean(profile?.isOps);
  const loginCtx = resolveLoginContext(path);

  if (path.startsWith("/ops")) {
    const isPilot = path === "/ops/restaurant-pilot";
    return {
      variant: "ops",
      badge: isPilot ? "Pilot Ops" : "Operations",
      brandHref: isPilot ? "/ops/restaurant-pilot" : "/ops",
      loginSubtitle: loginCtx.label,
      loginHint: loginCtx.hint,
      showIdentityRole: true,
      navItems: isPilot
        ? [
            { href: "/ops/restaurant-pilot", label: "Pilot Queue", activePrefix: "/ops/restaurant-pilot", exact: true },
            { href: "/ops", label: "All Operations", activePrefix: "/ops", exact: true },
          ]
        : [
            { href: "/ops", label: "Operations", activePrefix: "/ops" },
            { href: "/merchant", label: "Merchant", activePrefix: "/merchant" },
            { href: "/app", label: "Wallet", activePrefix: "/app" },
            { href: "/developer", label: "Developer", activePrefix: "/developer" },
            { href: "/help", label: "Help", activePrefix: "/help" },
          ],
    };
  }

  if (path.startsWith("/developer")) {
    return {
      variant: "developer",
      badge: "Developer",
      brandHref: "/developer",
      loginSubtitle: loginCtx.label,
      loginHint: loginCtx.hint,
      showIdentityRole: false,
      navItems: [
        { href: "/developer", label: "Developer", activePrefix: "/developer" },
        { href: "/merchant", label: "Merchant", activePrefix: "/merchant" },
        ...(canAccessOps ? [{ href: "/ops", label: "Operations", activePrefix: "/ops" }] : []),
        { href: "/help", label: "Help", activePrefix: "/help" },
      ],
    };
  }

  if (path.startsWith("/merchant")) {
    if (marketHeader) {
      return {
        variant: "merchant",
        badge: "Marketplace Finance",
        brandHref: "/merchant",
        loginSubtitle: "Marketplace Finance Portal",
        loginHint: "Manage marketplace settlements, seller balances, and payouts.",
        showIdentityRole: false,
        navItems: [
          { href: "/merchant", label: "Marketplace Finance", activePrefix: "/merchant" },
          { href: "/help", label: "Help", activePrefix: "/help" },
        ],
      };
    }
    if (path === "/merchant/waiter") {
      return {
        variant: "merchant",
        badge: "Waiter",
        brandHref: "/merchant/waiter",
        loginSubtitle: loginCtx.label,
        loginHint: loginCtx.hint,
        showIdentityRole: false,
        navItems: [
          { href: "/merchant/waiter", label: "Waiter", activePrefix: "/merchant/waiter", exact: true },
          { href: "/help", label: "Help", activePrefix: "/help" },
        ],
      };
    }
    return {
      variant: "merchant",
      badge: "Merchant",
      brandHref: "/merchant",
      loginSubtitle: loginCtx.label,
      loginHint: loginCtx.hint,
      showIdentityRole: false,
      navItems: [
        { href: "/merchant", label: "Merchant", activePrefix: "/merchant" },
        { href: "/app", label: "Wallet", activePrefix: "/app" },
        { href: "/developer", label: "Developer", activePrefix: "/developer" },
        ...(canAccessOps ? [{ href: "/ops", label: "Operations", activePrefix: "/ops" }] : []),
        { href: "/help", label: "Help", activePrefix: "/help" },
      ],
    };
  }

  if (path.startsWith("/app")) {
    return {
      variant: "wallet",
      badge: "Wallet",
      brandHref: "/app",
      loginSubtitle: loginCtx.label,
      loginHint: loginCtx.hint,
      showIdentityRole: false,
      navItems: [
        { href: "/app", label: "Wallet", activePrefix: "/app" },
        { href: "/merchant", label: "Merchant", activePrefix: "/merchant" },
        ...(canAccessOps ? [{ href: "/ops", label: "Operations", activePrefix: "/ops" }] : []),
        { href: "/help", label: "Help", activePrefix: "/help" },
      ],
    };
  }

  // Public Portal (/, /help, /login)
  return {
    variant: "public",
    badge: "",
    brandHref: "/",
    loginSubtitle: loginCtx.label,
    loginHint: loginCtx.hint,
    showIdentityRole: false,
    navItems: profile
      ? [
          { href: "/app", label: "Wallet", activePrefix: "/app" },
          { href: "/merchant", label: "Merchant", activePrefix: "/merchant" },
          { href: "/developer", label: "Developer", activePrefix: "/developer" },
          ...(canAccessOps ? [{ href: "/ops", label: "Operations", activePrefix: "/ops" }] : []),
          { href: "/help", label: "Help", activePrefix: "/help" },
        ]
      : [
          { href: "/#pay", label: "Pay", activePrefix: "/", exact: true },
          { href: "/help", label: "Help", activePrefix: "/help" },
          { href: "/login", label: "Sign in", activePrefix: "/login", exact: true, cta: true },
        ],
  };
}
