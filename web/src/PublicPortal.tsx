import { useState } from "react";
import { config } from "./config";
import { resolveReceiptOrPaymentPath } from "./shellNav";
import {
  IconCreditCard,
  IconKey,
  IconMonitor,
  IconQrCode,
  IconReceipt,
  IconSmartphone,
  IconUtensils,
  IconWallet,
} from "./ui/Icons";
import "./public-portal.css";

const businessTracks = [
  {
    href: "/merchant",
    title: "POS-Only Store",
    detail: "In-store payments, Shop QR, pay code, POS register & payouts.",
    Icon: IconMonitor,
  },
  {
    href: "/restaurant-manager/apply",
    title: "Restaurant",
    detail: "Tables, waiter ordering, kitchen display & branch setup.",
    Icon: IconUtensils,
  },
  {
    href: "/developer",
    title: "API / Online Merchant",
    detail: "Checkout API keys, webhooks, domain proof & store plugins.",
    Icon: IconKey,
  },
];

const acceptedMethods = [
  { label: "Mobile Money", Icon: IconSmartphone },
  { label: "Cards", Icon: IconCreditCard },
  { label: "GhQR", Icon: IconQrCode },
  { label: "Wallet", Icon: IconWallet },
];

export function PublicPortal({
  signedInName = null,
  isOps = false,
}: {
  signedInName?: string | null;
  isOps?: boolean;
}) {
  const [lookupTab, setLookupTab] = useState<"merchant" | "receipt">("merchant");
  const [lookupKind, setLookupKind] = useState<"payment" | "receipt">("payment");
  const [lookupInput, setLookupInput] = useState("");
  const [merchantCode, setMerchantCode] = useState("");
  const [formError, setFormError] = useState<string | null>(null);

  function handleMerchantSubmit(e: React.FormEvent) {
    e.preventDefault();
    const cleaned = merchantCode.trim();
    if (!/^[0-9]{6}$/.test(cleaned)) {
      setFormError("Enter the 6-digit merchant code shared by the business.");
      return;
    }
    setFormError(null);
    window.location.assign("/pay/m/" + cleaned);
  }

  function handleLookupSubmit(e: React.FormEvent) {
    e.preventDefault();
    const target = resolveReceiptOrPaymentPath(lookupInput, lookupKind);
    if (!target) {
      setFormError(
        lookupKind === "receipt"
          ? "Enter a valid receipt code or paste the shared receipt link."
          : "Enter a valid payment reference (for example, EP-12345) or paste the checkout link.",
      );
      return;
    }
    setFormError(null);
    window.location.assign(target);
  }

  return (
    <div className="portal-page">
      <main className="portal-home">
        <div className="portal-intro">
          <p className="portal-kicker">{config.brandName}</p>
          <h1>Simple payments for customers and businesses</h1>
          <p>Pay a merchant, check a receipt, or choose the setup built for your account.</p>
        </div>

        <div className="portal-home-grid">
          <section id="pay" className="portal-panel" aria-labelledby="pay-heading">
            <div className="portal-panel-head">
              <p className="portal-kicker">Quick payment &amp; lookup</p>
              <div className="segmented" role="tablist" aria-label="Payment or receipt lookup">
                <button
                  type="button"
                  role="tab"
                  aria-selected={lookupTab === "merchant"}
                  className={lookupTab === "merchant" ? "active" : undefined}
                  onClick={() => { setLookupTab("merchant"); setFormError(null); }}
                >
                  Pay merchant
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={lookupTab === "receipt"}
                  className={lookupTab === "receipt" ? "active" : undefined}
                  onClick={() => { setLookupTab("receipt"); setFormError(null); }}
                >
                  Receipt / Ref
                </button>
              </div>
            </div>

            {lookupTab === "merchant" ? (
              <>
                <h2 id="pay-heading">Pay a merchant</h2>
                <p className="portal-muted">Choose mobile money, card, GhQR, or wallet on the next step.</p>
                <form onSubmit={handleMerchantSubmit} noValidate>
                  <label htmlFor="portal-merchant-code">Merchant code</label>
                  <input
                    id="portal-merchant-code"
                    name="code"
                    className="mono"
                    inputMode="numeric"
                    autoComplete="off"
                    maxLength={6}
                    placeholder="123456"
                    value={merchantCode}
                    onChange={(e) => {
                      setMerchantCode(e.target.value.replace(/\D/g, "").slice(0, 6));
                      if (formError) setFormError(null);
                    }}
                    aria-describedby={formError ? "merchant-code-error" : "merchant-code-help"}
                    aria-invalid={Boolean(formError)}
                    required
                  />
                  {formError ? (
                    <p id="merchant-code-error" className="notice error portal-form-error" role="alert">{formError}</p>
                  ) : (
                    <p id="merchant-code-help" className="portal-hint">Enter the six-digit code shared by the business.</p>
                  )}
                  <button type="submit" className="portal-pay">
                    <IconQrCode size={17} aria-hidden="true" />
                    Continue to payment
                  </button>
                </form>
              </>
            ) : (
              <>
                <h2 id="pay-heading">Open a payment or receipt</h2>
                <p className="portal-muted">Check payment status or view a receipt shared with you.</p>
                <form onSubmit={handleLookupSubmit} noValidate>
                  <div className="portal-kind-row" role="radiogroup" aria-label="Lookup type">
                    <label className="choice">
                      <input
                        type="radio"
                        name="lookupKind"
                        checked={lookupKind === "payment"}
                        onChange={() => { setLookupKind("payment"); setFormError(null); }}
                      />
                      Payment reference
                    </label>
                    <label className="choice">
                      <input
                        type="radio"
                        name="lookupKind"
                        checked={lookupKind === "receipt"}
                        onChange={() => { setLookupKind("receipt"); setFormError(null); }}
                      />
                      Shared receipt
                    </label>
                  </div>
                  <label htmlFor="portal-lookup-code">
                    {lookupKind === "receipt" ? "Receipt code or link" : "Payment reference or link"}
                  </label>
                  <input
                    id="portal-lookup-code"
                    name="lookup"
                    className="mono"
                    autoComplete="off"
                    placeholder={lookupKind === "receipt" ? "Paste receipt code or link" : "EP-123456"}
                    value={lookupInput}
                    onChange={(e) => {
                      setLookupInput(e.target.value);
                      if (formError) setFormError(null);
                    }}
                    aria-describedby={formError ? "lookup-code-error" : undefined}
                    aria-invalid={Boolean(formError)}
                    required
                  />
                  {formError && <p id="lookup-code-error" className="notice error portal-form-error" role="alert">{formError}</p>}
                  <button type="submit" className="portal-pay">
                    <IconReceipt size={17} aria-hidden="true" />
                    {lookupKind === "receipt" ? "View receipt" : "Open payment"}
                  </button>
                </form>
              </>
            )}

            <div className="portal-methods">
              <p id="portal-methods-heading" className="portal-methods-label">Accepted payment methods</p>
              <ul className="portal-methods-list" role="list" aria-labelledby="portal-methods-heading">
                {acceptedMethods.map(({ label, Icon }) => (
                  <li key={label} className="portal-method-pill">
                    <Icon size={14} aria-hidden="true" />
                    <span>{label}</span>
                  </li>
                ))}
              </ul>
            </div>
          </section>

          <section className="portal-panel" aria-labelledby="portal-tools">
            <p className="portal-kicker">Get started</p>
            <h2 id="portal-tools">Choose your setup</h2>

            <div className="portal-track-group">
              <p id="portal-business-tracks" className="portal-group-label">For businesses</p>
              <ul className="portal-workspaces" aria-labelledby="portal-business-tracks">
                {businessTracks.map(({ href, title, detail, Icon }) => (
                  <li key={href}>
                    <a href={href}>
                      <span className="portal-workspace-icon" aria-hidden="true"><Icon size={19} /></span>
                      <span><strong>{title}</strong><span>{detail}</span></span>
                      <span className="portal-arrow" aria-hidden="true">›</span>
                    </a>
                  </li>
                ))}
              </ul>
            </div>

            <div className="portal-track-group">
              <p id="portal-customer-tracks" className="portal-group-label portal-group-gap">For customers</p>
              <ul className="portal-workspaces" aria-labelledby="portal-customer-tracks">
                <li>
                  <a href="/app">
                    <span className="portal-workspace-icon portal-workspace-icon-wallet" aria-hidden="true"><IconWallet size={19} /></span>
                    <span><strong>Customer Wallet</strong><span>Send money, pay businesses, and view your activity.</span></span>
                    <span className="portal-arrow" aria-hidden="true">›</span>
                  </a>
                </li>
              </ul>
            </div>

            <div className="portal-auth-row">
              {signedInName ? (
                <span className="portal-muted small">
                  Signed in as <strong>{signedInName}</strong>.{" "}
                  <a href={isOps ? "/ops" : "/app"}>Open workspace</a>
                </span>
              ) : (
                <a className="portal-signin-link" href="/login">Already have an account? Sign in</a>
              )}
            </div>
          </section>
        </div>
      </main>

      <footer className="portal-footer" aria-label="Support links">
        <a href="/help">Help centre &amp; service status</a>
      </footer>
    </div>
  );
}
