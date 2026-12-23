import { sandboxView, sandboxWeb } from "./sandboxNavigation";
import { useEffect, useState } from "react";
import { api, ApiError, newKey } from "./api";
import { config } from "./config";
import { formatMoney, normalizeGhanaPhone, parseMoney } from "./money";

interface Account { code: string; bucket: string; balance: number; currency: string }
interface Lookup {
  status: string; rail: string; destination: string; verifiedName: string | null;
  confirmationId: string | null; expiresAt: string | null; message: string | null;
}
interface Preview { verifiedName: string; destination: string; amount: number; fee: number; total: number; expiresAt: string; rail: string }
interface Operation { reference: string; kind: string; amount: number; status: string; counterparty: string | null; createdAt: string }

export function activityAmount(operation: Pick<Operation, "kind" | "amount">): number {
  return ["payment", "transfer_out", "withdrawal", "mandate_charge"].includes(operation.kind)
    ? -Math.abs(operation.amount) : operation.amount;
}

export function activityCounterparty(operation: Pick<Operation, "kind" | "counterparty">): string {
  return operation.counterparty || (operation.kind === "transfer_out" || operation.kind === "transfer_in"
    ? "Counterparty not recorded" : "—");
}

export function walletBalanceDisplay(accounts: Account[], bucket: string, loading: boolean, unavailable: boolean): string {
  if (loading) return "Loading…";
  if (unavailable) return "Unavailable";
  const account = accounts.find((a) => a.bucket === bucket);
  return account ? formatMoney(account.balance, account.currency) : "Unavailable";
}

export function walletActivityAvailable(loading: boolean, activityError: string | null, walletError: string | null, moduleDisabled: boolean): boolean {
  return !activityError && !loading && !walletError && !moduleDisabled;
}

const WALLET_TABS = ["Send Money", "Export Statements"] as const;

export function operationKindLabel(kind: string): string {
  switch (kind) {
    case "topup": return "Top-up";
    case "payment": return "Payment";
    case "transfer_out": return "Transfer sent";
    case "transfer_in": return "Transfer received";
    case "withdrawal": return "Withdrawal";
    case "mandate_charge": return "Scheduled payment";
    default: return kind.replace(/_/g, " ");
  }
}

/**
 * Customer web wallet with Send Money and Statement exports.
 */
export function Wallet() {
  const [accounts, setAccounts] = useState<Account[]>([]);
  const [operations, setOperations] = useState<Operation[]>([]);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const [activityError, setActivityError] = useState<string | null>(null);
  const [funding, setFunding] = useState(false);
  const [fundingNotice, setFundingNotice] = useState<string | null>(null);

  async function fundTestWallet() {
    if (funding) return;
    setFunding(true);
    setFundingNotice(null);
    try {
      const result = await api<{ amount: number; replay: boolean }>("/v1/auth/sandbox/fund-wallet", { method: "POST" });
      setFundingNotice(result.replay ? "The one-time test credit was already added." : formatMoney(result.amount) + " in test credit added.");
      await load();
    } catch (e) {
      setFundingNotice(e instanceof Error ? e.message : String(e));
    } finally {
      setFunding(false);
    }
  }
  const [moduleDisabled, setModuleDisabled] = useState(false);
  const [activeTab, setActiveTab] = useState<(typeof WALLET_TABS)[number]>(() => sandboxView(WALLET_TABS, "Send Money"));

  async function load() {
    setError(null);
    setModuleDisabled(false);
    setLoading(true);
    setActivityError(null);
    setAccounts([]);
    setOperations([]);
    try {
      const w = await api<{ accounts: Account[] }>("/v1/wallet");
      setAccounts(w.accounts);
      try {
        setOperations(await api<Operation[]>(`/v1/wallet/operations?limit=${config.walletOperationsLimit}`));
      } catch (e) {
        setActivityError(e instanceof ApiError && e.status === 429
          ? "Too many requests. Wait a moment before reloading activity."
          : "Wallet activity is unavailable. Try again.");
      }
    } catch (e) {
      if (e instanceof ApiError && e.code === "FEATURE_NOT_ENABLED") {
        setModuleDisabled(true);
        setAccounts([]);
        setOperations([]);
      } else {
        setError(e instanceof ApiError && e.status === 404 ? "No ELEPAY wallet is linked to this sign-in yet." : String(e));
      }
    } finally {
      setLoading(false);
    }
  }
  useEffect(() => { void load(); }, []);

  const bal = (bucket: string): string => walletBalanceDisplay(accounts, bucket, loading, !!error || moduleDisabled);
  const availableCurrency = accounts.find((a) => a.bucket === "available")?.currency;

  return (
    <main>
      <div className="page-header">
        <div>
          <span className="tag info" style={{ marginBottom: "0.4rem" }}>Personal Wallet</span>
          <h1 style={{ marginBottom: "0.15rem" }}>My wallet</h1>
          <p className="page-header-subtitle">Check your balance, send money, and export your recent activity.</p>
        </div>
        <button type="button" className="secondary small" disabled={loading} onClick={() => void load()}>
          {loading ? "Refreshing…" : "Refresh balance"}
        </button>
      </div>
      {moduleDisabled && (
        <p className="notice warn" role="status">Your wallet is not available in this environment right now.</p>
      )}
      {error && (
        <p className="notice error" role="alert">
          {error}{" "}
          <button type="button" className="secondary small" onClick={() => void load()}>Retry wallet</button>
        </p>
      )}
      <div className="cards">
        <div className="card"><div className="muted">Available</div><div className="big">{bal("available")}</div></div>
        <div className="card"><div className="muted">Pending</div><div>{bal("pending")}</div></div>
        <div className="card"><div className="muted">Reserved</div><div>{bal("reserved")}</div></div>
      </div>

      {sandboxWeb && !moduleDisabled && (
        <div className="notice">
          <p>Use test credit on the sandbox only. It has no cash value.</p>
          <button type="button" disabled={funding} onClick={() => void fundTestWallet()}>
            {funding ? "Adding test credit…" : "Add GH₵100 test credit"}
          </button>
          {fundingNotice && <p role="status">{fundingNotice}</p>}
        </div>
      )}

      {!moduleDisabled && (
        <>
          <nav className="tabs" aria-label="Wallet sections">
            {WALLET_TABS.map((t) => (
              <button key={t} type="button" className={t === activeTab ? "active" : ""} onClick={() => setActiveTab(t)}>
                {t}
              </button>
            ))}
          </nav>

          {activeTab === "Send Money" && <SendMoney onSent={() => void load()} />}
          {activeTab === "Export Statements" && (!walletActivityAvailable(loading, activityError, error, moduleDisabled)
            ? <section className="panel"><p className="muted">Load wallet activity before exporting a statement.</p></section>
            : <ExportStatements operations={operations} currency={availableCurrency} />)}

          <p className="small muted" style={{ marginTop: "0.75rem" }}>
            Airtime, bill payments, virtual cards, and savings goals are not connected yet.
          </p>
        </>
      )}

      <h2 style={{ marginTop: "2rem" }}>Recent Activity</h2>
      {activityError && (
        <p className="notice error" role="alert">
          {activityError}{" "}
          <button type="button" className="secondary small" onClick={() => void load()}>Retry wallet</button>
        </p>
      )}
      <table className="grid">
        <thead>
          <tr>
            <th>Reference</th>
            <th>Type</th>
            <th>Counterparty</th>
            <th className="num">Amount</th>
            <th>Status</th>
            <th>Action</th>
          </tr>
        </thead>
        <tbody>
          {operations.map((o) => (
            <tr key={o.reference}>
              <td className="mono small">{o.reference}</td>
              <td>{operationKindLabel(o.kind)}</td>
              <td>{activityCounterparty(o)}</td>
              <td className="num">{formatMoney(activityAmount(o), availableCurrency)}</td>
              <td><span className={`tag ${operationStatusClass(o.status)}`}>{operationStatusLabel(o.kind, o.status)}</span></td>
              <td>
                <button
                  type="button"
                  className="small secondary"
                  onClick={() => downloadTransactionSummary(o, availableCurrency)}
                >
                  Transaction summary
                </button>
              </td>
            </tr>
          ))}
          {operations.length === 0 && (
            <tr><td colSpan={6} className="muted">{loading ? "Loading…" : (activityError || error || moduleDisabled) ? "Wallet activity not loaded." : "No transactions found."}</td></tr>
          )}
        </tbody>
      </table>
    </main>
  );
}

// -------------------------------------------------------------------------------------------------
// 1. Send Money (Core Wallet)
// -------------------------------------------------------------------------------------------------
function SendMoney({ onSent }: { onSent: () => void }) {
  const [rail, setRail] = useState("wallet");
  const [phone, setPhone] = useState("");
  const [network, setNetwork] = useState("");
  const [networks, setNetworks] = useState<string[]>([]);
  const [networksLoading, setNetworksLoading] = useState(false);
  const [lookup, setLookup] = useState<Lookup | null>(null);
  const [amount, setAmount] = useState("");
  const [preview, setPreview] = useState<Preview | null>(null);
  const [key, setKey] = useState(newKey());
  const [message, setMessage] = useState<{ text: string; tone: "ok" | "error" } | null>(null);
  const [busy, setBusy] = useState(false);
  const [lookupSeq, setLookupSeq] = useState(0);

  useEffect(() => {
    if (rail !== "momo") return;
    let active = true;
    setNetworksLoading(true);
    void api<string[]>("/v1/wallet/recipients/networks").then(values => {
      if (active) setNetworks(values);
    }).catch(() => {
      if (active) setMessage({ text: "Unable to load mobile money networks.", tone: "error" });
    }).finally(() => {
      if (active) setNetworksLoading(false);
    });
    return () => { active = false; };
  }, [rail]);

  function edit(next: string) {
    setLookupSeq((n) => n + 1);
    setPhone(next);
    setLookup(null);
    setPreview(null);
  }

  async function check() {
    if (busy) return;
    if (rail === "momo" && !networks.includes(network)) {
      setMessage({ text: "Choose a mobile money network.", tone: "error" });
      return;
    }
    const msisdn = normalizeGhanaPhone(phone);
    if (!msisdn) {
      setMessage({ text: `Enter the full number, e.g. 024 123 4567 or +${config.phoneCountryCode} 24 123 4567`, tone: "error" });
      return;
    }
    const seq = lookupSeq;
    setBusy(true);
    try {
      const res = await api<Lookup>("/v1/wallet/recipients/lookup", { body: { rail, phone: msisdn, network } });
      setLookupSeq((current) => {
        if (current === seq) {
          setLookup(res);
          setMessage(null);
        }
        return current;
      });
    } catch (e) {
      setMessage({ text: e instanceof Error ? e.message : String(e), tone: "error" });
    } finally {
      setBusy(false);
    }
  }

  async function review() {
    if (busy) return;
    const pesewas = parseMoney(amount);
    if (!lookup?.confirmationId || !pesewas) {
      setMessage({ text: "Enter an amount.", tone: "error" });
      return;
    }
    setBusy(true);
    try {
      setPreview(await api<Preview>("/v1/wallet/transfers/preview", { body: { confirmationId: lookup.confirmationId, amount: pesewas } }));
      setKey(newKey());
      setMessage(null);
    } catch (e) {
      setMessage({ text: e instanceof Error ? e.message : String(e), tone: "error" });
    } finally {
      setBusy(false);
    }
  }

  async function confirm() {
    if (busy || !preview || !lookup?.confirmationId) return;
    setBusy(true);
    try {
      const r = await api<{ reference: string; status: string }>("/v1/wallet/transfers/confirmed", {
        idempotencyKey: key, body: { confirmationId: lookup.confirmationId, amount: preview.amount },
      });
      setMessage({ text: `Sent. Reference ${r.reference} (${r.status}).`, tone: "ok" });
      setLookup(null); setPreview(null); setPhone(""); setAmount("");
      onSent();
    } catch (e) {
      setMessage({ text: e instanceof Error ? e.message : String(e), tone: "error" });
      if (e instanceof ApiError && e.code.startsWith("confirmation_")) { setLookup(null); setPreview(null); }
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="panel">
      <h2>Send money</h2>
      <label>Send to<select value={rail} onChange={(e) => { setRail(e.target.value); setNetwork(""); setNetworks([]); setMessage(null); edit(phone); }}>
        <option value="wallet">ELEPAY wallet</option><option value="momo">Mobile money</option>
      </select></label>
      <label>Phone number<input inputMode="tel" value={phone} onChange={(e) => edit(e.target.value)} onBlur={() => phone && !lookup && void check()} /></label>
      {rail === "momo" && (
        <label>Network
          <select value={network} disabled={networksLoading} onChange={(e) => { setNetwork(e.target.value); edit(phone); setMessage(null); }}>
            <option value="">{networksLoading ? "Loading networks…" : "Select a network"}</option>
            {networks.map(name => <option key={name} value={name}>{name.toUpperCase()}</option>)}
          </select>
        </label>
      )}
      {!lookup && <button type="button" disabled={busy || (rail === "momo" && networksLoading)} onClick={() => void check()}>{busy ? "Checking…" : "Check recipient"}</button>}
      {lookup && lookup.status !== "verified" && <p className="notice warn" role="status">{lookup.message}</p>}
      {lookup?.status === "verified" && !preview && (
        <>
          <p className="notice ok">Recipient: <strong>{lookup.verifiedName}</strong> ({lookup.destination})</p>
          <label>Amount ({config.defaultCurrencySymbol})<input inputMode="decimal" value={amount} onChange={(e) => setAmount(e.target.value)} /></label>
          <button type="button" disabled={busy} onClick={() => void review()}>{busy ? "Reviewing…" : "Review"}</button>
        </>
      )}
      {preview && (
        <div className="confirm">
          <h3>Confirm transfer</h3>
          <dl>
            <dt>To</dt><dd><strong>{preview.verifiedName}</strong></dd>
            <dt>Destination</dt><dd>{preview.destination}</dd>
            <dt>Amount</dt><dd>{formatMoney(preview.amount)}</dd>
            <dt>Fee</dt><dd>{formatMoney(preview.fee)}</dd>
            <dt>Total</dt><dd><strong>{formatMoney(preview.total)}</strong></dd>
          </dl>
          <button type="button" disabled={busy} onClick={() => void confirm()}>{busy ? "Sending…" : `Send ${formatMoney(preview.total)}`}</button>
          <button type="button" className="secondary" disabled={busy} onClick={() => setPreview(null)}>Back</button>
        </div>
      )}
      {message && (
        <p className={`notice ${message.tone} small`} role={message.tone === "error" ? "alert" : "status"}>
          {message.text}
        </p>
      )}
    </section>
  );
}

// -------------------------------------------------------------------------------------------------
// 2. Export Receipts & Statements (CSV & PDF)
// -------------------------------------------------------------------------------------------------
export function sanitizeCsvCell(value: string | number | null | undefined): string {
  const raw = value === null || value === undefined ? "" : String(value);
  const safe = /^[=+\-@\t\r]/.test(raw) ? `'${raw}` : raw;
  return `"${safe.replace(/"/g, '""')}"`;
}

export type StatementRange = "all" | "30d" | "90d" | "ytd";

function statementBusinessYear(date: Date, timeZone = config.defaultTimezone): number {
  try {
    const year = new Intl.DateTimeFormat("en", { timeZone, calendar: "gregory", year: "numeric" })
      .formatToParts(date).find(part => part.type === "year")?.value;
    if (year) return Number(year);
  } catch {
    // As with other business-date formatting, fall back to UTC for an unsupported timezone.
  }
  return date.getUTCFullYear();
}

export function filterOperationsByRange<T extends { createdAt: string }>(
  operations: T[],
  range: StatementRange | string,
  now: Date = new Date(),
  timeZone = config.defaultTimezone,
): T[] {
  if (range === "all") return operations;
  const nowMs = now.getTime();
  let cutoffMs = Number.NEGATIVE_INFINITY;
  let year: number | undefined;
  if (range === "30d") {
    cutoffMs = nowMs - 30 * 24 * 60 * 60 * 1000;
  } else if (range === "90d") {
    cutoffMs = nowMs - 90 * 24 * 60 * 60 * 1000;
  } else if (range === "ytd") {
    year = statementBusinessYear(now, timeZone);
  } else {
    return operations;
  }
  return operations.filter((op) => {
    const t = Date.parse(op.createdAt);
    return Number.isFinite(t) && t >= cutoffMs && t <= nowMs
      && (year === undefined || statementBusinessYear(new Date(t), timeZone) === year);
  });
}

export function buildWalletStatementCsv(
  operations: Operation[],
  range: StatementRange,
  currency?: string,
  now: Date = new Date(),
): string {
  const filtered = filterOperationsByRange(operations, range, now);
  const resolvedCurrency = currency || config.defaultCurrency;
  const headers = `Reference,Type,Counterparty,Amount (Minor),Amount (${resolvedCurrency}),Status,CreatedAt\n`;
  const rows = filtered.map((o) => {
    const signedAmount = activityAmount(o);
    return [
      o.reference,
      o.kind,
      activityCounterparty(o),
      signedAmount,
      (signedAmount / 100).toFixed(2),
      operationStatusLabel(o.kind, o.status),
      o.createdAt,
    ].map(sanitizeCsvCell).join(",");
  }).join("\n");
  return headers + rows;
}

export function ExportStatements({ operations, currency }: { operations: Operation[]; currency?: string }) {
  const [range, setRange] = useState<StatementRange>("all");
  const currentYear = statementBusinessYear(new Date());

  function exportCsv() {
    const csv = buildWalletStatementCsv(operations, range, currency);
    const blob = new Blob([csv], { type: "text/csv;charset=utf-8;" });
    const url = URL.createObjectURL(blob);
    const link = document.createElement("a");
    link.href = url;
    link.setAttribute("download", `elepay_statement_${new Date().toISOString().substring(0, 10)}.csv`);
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    URL.revokeObjectURL(url);
  }

  return (
    <section className="panel">
      <h2>Export Account Statements &amp; Receipts</h2>
      <p className="muted small">Export wallet activity for your records. This is not a certified account statement.</p>
      <p className="notice warn small">Export is limited to the {operations.length} loaded operations and the selected date range. Older history may be omitted.</p>

      <div className="flex-row" style={{ margin: "1rem 0" }}>
        <label className="choice">Date Range:
          <select value={range} onChange={(e) => setRange(e.target.value as StatementRange)} style={{ width: "auto" }}>
            <option value="all">All Available Records</option>
            <option value="30d">Last 30 Days</option>
            <option value="90d">Last 90 Days</option>
            <option value="ytd">Year-to-Date {currentYear}</option>
          </select>
        </label>
      </div>

      <div className="flex-row">
        <button onClick={() => exportCsv()}>📥 Download Statement (CSV)</button>
        <button className="secondary" onClick={() => window.print()}>🖨️ Printable PDF Statement</button>
      </div>
    </section>
  );
}

export function formatTransactionSummary(o: Operation, currency?: string): string {
  return `ELEPAY TRANSACTION SUMMARY — UNVERIFIED COPY
--------------------------------------
Reference: ${o.reference}
Type: ${o.kind}
Counterparty: ${activityCounterparty(o)}
Amount: ${formatMoney(activityAmount(o), currency)}
Status: ${operationStatusLabel(o.kind, o.status).toUpperCase()}
Date: ${new Date(o.createdAt).toLocaleString()}
--------------------------------------
This is a wallet-history export, NOT a certified bank or network receipt.
Verify payment completion using the transaction reference and authoritative backend records.
`;
}

function downloadTransactionSummary(o: Operation, currency?: string) {
  const content = formatTransactionSummary(o, currency);
  const blob = new Blob([content], { type: "text/plain;charset=utf-8;" });
  const url = URL.createObjectURL(blob);
  const link = document.createElement("a");
  link.href = url;
  link.setAttribute("download", `transaction_summary_${o.reference}.txt`);
  document.body.appendChild(link);
  link.click();
  document.body.removeChild(link);
  URL.revokeObjectURL(url);
}

/** A top-up that could not be credited (for example, over the KYC tier limit) is sent back to the payer. */
export function operationStatusLabel(kind: string, status: string): string {
  if (status === "returned" && kind === "topup") return "returned to sender";
  return status;
}

export function operationStatusClass(status: string): string {
  if (status === "completed" || status === "success") return "active";
  if (status === "failed") return "failed";
  if (status === "returned") return "warn";
  return "pending";
}
