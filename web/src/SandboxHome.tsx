import { sandboxPaths, sandboxTarget } from "./sandboxNavigation";
import { useState } from "react";
import type { FormEvent } from "react";
import { BrandMark, IconChefHat, IconKey, IconMonitor, IconWallet } from "./ui/Icons";
import { sandboxPasswordAccess } from "./auth";
import "./sandbox-home.css";

const tracks = [
  {
    id: "customer",
    title: "Customer Wallet",
    shortTitle: "Wallet",
    summary: "Balances, transfers, statements, and hosted checkout.",
    href: "/app",
    icon: IconWallet,
    highlights: [
      "Multi-state ledger balances (available, pending, reserved)",
      "Peer transfers, merchant checkout, and exportable statements",
      "Instant simulated wallet credit inside your isolated workspace",
    ],
  },
  {
    id: "merchant",
    title: "Merchant Console",
    shortTitle: "Merchant",
    summary: "Payment links, settlements, refunds, invoices, and accounting.",
    href: "/merchant",
    icon: IconMonitor,
    highlights: [
      "Pre-provisioned merchant account with hosted payment links",
      "End-to-end transaction ledger, refunds, disputes, and payouts",
      "Inventory, invoicing, payroll, and business accounting tools",
    ],
  },
  {
    id: "restaurant",
    title: "Restaurant & KDS",
    shortTitle: "Restaurant",
    summary: "Floor plan, waiter ordering, POS register, and kitchen display.",
    href: "/merchant",
    icon: IconChefHat,
    highlights: [
      "Live floor plan, menu catalog, and multi-tender POS register",
      "Real-time ticket routing between waiter workspace and KDS",
      "Order receipts, till shifts, and end-of-day reconciliation",
    ],
  },
  {
    id: "developer",
    title: "Developer Portal",
    shortTitle: "Developer",
    summary: "API explorer, credentials, webhooks, and delivery logs.",
    href: "/developer",
    icon: IconKey,
    highlights: [
      "Scoped API keys and interactive endpoint explorer",
      "Signed webhook configuration with delivery logs and replay",
      "OpenAPI 3 specification for payment and ledger integrations",
    ],
  },
] as const;

export function SandboxHome() {
  const requested = sandboxTarget(new URLSearchParams(window.location.search).get("open"));
  const [selected, select] = useState<(typeof tracks)[number]["id"]>(requested?.track ?? "customer");
  const [action, chooseAction] = useState<"register" | "login">("register");
  const [busy, setBusy] = useState(false);
  const [workspace, setWorkspace] = useState<{ username: string; merchantCode?: string } | null>(null);
  const [error, setError] = useState<string | null>(null);

  const track = tracks.find(item => item.id === selected)!;
  const destinationHref = requested?.track === selected ? requested.href : track.href;
  const destinationLabel = requested?.track === selected ? requested.label : track.title;

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setError(null);
    const values = new FormData(event.currentTarget);
    try {
      setWorkspace(
        await sandboxPasswordAccess(
          action,
          String(values.get("username") || ""),
          String(values.get("password") || ""),
        ),
      );
    } catch (err) {
      setError(err instanceof Error ? err.message : "Unable to authenticate. Please try again.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <div className="sb-wrap">
      <header className="sb-header">
        <div className="sb-header-inner">
          <a href="/" className="sb-brand">
            <BrandMark size={26} />
            <span className="sb-brand-name">ELEPAY</span>
            <span className="sb-brand-tag">Core</span>
          </a>
          <div className="sb-header-actions">
            <a href="/downloads/" className="sb-header-link sb-header-apps">Mobile Apps</a>
            <a href="/v3/api-docs" className="sb-header-link">API Reference</a>
            <a href="/help" className="sb-header-link">Documentation</a>
            <span className="sb-env-badge" title="Isolated environment using simulated settlement rails">
              Sandbox
            </span>
          </div>
        </div>
      </header>

      <main className="sb-main">
        <div className="sb-layout">
          <div className="sb-content">
            <p className="sb-eyebrow">ELEPAY Core Platform</p>
            <h1 className="sb-title">Payments, POS &amp; Operations.</h1>
            <p className="sb-lead">
              Provision an isolated workspace to evaluate wallets, merchant checkout, restaurant POS,
              and payment APIs on simulated settlement rails.
            </p>

            <fieldset className="sb-tracks">
              <legend className="sb-sr">Select a workspace</legend>
              {tracks.map(({ id, title, summary, icon: Icon }) => {
                const active = selected === id;
                return (
                  <label className={`sb-track${active ? " is-active" : ""}`} key={id}>
                    <input
                      type="radio"
                      name="sandbox-track"
                      checked={active}
                      onChange={() => select(id)}
                    />
                    <span className="sb-track-icon" aria-hidden="true">
                      <Icon size={20} />
                    </span>
                    <span className="sb-track-body">
                      <strong className="sb-track-title">{title}</strong>
                      <span className="sb-track-summary">{summary}</span>
                    </span>
                  </label>
                );
              })}
            </fieldset>

            <section className="sb-detail" aria-labelledby="workspace-overview">
              <div className="sb-detail-head">
                <h2 id="workspace-overview">{track.title}</h2>
                {selected === "developer" && (
                  <a href="/v3/api-docs" className="sb-inline-link">OpenAPI Spec →</a>
                )}
                {selected === "merchant" && (
                  <a href="/downloads/" className="sb-inline-link">Android Apps →</a>
                )}
                {selected === "restaurant" && (
                  <div className="sb-inline-links">
                    <a href="/merchant/waiter" className="sb-inline-link">Waiter View</a>
                    <a href="/kitchen" className="sb-inline-link">Kitchen Display</a>
                    <a href="/downloads/" className="sb-inline-link">Android APKs →</a>
                  </div>
                )}
              </div>
              <ul className="sb-highlights">
                {track.highlights.map(item => (
                  <li key={item}>{item}</li>
                ))}
              </ul>
              <div className="sb-modules" aria-label={`${track.title} modules`}>
                {sandboxPaths[selected].map(([label, href]) => (
                  <a key={href} href={href} className="sb-module-link">
                    {label}
                  </a>
                ))}
              </div>
            </section>
          </div>

          <aside className="sb-auth-col" aria-labelledby="workspace-access">
            <div className="sb-auth-card">
              {workspace ? (
                <div className="sb-ready">
                  <p className="sb-eyebrow">Workspace Provisioned</p>
                  <h2 id="workspace-access">Ready to launch</h2>
                  <p className="sb-ready-meta">
                    Signed in as <strong className="sb-mono">{workspace.username}</strong>
                  </p>
                  <div className="sb-ready-actions">
                    <a href={destinationHref} className="sb-cta sb-cta-link">
                      Open {destinationLabel}
                    </a>
                    {workspace.merchantCode && (
                      <a href={`/pay/m/${workspace.merchantCode}`} className="sb-secondary-btn">
                        Open Hosted Checkout
                      </a>
                    )}
                  </div>
                </div>
              ) : (
                <>
                  <div className="sb-tabs" role="tablist" aria-label="Authentication mode">
                    <button
                      type="button"
                      role="tab"
                      aria-selected={action === "register"}
                      className={`sb-tab${action === "register" ? " is-active" : ""}`}
                      onClick={() => { chooseAction("register"); setError(null); }}
                    >
                      Create Workspace
                    </button>
                    <button
                      type="button"
                      role="tab"
                      aria-selected={action === "login"}
                      className={`sb-tab${action === "login" ? " is-active" : ""}`}
                      onClick={() => { chooseAction("login"); setError(null); }}
                    >
                      Sign In
                    </button>
                  </div>

                  <div className="sb-auth-head">
                    <h2 id="workspace-access">
                      {action === "register" ? "Create a workspace" : "Sign in to workspace"}
                    </h2>
                    <p className="sb-auth-sub">
                      {action === "register"
                        ? `Instant access to ${track.title} with an isolated ledger.`
                        : "Enter your workspace credentials to resume."}
                    </p>
                  </div>

                  <form className="sb-form" onSubmit={submit}>
                    <label className="sb-field">
                      <span>Username</span>
                      <input
                        id="sb-username"
                        name="username"
                        placeholder="e.g. acme_ops"
                        autoCapitalize="none"
                        autoComplete="username"
                        minLength={3}
                        maxLength={32}
                        pattern="[A-Za-z0-9][A-Za-z0-9_\-]{2,31}"
                        required
                      />
                    </label>

                    <label className="sb-field">
                      <span>Password</span>
                      <input
                        id="sb-password"
                        name="password"
                        type="password"
                        placeholder={action === "register" ? "Minimum 12 characters" : "Enter password"}
                        autoComplete={action === "register" ? "new-password" : "current-password"}
                        minLength={12}
                        maxLength={72}
                        required
                      />
                    </label>

                    {error && (
                      <p role="alert" className="sb-error">
                        {error}
                      </p>
                    )}

                    <button className="sb-cta" type="submit" disabled={busy}>
                      {busy
                        ? "Authenticating…"
                        : action === "register"
                          ? `Launch ${track.shortTitle}`
                          : `Sign In to ${track.shortTitle}`}
                    </button>
                  </form>

                  <div className="sb-auth-footer">
                    <a href={track.href} className="sb-resume-link">
                      Already signed in? Open {track.title} →
                    </a>
                  </div>
                </>
              )}
            </div>
          </aside>
        </div>
      </main>

      <footer className="sb-footer">
        <div className="sb-footer-inner">
          <span>Sandbox environment · Simulated settlement rails · Do not submit live card or customer credentials.</span>
          <div className="sb-inline-links">
            <a href="/downloads/">Android Apps</a>
            <a href="/v3/api-docs">OpenAPI</a>
          </div>
        </div>
      </footer>
    </div>
  );
}
