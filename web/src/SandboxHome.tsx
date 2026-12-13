import { sandboxPaths, sandboxTarget } from "./sandboxNavigation";
import { useState } from "react";
import type { FormEvent } from "react";
import { BrandMark } from "./ui/Icons";
import { sandboxPasswordAccess } from "./auth";
import { SandboxShowcase } from "./SandboxShowcase";
import "./sandbox-home.css";

const tracks = [
  { id: "customer", title: "Customer", summary: "Explore the wallet and merchant checkout.",
    steps: ["Open your sandbox wallet.", "Try checkout with your own demo shop.", "Use only dummy data. Never enter a real card or mobile-money number."] },
  { id: "merchant", title: "Merchant", summary: "Explore payment links, sales and refunds.",
    steps: ["Open your pre-created demo shop in Merchant.", "Create a test payment link from a sandbox workspace.", "Check the sale and refund states without moving real funds."] },
  { id: "restaurant", title: "Restaurant", summary: "Follow an order from POS to the kitchen.",
    steps: ["Use the demo branch, table and menu in your own sandbox shop.", "Send a dummy order to the kitchen and mark it ready.", "Return to the register and check the order and test receipt."] },
  { id: "developer", title: "Developer", summary: "Explore the API and test event workflows.",
    steps: ["Open the API reference to explore available operations.", "Use your own sandbox workspace for test keys and webhooks.", "Avoid real payment data and use an HTTPS endpoint you control."] },
] as const;

export function SandboxHome() {
  const requested = sandboxTarget(new URLSearchParams(window.location.search).get("open"));
  const [feature, selectFeature] = useState(requested?.href ?? "");
  const [action, chooseAction] = useState<"register" | "login">("register");
  const [busy, setBusy] = useState(false);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [formNotice, setFormNotice] = useState("");
  const [workspace, setWorkspace] = useState<{ username: string; merchantCode?: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const target = sandboxTarget(feature);
  const selected = target?.track;
  const track = tracks.find(item => item.id === selected) ?? tracks[0];
  function fillTestCredentials() {
    const bytes = crypto.getRandomValues(new Uint8Array(18));
    const hex = Array.from(bytes, byte => byte.toString(16).padStart(2, "0")).join("");
    setUsername("tester-" + hex.slice(0, 10));
    setPassword(hex.slice(10));
    setShowPassword(false);
    setError(null);
    setFormNotice("Test credentials filled in. Save them if you want to sign in again.");
  }

  function switchMode() {
    chooseAction(action === "register" ? "login" : "register");
    setPassword("");
    setShowPassword(false);
    setFormNotice("");
    setError(null);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (busy) return;
    setBusy(true);
    setError(null);
    const values = new FormData(event.currentTarget);
    try {
      setWorkspace(await sandboxPasswordAccess(action, String(values.get("username") || ""), String(values.get("password") || "")));
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not sign in. Try again.");
    } finally {
      setBusy(false);
    }
  }

  return <div className="sb-wrap">
    <header className="sb-top"><a href="/" className="sb-brand"><BrandMark size={27} /> ELEPAY <span>CORE</span></a><a href="#sandbox-testing" className="sb-pill">Try the sandbox</a></header>
    <main className="sb-main">
      <section className="sb-hero sb-visual-hero" aria-labelledby="elepay-overview">
        <div className="sb-visual-intro">
          <p className="sb-kicker">Payment gateway · Ghana</p>
          <h1 id="elepay-overview">From the sale to the books.</h1>
          <p className="sb-intro">ELEPAY Core connects checkout, wallets, and business tools. Take payments, run a register, and reconcile sales in one place.</p>
          <div className="sb-visual-actions">
            <a href="#sandbox-testing" className="sb-hero-action">Explore testing features <span aria-hidden="true">↓</span></a>
            <a className="sb-readme-link" href="#about-elepay-core">About ELEPAY Core</a>
          </div>
        </div>
        <SandboxShowcase onSelect={href => { if (!busy) selectFeature(href); }} />
      </section>

      <section className="sb-card sb-testing" aria-labelledby="sandbox-testing">
        <p className="sb-kicker">Public sandbox</p>
        <h2 id="sandbox-testing">Try ELEPAY in your browser</h2>
        <p className="sb-form-intro" id="sandbox-test-note">Pick a workflow. Use test data only; no real payments or app install.</p>
        <label htmlFor="sb-feature">Testing features</label>
        <select id="sb-feature" value={feature} disabled={busy} aria-describedby="sandbox-test-note" aria-controls="sb-test-panel" onChange={e => selectFeature(e.target.value)}>
          <option value="">Choose a feature to test</option>
          {tracks.map(({ id, title }) => <optgroup key={id} label={title}>
            {sandboxPaths[id].map(([label, href]) => <option key={href} value={href}>{label}</option>)}
            {id === "merchant" && <option value="/merchant">Merchant overview</option>}
            {id === "developer" && <option value="/developer">Developer workspace</option>}
          </optgroup>)}
        </select>
      </section>
      <div id="sb-test-panel" className={target ? "sb-preview" : undefined}>
      {target && <>
        <section className="sb-card" aria-labelledby="sandbox-guide">
          <p className="sb-kicker">Your test run</p>
          <h2 id="sandbox-guide">{target.label}</h2>
          <p className="sb-form-intro">{track.summary}</p>
          <ol>{track.steps.map(step => <li key={step}>{step}</li>)}</ol>
          <ul className="sb-guide-links">
            {selected === "developer" && <>
              {target.href !== "/v3/api-docs" && <li><a href="/v3/api-docs">Open API reference <span className="sb-link-format">JSON</span></a></li>}
              <li><a href="https://github.com/Elemarket9/ELEPAY-Core-Sandbox/blob/sandbox/kitchen-account-scope/docs/sandbox-web-developers.md">Developer guide and test payment fixtures</a></li>
            </>}
            {selected === "restaurant" && <>
              {target.href !== "/merchant/waiter" && <li><a href="/merchant/waiter">Open waiter workspace</a></li>}
              {target.href !== "/kitchen" && <li><a href="/kitchen">Open kitchen display</a></li>}
            </>}
            <li><a href={target.href}>Open {target.label}{target.href === "/v3/api-docs" ? "" : " if already signed in"}</a></li>
          </ul>
        </section>
        <section className="sb-card" aria-labelledby="sandbox-access">
          <p className="sb-kicker">Test account</p>
          {workspace ? <>
            <h2 id="sandbox-access">Your test workspace is ready</h2>
            <p>Signed in as <strong>{workspace.username}</strong>.</p>
            <p><a href={target.href}>Open {target.label}</a></p>
            {workspace.merchantCode && <p><a href={`/pay/m/${workspace.merchantCode}`}>Open your demo checkout</a></p>}
          </> : <>
          <h2 id="sandbox-access">{action === "register" ? "Create your sandbox account" : "Sign in to the sandbox"}</h2>
          <p className="sb-form-intro">{action === "register"
            ? "Make a new test account. No email, phone, or verification code."
            : "Use the username and password you chose for this sandbox."}</p>
          <form onSubmit={submit} aria-busy={busy}>
            <div className="sb-field">
              <label htmlFor="sb-username">Username</label>
              <input id="sb-username" name="username" value={username} onChange={e => setUsername(e.target.value)}
                aria-describedby="sb-username-hint" autoCapitalize="none" autoComplete="username"
                minLength={3} maxLength={32} pattern="[A-Za-z0-9][A-Za-z0-9_\-]{2,31}" required />
              <p className="sb-hint" id="sb-username-hint">3–32 characters. Start with a letter or number; dashes and underscores are OK.</p>
            </div>
            <div className="sb-field">
              <label htmlFor="sb-password">Password</label>
              <div className="sb-password">
                <input id="sb-password" name="password" value={password} onChange={e => setPassword(e.target.value)}
                  aria-describedby="sb-password-hint" type={showPassword ? "text" : "password"}
                  autoComplete={action === "register" ? "new-password" : "current-password"}
                  minLength={12} maxLength={72} required />
                <button className="sb-password-toggle" type="button" onClick={() => setShowPassword(v => !v)}
                  aria-label={showPassword ? "Hide password" : "Show password"}>{showPassword ? "Hide" : "Show"}</button>
              </div>
              <p className="sb-hint" id="sb-password-hint">At least 12 characters. Use a password only for this sandbox.</p>
            </div>
            {formNotice && <p role="status" className="sb-hint sb-form-status">{formNotice}</p>}
            {error && <p role="alert" className="sb-error">{error}</p>}
            <button className="sb-cta" type="submit" disabled={busy}>{busy ? "Please wait…" : action === "register" ? "Create test account" : "Sign in"}</button>
            {action === "register" && <button className="sb-generate" type="button" onClick={fillTestCredentials} disabled={busy}>Generate test credentials</button>}
          </form>
          <button type="button" className="sb-switch" onClick={switchMode} disabled={busy}>
            {action === "register" ? "Already have a sandbox account? Sign in" : "New here? Create an account"}
          </button>
          </>}
        </section>
      </>}
      </div>
      <section className="sb-about" id="about-elepay-core" aria-labelledby="sb-about-title">
        <h2 id="sb-about-title">About ELEPAY Core</h2>
        <p>ELEPAY Core is a Ghana-built payment gateway for merchants, marketplaces and developers. It connects payments to the work that comes before and after a sale.</p>
        <details>
          <summary>What can I test?</summary>
          <dl className="sb-overview">
            <div><dt>Customers</dt><dd>Pay merchants, send wallet money and view statements.</dd></div>
            <div><dt>Businesses</dt><dd>Collect payments, split orders across sellers and manage refunds, settlements and payouts.</dd></div>
            <div><dt>Restaurants</dt><dd>Send orders from waiter or register to the kitchen display, then close the sale.</dd></div>
            <div><dt>Developers</dt><dd>Explore checkout APIs, test keys and webhook deliveries.</dd></div>
          </dl>
          <p className="sb-foot">Airtime, bills, physical cards, savings, lending and hardware aren’t part of the public browser test.</p>
        </details>
        <a className="sb-readme-link" href="https://github.com/Elemarket9/ELEPAY-Core-Sandbox/blob/sandbox/kitchen-account-scope/README.md">Read the full ELEPAY Core README <span aria-hidden="true">↗</span></a>
      </section>
      <p className="sb-foot"><strong>Test data only.</strong> No live payments. Do not enter real customer, staff or payment details.</p>
    </main>
  </div>;
}
