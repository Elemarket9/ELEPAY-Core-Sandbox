import { sandboxPaths, sandboxTarget } from "./sandboxNavigation";
import { useState } from "react";
import type { FormEvent } from "react";
import { BrandMark, IconCreditCard, IconArrowLeftRight, IconUtensils, IconCheckCircle, IconReceipt, IconKey } from "./ui/Icons";
import { sandboxPasswordAccess } from "./auth";
import { SandboxShowcase } from "./SandboxShowcase";
import "./sandbox-home.css";

const tracks = [
  { id: "customer", title: "Customer", summary: "Explore the wallet and merchant checkout.",
    steps: ["Open your sandbox wallet.", "Try checkout with your own demo shop.", "Use only dummy data. Never enter a real card or mobile-money number."] },
  { id: "merchant", title: "Merchant", summary: "Explore payment links, sales and refunds.",
    steps: ["Open your pre-created demo shop in Merchant.", "Create a test payment link from a sandbox workspace.", "Check the sale and refund states without moving real funds."] },
  { id: "restaurant", title: "Restaurant", summary: "Follow an order from POS to the kitchen.",
    steps: ["Open the waiter workspace as the owner and choose Create test waiter.", "Open the waiter in a new tab. Open the kitchen display from your owner tab and start the screen.", "Send a demo order, mark it ready in the kitchen, then close the sale at the POS register."] },
  { id: "developer", title: "Developer", summary: "Explore the API and test event workflows.",
    steps: ["Open the API reference to explore available operations.", "Use your own sandbox workspace for test keys and webhooks.", "Avoid real payment data and use an HTTPS endpoint you control."] },
] as const;

function LinkArrow({ diagonal = false }: { diagonal?: boolean }) {
  return <svg aria-hidden="true" width="14" height="14" viewBox="0 0 16 16" fill="none" stroke="currentColor" strokeWidth="1.5" strokeLinecap="round" strokeLinejoin="round">
    <path d={diagonal ? "M4 12 12 4M6 4h6v6" : "M3 8h10m-4-4 4 4-4 4"} />
  </svg>;
}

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

  return <div className="sb-wrap ep-landing">
    <header className="sb-top ep-header">
      <a href="/" className="sb-brand" aria-label="ELEPAY Core home"><BrandMark size={30} /> ELEPAY <span>CORE</span></a>
      <nav aria-label="Main navigation" className="ep-nav">
        <a href="#about-elepay-core">Platform</a>
        <a href="#elepay-readme">README</a>
        <a href="#product-tour">Product tour</a>
        <a href="#developer-resources">Developers</a>
      </nav>
      <a href="#sandbox-testing" className="ep-header-cta">Open sandbox <LinkArrow diagonal /></a>
    </header>
    <main className="sb-main">
      <section className="ep-hero" aria-labelledby="elepay-overview">
        <div className="ep-hero-copy">
          <p className="ep-eyebrow"><span /> PAYMENT INFRASTRUCTURE · GHANA</p>
          <h1 id="elepay-overview">Payments and merchant operations, <em>connected.</em></h1>
          <p className="ep-lead">Accept mobile money and cards, run in-person sales, and reconcile what each seller is owed. All with one Ghana-built payment gateway.</p>
          <div className="ep-actions">
            <a href="#sandbox-testing" className="ep-primary">Explore the sandbox <LinkArrow /></a>
            <a href="#elepay-readme" className="ep-secondary">Read about ELEPAY <LinkArrow /></a>
          </div>
          <p className="ep-test-note">Public test environment. No real money moves.</p>
        </div>
        <div className="ep-hero-art" aria-label="Illustration of a checkout and settlement">
          <div className="ep-board">
            <div className="ep-board-head">
              <div><BrandMark size={27} /><span><strong>Payment activity</strong><small>Merchant workspace</small></span></div>
              <span className="ep-board-mode">TEST DATA</span>
            </div>
            <div className="ep-board-main">
              <div><span>Checkout total</span><strong>GH₵120.00</strong></div>
              <span className="ep-status"><IconCheckCircle size={15} /> Payment received</span>
            </div>
            <div className="ep-board-item"><IconCreditCard size={19} /><div><strong>Mobile money checkout</strong><small>Order #1042</small></div><b>GH₵120.00</b></div>
            <div className="ep-board-item"><IconReceipt size={19} /><div><strong>Digital receipt</strong><small>Linked to the same order</small></div><b>Issued</b></div>
          </div>
          <div className="ep-settlement">
            <div><span className="ep-settlement-icon"><IconArrowLeftRight size={17} /></span><strong>Split settlement</strong></div>
            <div className="ep-settlement-bar" aria-hidden="true"><span /><span /></div>
            <dl><div><dt>Seller</dt><dd>GH₵100.00</dd></div><div><dt>Delivery</dt><dd>GH₵20.00</dd></div></dl>
          </div>
        </div>
      </section>
      <section className="ep-platform" id="about-elepay-core" aria-labelledby="sb-about-title">
        <div className="ep-section-intro">
          <p className="sb-kicker">The platform</p>
          <h2 id="sb-about-title">One gateway, from checkout to settlement.</h2>
        </div>
        <div className="ep-platform-grid">
          <article><IconCreditCard size={23} /><h3>Accept payments</h3><p>Collect mobile money and card payments at checkout or through a payment link.</p></article>
          <article><IconUtensils size={23} /><h3>Run in-person sales</h3><p>Connect the register, waiter and kitchen display so the same order follows every step.</p></article>
          <article><IconArrowLeftRight size={23} /><h3>Track the money</h3><p>See refunds, wallet activity and split settlements without losing track of the original sale.</p></article>
        </div>
      </section>
      <section className="ep-readme" id="elepay-readme" aria-labelledby="ep-readme-title">
        <div className="ep-section-intro">
          <p className="sb-kicker">ELEPAY Core README</p>
          <h2 id="ep-readme-title">What ELEPAY Core does</h2>
          <p>ELEPAY Core is a Ghana-built payment gateway and merchant platform for businesses, marketplaces, restaurants and developers. It joins online checkout and in-person sales to the records businesses use to reconcile payments.</p>
        </div>
        <dl className="ep-readme-list">
          <div><dt>Payments</dt><dd>Create payment links, test card and mobile money checkout, and follow a payment through to its receipt or refund.</dd></div>
          <div><dt>Merchant operations</dt><dd>Explore orders, inventory, invoices and payouts. Marketplaces can test how one checkout is split across sellers and delivery.</dd></div>
          <div><dt>Restaurants and wallets</dt><dd>Send an order from the waiter to the kitchen and close it at the register. Use the wallet to try a transfer between test accounts.</dd></div>
          <div><dt>Sandbox access</dt><dd>Choose a workflow and create a test account to get a demo workspace. No app download, email or OTP is required. Use fictional data; the sandbox moves no real money.</dd></div>
        </dl>
      </section>
      <section className="ep-tour" id="product-tour" aria-labelledby="ep-tour-title">
        <div className="ep-section-intro">
          <p className="sb-kicker">Product tour</p>
          <h2 id="ep-tour-title">See how it works.</h2>
          <p>Explore four example workflows before running your own test.</p>
        </div>
        <SandboxShowcase onSelect={href => { if (!busy) selectFeature(href); }} />
      </section>

      <section className="sb-card sb-testing" aria-labelledby="sandbox-testing">
        <p className="sb-kicker">Public sandbox</p>
        <h2 id="sandbox-testing">Try ELEPAY in your browser</h2>
        <p className="sb-form-intro" id="sandbox-test-note">Start with a common task, or choose any workflow below. Use test data only.</p>
        <div className="ep-starter-paths" aria-label="Suggested first tests">
          <a href="#sandbox-testing" onClick={() => { if (!busy) selectFeature(sandboxPaths.merchant[0][1]); }}>
            <IconCreditCard size={21} /><span><strong>Run a test checkout</strong><small>Try a card or mobile money payment.</small></span><LinkArrow />
          </a>
          <a href="#sandbox-testing" onClick={() => { if (!busy) selectFeature(sandboxPaths.developer[0][1]); }}>
            <IconKey size={21} /><span><strong>Make your first API call</strong><small>Open the API explorer and test tools.</small></span><LinkArrow />
          </a>
        </div>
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
              <li><a href="#developer-quickstart">Developer guide and test payment fixtures</a></li>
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
      <section className="ep-developers" id="developer-resources" aria-labelledby="ep-dev-title">
        <IconKey size={24} />
        <div><p className="sb-kicker">For developers</p><h2 id="ep-dev-title">Build your first integration.</h2>
          <p>Use the public API schema for supported endpoints and the quickstart below to run a first test.</p></div>
        <div className="ep-doc-links">
          <a href="/v3/api-docs">OpenAPI schema <LinkArrow diagonal /></a>
        </div>
        <div className="ep-quickstart" id="developer-quickstart">
          <h3>Quickstart and test fixtures</h3>
          <ol>
            <li>Choose <strong>API explorer</strong> under Testing features, then create or sign in to a sandbox account.</li>
            <li>Use <strong>Test keys</strong> in your developer workspace if the endpoint requires credentials. Keep secret test keys on your server.</li>
            <li>Choose <strong>Collect a test payment</strong> to create a checkout link. Open it in a new tab and try a success and decline, using a fresh checkout link for each scenario.</li>
          </ol>
          <dl className="ep-readme-list">
            <div><dt>Test card</dt><dd>Select <strong>Approve test card ending 4242</strong> or <strong>Decline test card ending 0002</strong> on the hosted test page.</dd></div>
            <div><dt>Test mobile money</dt><dd>Choose MTN MoMo. Use <code>0240000000</code> for success and <code>0240000001</code> for decline. No real MoMo prompt is sent.</dd></div>
          </dl>
        </div>
      </section>
      <footer className="ep-footer">
        <a href="/" className="sb-brand"><BrandMark size={24} /> ELEPAY <span>CORE</span></a>
        <p>Public sandbox. Never enter real customer or payment details.</p>
        <a href="#elepay-readme">ELEPAY README <LinkArrow /></a>
      </footer>
    </main>
  </div>;
}
