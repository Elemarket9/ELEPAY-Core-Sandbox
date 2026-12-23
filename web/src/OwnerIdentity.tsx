import { useEffect, useState, type FormEvent } from "react";
import { api, ApiError } from "./api";

export type IdentityStatus = {
  status: "verified" | "name_mismatch" | "mismatched" | "unavailable" | "failed" | "simulated" | "not_started" | string;
  maskedName: string | null;
  documentLast3: string | null;
  verifiedAt: string | null;
};

/** What the owner is told about their latest check; null when there is nothing to report yet. */
export function identityMessage(s: IdentityStatus): { tone: "ok" | "warn" | "muted"; text: string } | null {
  switch (s.status) {
    case "verified":
      return { tone: "ok", text: `Identity verified: ${s.maskedName ?? "name on file"}${s.documentLast3 ? ` (Ghana Card ending ${s.documentLast3})` : ""}.` };
    case "name_mismatch":
      return { tone: "warn", text: "The name on that Ghana Card does not match the name on your ELEPAY account." };
    case "mismatched":
      return { tone: "warn", text: "The national ID registry could not match those details. Check them and try again." };
    case "unavailable":
      return { tone: "muted", text: "The national ID check is not available right now. Try again later." };
    case "failed":
      return { tone: "muted", text: "The check could not be completed. Try again later." };
    case "simulated":
      return { tone: "muted", text: "That was a test check. It does not verify your identity." };
    default:
      return null;
  }
}

/** A Ghana Card number such as GHA-123456789-0 (format only; the check digit is verified by the server). */
export function looksLikeGhanaCard(value: string): boolean {
  return /^GHA-\d{9}-\d$/.test(value.trim().toUpperCase());
}

export function OwnerIdentity() {
  const [status, setStatus] = useState<IdentityStatus | null>(null);
  const [loading, setLoading] = useState(true);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);
  const [idNumber, setIdNumber] = useState("");
  const [fullName, setFullName] = useState("");
  const [dateOfBirth, setDateOfBirth] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    let current = true;
    setLoading(true);
    setLoadError(null);
    api<IdentityStatus>("/v1/identity").then(
      (s) => { if (current) setStatus(s); },
      (e) => { if (current) setLoadError(e instanceof Error ? e.message : "Identity status unavailable"); },
    ).finally(() => {
      if (current) setLoading(false);
    });
    return () => { current = false; };
  }, [reloadKey]);

  async function submit(e: FormEvent) {
    e.preventDefault();
    if (busy || !looksLikeGhanaCard(idNumber) || !fullName.trim() || !dateOfBirth) return;
    setBusy(true);
    setError(null);
    try {
      const result = await api<IdentityStatus>("/v1/identity/ghana-card", {
        body: { idNumber: idNumber.trim().toUpperCase(), fullName: fullName.trim(), dateOfBirth },
      });
      setStatus(result);
      if (result.status === "verified") { setIdNumber(""); setDateOfBirth(""); }
    } catch (err) {
      setError(err instanceof ApiError || err instanceof Error ? err.message : "The check could not be completed.");
    } finally {
      setBusy(false);
    }
  }

  const message = status ? identityMessage(status) : null;
  const verified = status?.status === "verified";
  return <details className="panel" style={{ marginBottom: "1rem" }} open={!verified && status !== null}>
    <summary>Owner identity (Ghana Card){verified ? " · verified" : ""}</summary>
    <p className="small muted">
      If you are the business's founding owner, verify your identity so payouts can go to an account in your own
      name, even when your business name is different.
    </p>
    {loading && <p className="small muted" role="status">Checking identity status…</p>}
    {loadError && (
      <p className="notice error" role="alert">
        {loadError}{" "}
        <button type="button" className="secondary small" onClick={() => setReloadKey((n) => n + 1)}>Retry</button>
      </p>
    )}
    {message && <p className={message.tone === "ok" ? "notice ok" : message.tone === "warn" ? "notice warn" : "small muted"} role="status">{message.text}</p>}
    {!verified && status !== null && <form onSubmit={submit}>
      <fieldset disabled={busy}>
        <div className="grid-2">
          <label>Ghana Card number<input value={idNumber} placeholder="GHA-123456789-0" autoComplete="off" maxLength={20} required
            onChange={(e) => setIdNumber(e.target.value)} aria-invalid={idNumber !== "" && !looksLikeGhanaCard(idNumber)} /></label>
          <label>Full name as on the card<input value={fullName} maxLength={160} required onChange={(e) => setFullName(e.target.value)} /></label>
          <label>Date of birth<input type="date" value={dateOfBirth} required onChange={(e) => setDateOfBirth(e.target.value)} /></label>
        </div>
        <button type="submit" disabled={!looksLikeGhanaCard(idNumber) || !fullName.trim() || !dateOfBirth}>
          {busy ? "Checking…" : "Verify identity"}
        </button>
      </fieldset>
      {error && <p className="notice error" role="alert">{error}</p>}
      <p className="small muted">Your card number is not stored, only a protected fingerprint and its last three digits.</p>
    </form>}
  </details>;
}
