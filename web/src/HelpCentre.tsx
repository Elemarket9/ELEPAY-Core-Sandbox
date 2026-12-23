import { useEffect, useState, type FormEvent } from "react";
import { api } from "./api";
import { config } from "./config";

export interface Article { audience: string; question: string; answer: string }
export interface ServiceStatus { kind: string; network: string | null; state: string }
export interface FormattedServiceStatus { key: string; label: string; state: string }
interface StaffArticle extends Article { id: string; published: boolean; updatedBy: string; updatedAt: string }

const AUDIENCES: Record<string, string> = { payer: "Paying with ELEPAY", merchant: "Businesses", developer: "Developers" };
const KINDS: Record<string, string> = { momo: "Mobile money", card: "Cards", ghqr: "GhQR" };
const STATES: Record<string, [string, string]> = {
  working: ["Working", "active"], disrupted: ["Having problems", "pending"], unavailable: ["Not available", "failed"],
};
const STATE_SEVERITY: Record<string, number> = { working: 0, disrupted: 1, unavailable: 2 };
const INTERNAL_ADAPTER_PATTERN = /^(?:demo|mock|stub|sandbox|fake|test)(?:[-_][a-z0-9]+)*$/i;

const QUICK_GUIDES: Array<{ title: string; body: string; href?: string; linkLabel?: string }> = [
  {
    title: "Pay using a 6-digit merchant code",
    body: "Open the home page, enter the 6-digit code shared by the business under Pay merchant, and choose Mobile Money, Card, GhQR, or Wallet on the checkout screen.",
    href: "/#pay",
    linkLabel: "Go to Pay merchant",
  },
  {
    title: "Open a payment status or shared receipt",
    body: "Switch to Receipt / Ref on the home page and enter your payment reference (for example, EP-12345) or paste the receipt link sent by the business.",
    href: "/#pay",
    linkLabel: "Look up a receipt",
  },
  {
    title: "Choose the right business setup",
    body: "Use POS-Only Store for in-store Shop QR, pay codes, and cashiers; Restaurant for tables, waiter ordering, and kitchen displays; or API / Online Merchant for checkout keys and webhooks.",
    href: "/",
    linkLabel: "Compare setup options",
  },
  {
    title: "Keep your account safe",
    body: "Sign-in always asks for both an email code and an SMS code. Never share your PIN, verification codes, or password with anyone, including someone claiming to be support.",
  },
];

/** Articles containing every word typed. */
export function searchArticles<T extends Article>(articles: T[], query: string): T[] {
  const words = query.toLowerCase().split(/\s+/).filter(Boolean);
  return articles.filter((a) => words.every((w) => `${a.question} ${a.answer}`.toLowerCase().includes(w)));
}

/** Formats public payment-service statuses without exposing internal sandbox/adapter slugs like `demo`. */
export function formatServiceStatuses(services: ServiceStatus[]): FormattedServiceStatus[] {
  const collapsed = new Map<string, FormattedServiceStatus>();
  for (const s of services) {
    const kindLabel = KINDS[s.kind] ?? s.kind;
    const rawNetwork = s.network?.trim() ?? "";
    const showNetwork = rawNetwork.length > 0 && !INTERNAL_ADAPTER_PATTERN.test(rawNetwork);
    const label = showNetwork ? `${kindLabel} · ${rawNetwork}` : kindLabel;
    const key = showNetwork ? `${s.kind}:${rawNetwork.toLowerCase()}` : s.kind;
    const existing = collapsed.get(key);
    if (!existing) {
      collapsed.set(key, { key, label, state: s.state });
      continue;
    }
    const prevSeverity = STATE_SEVERITY[existing.state] ?? 2;
    const nextSeverity = STATE_SEVERITY[s.state] ?? 2;
    if (nextSeverity > prevSeverity) {
      collapsed.set(key, { key, label, state: s.state });
    }
  }
  return Array.from(collapsed.values());
}

/** Public help: two-column guides & articles alongside live service status and support. */
export function HelpCentre() {
  const [help, setHelp] = useState<{ articles: Article[]; services: ServiceStatus[] } | null>(null);
  const [query, setQuery] = useState("");
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(false);

  const load = () => {
    setLoading(true);
    setError(false);
    api<{ articles: Article[]; services: ServiceStatus[] }>("/v1/public/help", { anonymous: true })
      .then(setHelp)
      .catch(() => setError(true))
      .finally(() => setLoading(false));
  };

  useEffect(() => {
    load();
  }, []);

  const articles = help?.articles ?? [];
  const found = searchArticles(articles, query);
  const services = formatServiceStatuses(help?.services ?? []);

  return (
    <div className="portal-page">
      <main className="help-shell">
        <div className="help-header">
          <a href="/" className="small help-back-link">← Back to home</a>
          <h1>Help centre</h1>
          <p className="muted">Quick answers, live payment service status, and how to reach support.</p>
        </div>

        <div className="help-grid">
          <div className="help-main-col">
            {loading && !help && !error && (
              <section className="panel">
                <p className="muted" role="status">Loading help &amp; quick guides…</p>
              </section>
            )}
            {error && (
              <div className="notice error" role="alert">
                <span>We could not load help right now. Please try again shortly.</span>
                <button type="button" className="secondary small" style={{ alignSelf: "flex-start" }} onClick={load}>
                  Try again
                </button>
              </div>
            )}

            {help && articles.length > 0 && (
              <>
                <section className="panel" style={{ marginBottom: "0.9rem" }}>
                  <label style={{ margin: 0 }}>
                    What do you need help with?
                    <input
                      type="search"
                      value={query}
                      onChange={(e) => setQuery(e.target.value)}
                      placeholder="For example: payment not received"
                    />
                  </label>
                </section>
                {Object.entries(AUDIENCES).map(([audience, title]) => {
                  const list = found.filter((a) => a.audience === audience);
                  return list.length > 0 && (
                    <section key={audience} className="panel" style={{ marginBottom: "0.9rem" }}>
                      <h2 style={{ marginTop: 0 }}>{title}</h2>
                      {list.map((a) => (
                        <details key={a.question} className="help-article-item">
                          <summary>{a.question}</summary>
                          <p style={{ whiteSpace: "pre-line" }}>{a.answer}</p>
                        </details>
                      ))}
                    </section>
                  );
                })}
                {found.length === 0 && (
                  <section className="panel">
                    <p className="muted">
                      No answer matches. Try fewer words{config.supportEmail || config.supportUrl ? ", or contact us from the support panel" : ""}.
                    </p>
                  </section>
                )}
              </>
            )}

            {(!help || articles.length === 0) && !loading && (
              <section className="panel" aria-labelledby="quick-guides-heading">
                <h2 id="quick-guides-heading" style={{ marginTop: 0 }}>Quick guides</h2>
                <div className="help-guide-list">
                  {QUICK_GUIDES.map((g) => (
                    <article key={g.title} className="help-guide-card">
                      <h3>{g.title}</h3>
                      <p className="small muted">{g.body}</p>
                      {g.href && g.linkLabel && (
                        <a href={g.href} className="small help-guide-link">{g.linkLabel} →</a>
                      )}
                    </article>
                  ))}
                </div>
              </section>
            )}
          </div>

          <aside className="help-side-col" aria-label="Service status and support">
            <section className="panel">
              <h2 style={{ marginTop: 0 }}>Service status</h2>
              {loading && !help && !error && <p className="muted small" role="status">Checking service status…</p>}
              {!loading && help && services.length === 0 && (
                <p className="muted small">No payment services are switched on yet.</p>
              )}
              {services.map((s) => {
                const [label, tone] = STATES[s.state] ?? STATES.unavailable;
                return (
                  <div key={s.key} className="help-status-row">
                    <span>{s.label}</span>
                    <span className={`tag ${tone}`}>{label}</span>
                  </div>
                );
              })}
            </section>

            <section className="panel">
              <h2 style={{ marginTop: 0 }}>Contact support</h2>
              {config.supportEmail || config.supportUrl ? (
                <>
                  {config.supportEmail && (
                    <p className="small">
                      Email <a href={`mailto:${config.supportEmail}`}>{config.supportEmail}</a> and include your payment reference. Never send your PIN.
                    </p>
                  )}
                  {config.supportUrl && (
                    <p className="small" style={{ marginBottom: 0 }}>
                      <a href={config.supportUrl} target="_blank" rel="noopener noreferrer">More ways to contact us</a>
                    </p>
                  )}
                </>
              ) : (
                <p className="small muted" style={{ marginBottom: 0 }}>
                  For help with a payment, include your payment reference (for example, <span className="mono">EP-12345</span>) when contacting the business or your support contact. Never share your PIN.
                </p>
              )}
            </section>
          </aside>
        </div>
      </main>

      <footer className="portal-footer" aria-label="Public links">
        <a href="/">Pay a merchant</a>
        <span aria-hidden="true">·</span>
        <a href="/login">Sign in</a>
      </footer>
    </div>
  );
}

const BLANK = { audience: "payer", question: "", answer: "", published: false };

/** Staff write the answers here; nothing is public until it is published. */
export function HelpEditor({ canEdit }: { canEdit: boolean }) {
  const [rows, setRows] = useState<StaffArticle[]>([]);
  const [draft, setDraft] = useState<(typeof BLANK & { id?: string }) | null>(null);
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const load = () => {
    setLoading(true);
    setError(null);
    return api<StaffArticle[]>("/v1/ops/help-articles")
      .then(setRows)
      .catch((e) => setError(e instanceof Error ? e.message : String(e)))
      .finally(() => setLoading(false));
  };
  useEffect(() => { void load(); }, []);

  async function save(e: FormEvent) {
    e.preventDefault();
    if (!draft) return;
    setBusy(true);
    setError(null);
    try {
      const { id, ...body } = draft;
      await api(`/v1/ops/help-articles${id ? `/${id}` : ""}`, { method: id ? "PUT" : "POST", body });
      setDraft(null);
      await load();
    } catch (err) {
      setError(err instanceof Error ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="panel" style={{ marginBottom: "0.85rem" }}>
        <p className="small muted" style={{ marginTop: 0 }}>Answers on the public <a href="/help">help page</a>. Check each draft is right for your business before you publish it.</p>
        {canEdit && !draft && <button type="button" className="small" onClick={() => setDraft(BLANK)}>Add an answer</button>}
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {draft && (
        <form className="panel" style={{ marginBottom: "0.85rem" }} onSubmit={(e) => void save(e)}>
          <label>For
            <select value={draft.audience} onChange={(e) => setDraft({ ...draft, audience: e.target.value })}>
              {Object.entries(AUDIENCES).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
            </select>
          </label>
          <label>Question<input required minLength={5} maxLength={200} value={draft.question} onChange={(e) => setDraft({ ...draft, question: e.target.value })} /></label>
          <label>Answer<textarea required minLength={5} maxLength={4000} rows={6} value={draft.answer} onChange={(e) => setDraft({ ...draft, answer: e.target.value })} /></label>
          <label style={{ display: "flex", gap: "0.5rem", alignItems: "center" }}>
            <input type="checkbox" style={{ width: "auto", margin: 0 }} checked={draft.published} onChange={(e) => setDraft({ ...draft, published: e.target.checked })} />
            Published: everyone can read it
          </label>
          <button disabled={busy}>Save</button>{" "}
          <button type="button" className="secondary" disabled={busy} onClick={() => setDraft(null)}>Cancel</button>
        </form>
      )}
      {loading && rows.length === 0 && !error && <p className="muted" role="status">Loading help articles…</p>}
      {!loading && rows.length === 0 && !error && <p className="muted">No help articles yet.</p>}
      {rows.length > 0 && (
        <div className="table-wrap">
          <table className="grid">
            <thead><tr><th>For</th><th>Question</th><th>State</th><th /></tr></thead>
            <tbody>
              {rows.map((a) => (
                <tr key={a.id}>
                  <td className="small">{AUDIENCES[a.audience]}</td>
                  <td className="small"><strong>{a.question}</strong><div className="muted">{a.answer}</div></td>
                  <td><span className={`tag ${a.published ? "active" : "pending"}`}>{a.published ? "Public" : "Draft"}</span></td>
                  <td className="num">{canEdit && <button type="button" className="small" onClick={() => setDraft({ id: a.id, audience: a.audience, question: a.question, answer: a.answer, published: a.published })}>Edit</button>}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </div>
  );
}
