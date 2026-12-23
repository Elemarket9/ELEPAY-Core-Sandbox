import { useCallback, useEffect, useState } from "react";
import { api } from "./api";

export type BankLink = {
  protocol: "iso8583" | "iso20022" | string;
  slot: "primary" | "secondary" | string;
  railId: string;
  institutions: string[];
  contract: string;
  paused: boolean;
  connected: boolean | null;
  awaitingBankAnswer: number;
  oldestAwaitingSince: string | null;
  pauseSetting: string;
};

export function protocolName(protocol: string): string {
  return protocol === "iso8583" ? "ISO 8583" : protocol === "iso20022" ? "ISO 20022" : protocol;
}

/** One word an operator can scan: paused wins, then session state (null means the protocol has no session). */
export function linkState(l: BankLink): { label: string; tone: "warn" | "ok" | "muted" } {
  if (l.paused) return { label: "Paused", tone: "warn" };
  if (l.connected === false) return { label: "Not connected", tone: "muted" };
  return { label: l.connected ? "Connected" : "Active", tone: "ok" };
}

export function BankLinks() {
  const [links, setLinks] = useState<BankLink[] | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  const load = useCallback(() => {
    setLoading(true);
    setError(null);
    api<BankLink[]>("/v1/ops/bank-links").then(
      (l) => setLinks(l),
      (e) => setError(e instanceof Error ? e.message : "Bank links unavailable"),
    ).finally(() => setLoading(false));
  }, []);
  useEffect(load, [load]);

  return <section className="panel" style={{ marginTop: "1rem" }} aria-labelledby="bank-links-title">
    <div className="flex-row" style={{ justifyContent: "space-between" }}>
      <h3 id="bank-links-title">Bank links</h3>
      <button type="button" className="small secondary" disabled={loading} onClick={load}>Refresh</button>
    </div>
    <p className="small muted">
      Installed settlement-bank connections. Approving a bank route above is what puts a link into use. To stop new
      payouts on one link (they wait and are sent when it resumes, never on another route), propose its pause setting
      under Settings → Bank links. Status checks keep running while a link is paused.
    </p>
    {error && <p className="notice error" role="alert">{error}</p>}
    {links !== null && links.length === 0 && <p className="muted">No bank link is installed.</p>}
    {links !== null && links.length > 0 && <div className="table-wrap">
      <table className="grid">
        <thead><tr><th>Link</th><th>Rail ID</th><th>Banks</th><th>State</th><th className="num">Awaiting bank answer</th><th>Pause setting</th></tr></thead>
        <tbody>
          {links.map((l) => {
            const state = linkState(l);
            return <tr key={`${l.protocol}-${l.slot}`}>
              <td>{protocolName(l.protocol)} · {l.slot}</td>
              <td className="mono small" title={l.contract}>{l.railId}</td>
              <td>{l.institutions.join(", ")}</td>
              <td><span className={`tag ${state.tone === "warn" ? "warn" : state.tone === "ok" ? "ok" : ""}`}>{state.label}</span></td>
              <td className="num">
                {l.awaitingBankAnswer}
                {l.oldestAwaitingSince && <div className="small muted">since {new Date(l.oldestAwaitingSince).toLocaleString()}</div>}
              </td>
              <td className="mono small">{l.pauseSetting}</td>
            </tr>;
          })}
        </tbody>
      </table>
    </div>}
  </section>;
}
