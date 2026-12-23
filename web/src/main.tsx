import { sandboxTarget, sandboxWeb } from "./sandboxNavigation";
import { SandboxWaiter } from "./SandboxWaiter";
import { SandboxHome } from "./SandboxHome";
import { lazy, StrictMode, Suspense, useEffect, useState } from "react";
import { createRoot } from "react-dom/client";
import { Checkout, StartFromLink } from "./Checkout";
import { TapPay } from "./TapPay";
import { api } from "./api";
import { completeSignIn, getToken, signOut } from "./auth";
import { config } from "./config";
import { LoginScreen } from "./LoginScreen";
import { PublicPortal } from "./PublicPortal";
import { RESTAURANT_APPLY_PATH, RESTAURANT_MANAGER_PATH } from "./restaurantManagerRoutes";
import { captureWaiterInvite } from "./restaurantSetupLinks";
import {
  formatRoleLabel,
  hasRequiredRole,
  isNavItemActive,
  isPublicShellRoute,
  isSafeRelativePath,
  LOGIN_NEXT_STORAGE_KEY,
  normalizePathname,
  resolveLoginContext,
  resolveLoginNextPath,
  resolveShellMeta,
  type CallerProfile,
} from "./shellNav";
import { BrandMark } from "./ui/Icons";

captureWaiterInvite();
const WaiterInvite = lazy(() => import("./WaiterInvite").then((m) => ({ default: m.WaiterInvite })));
const WaiterWorkspace = lazy(() => import("./WaiterWorkspace").then((m) => ({ default: m.WaiterWorkspace })));

// Dashboards load on demand so the checkout page stays small on slow connections.
const MerchantDashboard = lazy(() => import("./Merchant").then((m) => ({ default: m.MerchantDashboard })));
const RestaurantManager = lazy(() => import("./RestaurantManager").then((m) => ({ default: m.RestaurantManager })));
const GuestTable = lazy(() => import("./GuestTable").then((m) => ({ default: m.GuestTable })));
const SharedReceipt = lazy(() => import("./SharedReceipt").then((m) => ({ default: m.SharedReceipt })));
const HelpCentre = lazy(() => import("./HelpCentre").then((m) => ({ default: m.HelpCentre })));
const OpsConsole = lazy(() => import("./Ops").then((m) => ({ default: m.OpsConsole })));
const Wallet = lazy(() => import("./Wallet").then((m) => ({ default: m.Wallet })));
const Kitchen = lazy(() => import("./Kitchen").then((m) => ({ default: m.Kitchen })));
const DeveloperPortal = lazy(() => import("./Developer").then((m) => ({ default: m.DeveloperPortal })));
import "./styles.css";
import { PaymentCheckDialog } from "./paymentCheck";

function SignedIn({
  children,
  roles = [],
  contextLabel,
  contextHint,
  onAuthChange,
}: {
  children: React.ReactNode;
  roles?: string[];
  contextLabel?: string;
  contextHint?: string;
  onAuthChange?: (profile: CallerProfile | null) => void;
}) {
  const [token, setToken] = useState<string | null | undefined>(undefined);
  const [profile, setProfile] = useState<CallerProfile | null>(null);
  const [sessionError, setSessionError] = useState<string | null>(null);
  const [profileLoaded, setProfileLoaded] = useState(false);

  const loadSession = () => {
    setProfileLoaded(false);
    setSessionError(null);
    getToken()
      .then(async (t) => {
        if (!t) {
          setToken(null);
          setProfile(null);
          setProfileLoaded(true);
          onAuthChange?.(null);
          return;
        }
        try {
          const me = await api<CallerProfile>("/v1/auth/me");
          setToken(t);
          setProfile(me);
          onAuthChange?.(me);
        } catch (err) {
          // If token was rejected (401), api.ts clears stale storage; re-check token.
          const remaining = await getToken();
          setToken(remaining);
          setProfile(null);
          onAuthChange?.(null);
          if (remaining) {
            setSessionError(
              err instanceof Error && err.message
                ? err.message
                : "Could not verify your session right now. Please try again.",
            );
          }
        } finally {
          setProfileLoaded(true);
        }
      })
      .catch(() => {
        setToken(null);
        setProfile(null);
        setProfileLoaded(true);
        onAuthChange?.(null);
      });
  };

  useEffect(() => {
    loadSession();
  }, []);

  if (token === undefined || !profileLoaded) {
    return (
      <main className="narrow">
        <p className="muted" role="status">Checking session…</p>
      </main>
    );
  }
  if (!token) {
    if (sandboxWeb && roles.length === 0) {
      const target = sandboxTarget(window.location.pathname + window.location.search) ?? sandboxTarget(window.location.pathname);
      return (
        <div className="auth-shell">
          <div className="auth-card">
            <h1>Sign in to ELEPAY Core</h1>
            <p className="muted">Authenticate with your workspace credentials to access this portal.</p>
            <a className="btn" href={target ? `/?open=${encodeURIComponent(target.href)}` : "/"}>Continue to sign in</a>
          </div>
        </div>
      );
    }
    return <LoginScreen roles={roles} contextLabel={contextLabel} contextHint={contextHint} onAuthenticated={loadSession} />;
  }
  if (sessionError || !profile) {
    return (
      <div className="auth-shell">
        <div className="auth-card">
          <h1>Unable to verify session</h1>
          <p className="notice error" role="alert">
            {sessionError ?? "Could not load your account details. Please try again."}
          </p>
          <div className="flex-row" style={{ marginTop: "0.75rem" }}>
            <button type="button" onClick={loadSession}>Retry</button>
            <button
              type="button"
              className="secondary"
              onClick={() => void signOut().then(() => window.location.assign("/"))}
            >
              Sign out
            </button>
          </div>
        </div>
      </div>
    );
  }
  if (!hasRequiredRole(roles, profile)) {
    const needsOps = roles.includes("ops");
    return (
      <div className="auth-shell">
        <div className="auth-card">
          <h1>{needsOps ? "Operations Access Required" : "Access Restricted"}</h1>
          <p className="notice error" role="alert">
            Signed in as <strong>{profile.fullName || profile.subject}</strong> ({formatRoleLabel(profile.primaryRole)}),
            which does not have permission to open this workspace.
          </p>
          <div style={{ display: "grid", gap: "0.5rem" }}>
            <button
              type="button"
              className="large full-width"
              onClick={() => void signOut().then(() => window.location.assign("/"))}
            >
              Sign out &amp; switch account
            </button>
            <a className="auth-back-link" href="/app">Go to Customer Wallet</a>
          </div>
        </div>
      </div>
    );
  }
  return (
    <Suspense fallback={<main className="narrow"><p className="muted" role="status">Loading workspace…</p></main>}>
      {children}
    </Suspense>
  );
}

function App() {
  const rawPath = window.location.pathname;
  const path = normalizePathname(rawPath);
  const sandboxLaunch = sandboxWeb;
  const [primaryMenuOpen, setPrimaryMenuOpen] = useState(false);
  const [callbackDone, setCallbackDone] = useState(false);
  const [callbackError, setCallbackError] = useState<string | null>(null);
  const [sessionProfile, setSessionProfile] = useState<CallerProfile | null>(null);
  const [marketplaceWorkspace, setMarketplaceWorkspace] = useState(false);
  const marketHeader = marketplaceWorkspace && path.startsWith("/merchant");

  // Only fetch /v1/auth/me passively on public shell routes; protected routes use SignedIn as single source of truth.
  useEffect(() => {
    if (!isPublicShellRoute(path)) return;
    let cancelled = false;
    void getToken()
      .then(async (t) => {
        if (!t) {
          if (!cancelled) setSessionProfile(null);
          return;
        }
        try {
          const me = await api<CallerProfile>("/v1/auth/me");
          if (!cancelled) setSessionProfile(me);
        } catch {
          if (!cancelled) setSessionProfile(null);
        }
      })
      .catch(() => {
        if (!cancelled) setSessionProfile(null);
      });
    return () => {
      cancelled = true;
    };
  }, [path, callbackDone]);

  useEffect(() => {
    if (path === normalizePathname(config.oidcCallbackPath)) {
      completeSignIn()
        .then((to) => {
          window.history.replaceState(null, "", isSafeRelativePath(to) ? to : "/");
          setCallbackDone(true);
        })
        .catch((err) => {
          setCallbackError(err instanceof Error ? err.message : String(err));
        });
    }
  }, [path]);

  if (path === normalizePathname(config.oidcCallbackPath) && callbackError) {
    return (
      <div className="auth-shell">
        <div className="auth-card">
          <div className="auth-brand-row">
            <BrandMark size={28} />
            <h1 style={{ fontSize: "1.25rem", margin: 0 }}>Sign-in failed</h1>
          </div>
          <p className="notice error" role="alert">{callbackError}</p>
          <a className="auth-back-link" href="/">← Return home</a>
        </div>
      </div>
    );
  }
  if (path === normalizePathname(config.oidcCallbackPath) && !callbackDone) {
    return (
      <div className="auth-shell">
        <div className="auth-card">
          <p className="muted" role="status">Completing secure sign-in…</p>
        </div>
      </div>
    );
  }

  let m: RegExpMatchArray | null;
  if ((m = path.match(/^\/pay\/l\/([\w-]+)$/))) return <StartFromLink key={`link:${m[1]}`} slug={m[1]} />;
  if ((m = path.match(/^\/pay\/m\/(\d{6})$/))) return <StartFromLink key={`code:${m[1]}`} code={m[1]} />;
  if ((m = path.match(/^\/pay\/t\/([\w-]+)$/))) return <TapPay token={m[1]} />;
  if ((m = path.match(/^\/pay\/([\w-]+)$/))) return <Checkout reference={m[1]} />;

  if (sandboxLaunch && path === "/") return <SandboxHome />;

  // Full-screen customer/kitchen routes run without the site header.
  if ((m = path.match(/^\/table\/([\w-]+)$/))) return <Suspense fallback={null}><GuestTable key={m[1]} token={m[1]} /></Suspense>;
  if ((m = path.match(/^\/receipt\/([\w-]+)$/))) return <Suspense fallback={null}><SharedReceipt key={m[1]} token={m[1]} /></Suspense>;
  if (path === "/kitchen" || path.startsWith("/kitchen/")) return <Suspense fallback={null}><Kitchen /></Suspense>;

  if (path === RESTAURANT_MANAGER_PATH || path === RESTAURANT_APPLY_PATH) {
    const restCtx = resolveLoginContext(path);
    return (
      <Suspense fallback={<main className="narrow"><p role="status">Opening Restaurant Manager…</p></main>}>
        <SignedIn contextLabel={restCtx.label} contextHint={restCtx.hint} onAuthChange={setSessionProfile}>
          <RestaurantManager key={sessionProfile?.subject ?? "current-session"} applicant={path === RESTAURANT_APPLY_PATH} />
        </SignedIn>
      </Suspense>
    );
  }

  const shell = resolveShellMeta(path, sessionProfile, marketHeader);
  const displayName = sessionProfile ? (sessionProfile.fullName?.trim() || sessionProfile.subject) : "";

  const header = (
    <header className={`app-header shell-${shell.variant}`}>
      <a href={shell.brandHref} className="brand">
        <BrandMark size={26} />
        <span>{config.brandName}</span>
        {shell.badge && <span className={`brand-context badge-${shell.variant}`}>{shell.badge}</span>}
        {config.brandRegionTag && <span className="brand-sub">{config.brandRegionTag}</span>}
      </a>
      <button
        type="button"
        className="secondary app-menu-toggle"
        aria-expanded={primaryMenuOpen}
        aria-controls="primary-navigation"
        onClick={() => setPrimaryMenuOpen((open) => !open)}
      >
        {primaryMenuOpen ? "Close" : "Menu"}
      </button>
      <nav id="primary-navigation" className={primaryMenuOpen ? "app-nav is-open" : "app-nav"} aria-label="Primary">
        {shell.navItems
          .filter((item) => !(sandboxLaunch && item.href === "/ops" && !sessionProfile?.isOps && !path.startsWith("/ops")))
          .map((item) => {
            const active = isNavItemActive(path, item);
            const cls = [active ? "nav-active" : "", item.cta ? "nav-cta" : ""].filter(Boolean).join(" ") || undefined;
            return (
              <a
                key={`${item.href}:${item.label}`}
                href={item.href}
                className={cls}
                aria-current={active ? "page" : undefined}
                onClick={() => setPrimaryMenuOpen(false)}
              >
                {item.label}
              </a>
            );
          })}
        {sessionProfile && (
          <span className="nav-account" title={sessionProfile.subject}>
            <span className="nav-account-name">{displayName}</span>
            {shell.showIdentityRole && (
              <span className="nav-account-role">{formatRoleLabel(sessionProfile.primaryRole)}</span>
            )}
          </span>
        )}
        {sessionProfile && (
          <button
            type="button"
            className="link nav-signout"
            onClick={() => void signOut().then(() => window.location.assign("/"))}
          >
            Sign out
          </button>
        )}
      </nav>
    </header>
  );

  if (path === "/login") {
    const queryNext = resolveLoginNextPath(window.location.search);
    let storedNext: string | null = null;
    try {
      const raw = sessionStorage.getItem(LOGIN_NEXT_STORAGE_KEY);
      if (isSafeRelativePath(raw)) storedNext = raw;
    } catch {
      // ignore storage errors
    }
    const nextPath = queryNext ?? storedNext;
    const loginCtx = resolveLoginContext(path, queryNext ? window.location.search : (storedNext ? `?next=${encodeURIComponent(storedNext)}` : ""));

    const consumeNext = () => {
      try {
        sessionStorage.removeItem(LOGIN_NEXT_STORAGE_KEY);
      } catch {
        // ignore storage errors
      }
      return nextPath;
    };

    if (sessionProfile) {
      const dest = consumeNext() ?? (sessionProfile.isOps ? "/ops" : "/app");
      window.location.replace(dest);
      return <>{header}<main className="narrow"><p className="muted" role="status">Opening your workspace…</p></main></>;
    }
    return (
      <>
        {header}
        <LoginScreen
          roles={loginCtx.isOps ? ["ops"] : []}
          contextLabel={loginCtx.label}
          contextHint={loginCtx.hint}
          onBeforeOidcRedirect={() => {
            if (nextPath) {
              try {
                sessionStorage.setItem(LOGIN_NEXT_STORAGE_KEY, nextPath);
              } catch {
                // ignore storage errors
              }
            }
          }}
          onAuthenticated={() => {
            const target = consumeNext();
            void api<CallerProfile>("/v1/auth/me")
              .then((me) => window.location.assign(target ?? (me.isOps ? "/ops" : "/app")))
              .catch(() => window.location.assign(target ?? "/app"));
          }}
        />
      </>
    );
  }
  if (sandboxLaunch && path === "/merchant/waiter") {
    return (
      <>
        {header}
        <SignedIn contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          <SandboxWaiter />
        </SignedIn>
      </>
    );
  }
  if (path === "/merchant/waiter-invite") {
    const inviteCtx = resolveLoginContext(path);
    return (
      <>
        {header}
        <SignedIn contextLabel={inviteCtx.label} contextHint={inviteCtx.hint} onAuthChange={setSessionProfile}>
          <WaiterInvite subject={sessionProfile?.subject} />
        </SignedIn>
      </>
    );
  }
  if (path === "/merchant/waiter") {
    return (
      <>
        {header}
        <SignedIn contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          {sessionProfile?.subject
            ? <WaiterWorkspace key={sessionProfile.subject} subject={sessionProfile.subject} />
            : <main className="narrow"><p role="alert">Could not load your waiter account. Reload or sign in again.</p></main>}
        </SignedIn>
      </>
    );
  }
  if (path.startsWith("/merchant")) {
    return (
      <>
        {header}
        <SignedIn contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          <MerchantDashboard callerSubject={sessionProfile?.subject} onMarketplaceWorkspace={setMarketplaceWorkspace} />
        </SignedIn>
      </>
    );
  }
  if (path.startsWith("/developer")) {
    return (
      <>
        {header}
        <SignedIn contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          <DeveloperPortal />
        </SignedIn>
      </>
    );
  }
  if (path === "/ops/restaurant-pilot") {
    const pilotCtx = resolveLoginContext(path);
    return (
      <Suspense fallback={<main className="narrow"><p role="status">Opening pilot onboarding…</p></main>}>
        <SignedIn roles={["ops"]} contextLabel={pilotCtx.label} contextHint={pilotCtx.hint} onAuthChange={setSessionProfile}>
          {header}
          <OpsConsole pilotOnly />
        </SignedIn>
      </Suspense>
    );
  }
  if (path.startsWith("/ops")) {
    return (
      <>
        {header}
        <SignedIn roles={["ops"]} contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          <OpsConsole />
        </SignedIn>
      </>
    );
  }
  if (path.startsWith("/app")) {
    return (
      <>
        {header}
        <SignedIn contextLabel={shell.loginSubtitle} contextHint={shell.loginHint} onAuthChange={setSessionProfile}>
          <Wallet />
        </SignedIn>
      </>
    );
  }
  if (path === "/help") return <>{header}<HelpCentre /></>;
  return <>{header}<PublicPortal signedInName={displayName || null} isOps={Boolean(sessionProfile?.isOps)} /></>;
}

createRoot(document.getElementById("root")!).render(<StrictMode><App /><PaymentCheckDialog /></StrictMode>);
