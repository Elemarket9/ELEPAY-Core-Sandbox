import { sandboxPaths, sandboxTarget } from "./sandboxNavigation";
import { useState } from "react";
import type { FormEvent } from "react";
import { BrandMark, IconChefHat, IconKey, IconMonitor, IconWallet } from "./ui/Icons";
import { sandboxPasswordAccess } from "./auth";
import "./sandbox-home.css";

const tracks = [
  { id: "customer", title: "Customer", summary: "Explore the wallet and merchant checkout.", href: "/app", icon: IconWallet,
    steps: ["Open your sandbox wallet.", "Try checkout with your own demo shop.", "Use only dummy data. Never enter a real card or mobile-money number."] },
  { id: "merchant", title: "Merchant", summary: "Explore payment links, sales and refunds.", href: "/merchant", icon: IconMonitor,
    steps: ["Open your pre-created demo shop in Merchant.", "Create a test payment link from a sandbox workspace.", "Check the sale and refund states without moving real funds."] },
  { id: "restaurant", title: "Restaurant", summary: "Follow an order from POS to the kitchen.", href: "/merchant", icon: IconChefHat,
    steps: ["Use the demo branch, table and menu in your own sandbox shop.", "Send a dummy order to the kitchen and mark it ready.", "Return to the register and check the order and test receipt."] },
  { id: "developer", title: "Developer", summary: "Explore the API and test event workflows.", href: "/developer", icon: IconKey,
    steps: ["Open the API reference to explore available operations.", "Use your own sandbox workspace for test keys and webhooks.", "Avoid real payment data and use an HTTPS endpoint you control."] },
] as const;

export function SandboxHome() {
  const requested = sandboxTarget(new URLSearchParams(window.location.search).get("open"));
  const [selected, select] = useState<(typeof tracks)[number]["id"]>(requested?.track ?? "customer");
  const [action, chooseAction] = useState<"register" | "login">("register");
  const [busy, setBusy] = useState(false);
  const [username, setUsername] = useState("");
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [formNotice, setFormNotice] = useState("");
  const [workspace, setWorkspace] = useState<{ username: string; merchantCode?: string } | null>(null);
  const [error, setError] = useState<string | null>(null);
  const track = tracks.find(item => item.id === selected)!;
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
    <header className="sb-top"><a href="/" className="sb-brand"><BrandMark size={27} /> ELEPAY <span>CORE</span></a><span className="sb-pill">PUBLIC SANDBOX</span></header>
    <main className="sb-main">
      <div className="sb-hero">
        <p className="sb-kicker">ELEPAY Core test workspace</p>
        <h1>Choose what to test.</h1>
        <p className="sb-intro">Try payments, run a restaurant order, or connect your app. All you need is a sandbox username and password.</p>
        <div className="sb-safety"><strong>Test funds only</strong><span>No live payments, real card details, email or OTP.</span></div>
      </div>
      <fieldset className="sb-grid"><legend className="sb-sr">Choose a workflow</legend>
        {tracks.map(({ id, title, summary, icon: Icon }) => <label className="sb-tile" key={id}>
          <input className="sb-sr" type="radio" name="sandbox-track" checked={selected === id} onChange={() => select(id)} />
          <span className="sb-icon" aria-hidden="true"><Icon size={22} /></span>
          <span className="sb-indicator" aria-hidden="true" />
          <strong>{title}</strong><span className="sb-tile-summary">{summary}</span>
        </label>)}
      </fieldset>
      <div className="sb-preview">
        <section className="sb-card" aria-labelledby="sandbox-guide">
          <p className="sb-kicker">Your test run</p>
          <h2 id="sandbox-guide">{track.title} sandbox</h2>
          <ol>{track.steps.map(step => <li key={step}>{step}</li>)}</ol>
          <ul className="sb-guide-links">
            {selected === "developer" && <>
              <li><a href="/v3/api-docs">Open API reference <span className="sb-link-format">JSON</span></a></li>
              <li><a href="https://github.com/Elemarket9/ELEPAY-Core-Sandbox/blob/sandbox/kitchen-account-scope/docs/sandbox-web-developers.md">Developer guide and test payment fixtures</a></li>
            </>}
            {selected === "restaurant" && <>
              <li><a href="/merchant/waiter">Open waiter workspace</a></li>
              <li><a href="/kitchen">Open kitchen display</a></li>
            </>}
            <li><a href={track.href}>Open workspace if already signed in</a></li>
          </ul>
        </section>
        <section className="sb-card" aria-labelledby="sandbox-access">
          <p className="sb-kicker">Test account</p>
          {workspace ? <>
            <h2 id="sandbox-access">Your test workspace is ready</h2>
            <p>Signed in as <strong>{workspace.username}</strong>.</p>
            <p><a href={requested?.track === selected ? requested.href : track.href}>Open {requested?.track === selected ? requested.label : track.title}</a></p>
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
            <button className="sb-cta" type="submit" disabled={busy}>{busy ? "Please wait…" : (action === "register" ? "Create account and open " : "Sign in and open ") + track.title}</button>
            {action === "register" && <button className="sb-generate" type="button" onClick={fillTestCredentials} disabled={busy}>Generate test credentials</button>}
          </form>
          <button type="button" className="sb-switch" onClick={switchMode} disabled={busy}>
            {action === "register" ? "Already have a sandbox account? Sign in" : "New here? Create an account"}
          </button>
          </>}
        </section>
      </div>
      <section className="sb-card sb-directory" aria-labelledby="sandbox-directory">
        <h2 id="sandbox-directory">{track.title} browser tools</h2>
        <p className="muted">Open a tool on this device. No app installation required.</p>
        <ul>{sandboxPaths[selected].map(([label,href])=><li key={href}><a href={href}>{label}</a></li>)}</ul>
        <p className="sb-foot">Airtime, bills, cards, savings, lending and physical hardware tests are not part of this public browser release.</p>
      </section>
      <p className="sb-foot"><strong>Test data only.</strong> No live payments. Do not enter real customer, staff or payment details.</p>
    </main>
  </div>;
}
