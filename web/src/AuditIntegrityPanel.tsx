import { useState } from "react";
import { api, ApiError } from "./api";
import { config } from "./config";

type Checkpoint = {
  id: string; lastEntryId: number; lastEntryHash: string; entries: number; createdAt: string; keyId: string;
  algorithm: string; signatureVersion: number; signature: string | null;
  ed25519Signature: string | null; mldsa65Signature: string | null;
};
type Check = { id: string; lastEntryId: number; signatureVersion: number; keyTrusted: boolean; signatureValid: boolean; chainMatches: boolean };
type Report = { valid: boolean; entriesVerified: number; chainHead: string | null; failure: string | null; checkpoints: Check[] };
type PublicKeys = { current: string; keys: { key_id: string; fingerprint: string | null }[] };
type SealedCheckpoint = {
  checkpointId: string; lastEntryId: number; signatureAlgorithm: string; signatureKeyId: string;
  kemSuite: string; recipientKeyId: string; recipientFingerprint: string; aad: string; envelopeBase64: string;
};
export type SecurityPosture = {
  productionMode: boolean;
  environment: string;
  crypto: {
    signatureSuite: string; signatureQuantumSafe: boolean; kemSuite: string; kemQuantumSafe: boolean;
    tlsProvider: string; tlsNamedGroups: string[]; tlsHybridPqEnabled: boolean; tlsPqMandatory: boolean; deniedSuites: string[];
  };
  nativeAuthTokens: {
    algorithm: string; quantumSafe: boolean; keyId: string; ephemeral: boolean; hs256TransitionClosed: boolean;
  };
  auditIntegrity: { signingKeyId: string; signingAlgorithm: string; pinnedCheckpointKeyCount: number };
  vaultKeyRing: { currentKeyId: string; keyCount: number; ephemeral: boolean };
  moneyControls: { allWired: boolean; components: Record<string, string[]> };
  guardrails: {
    requestSigningEnforced: boolean; requestSigningV2Required: boolean; edgeProtectionEnabled: boolean;
    sharedRateLimitsRequired: boolean; adminSecurityKeyRequired: boolean; stepUpEnforced: boolean;
    dbSslMode: string; redisSslEnabled: boolean;
  };
};
type Operation = "verify" | "latest" | "create" | "keys" | "posture" | "seal";

export function auditIntegrityLabel(report: Report) {
  if (!report.valid || report.checkpoints.some((c) => !c.keyTrusted || !c.signatureValid || !c.chainMatches)) {
    return "Audit integrity check failed";
  }
  if (!report.checkpoints.length) return report.entriesVerified ? "No signed checkpoint verified" : "No audit entries yet";
  return "Audit integrity verified";
}

export function postureSummaryLabel(posture: SecurityPosture): string {
  if (!posture.moneyControls.allWired) return "Attention: missing money-movement controls";
  const pqReady = posture.crypto.signatureQuantumSafe && posture.crypto.kemQuantumSafe && posture.crypto.tlsHybridPqEnabled;
  if (!pqReady) return "Degraded: classical cryptography active";
  if (posture.nativeAuthTokens.quantumSafe) return "Post-quantum ready (including auth tokens)";
  return "Hybrid post-quantum active";
}

function downloadJson(data: unknown, name: string) {
  const href = URL.createObjectURL(new Blob([JSON.stringify(data, null, 2) + "\n"], { type: "application/json" }));
  const anchor = document.createElement("a");
  anchor.href = href;
  anchor.download = name;
  document.body.append(anchor);
  anchor.click();
  anchor.remove();
  window.setTimeout(() => URL.revokeObjectURL(href), 1000);
}

export function AuditIntegrityPanel({ canCreate }: { canCreate: boolean }) {
  const [busy, setBusy] = useState<Operation | null>(null);
  const [report, setReport] = useState<Report | null>(null);
  const [checkpoint, setCheckpoint] = useState<Checkpoint | null>(null);
  const [keys, setKeys] = useState<PublicKeys | null>(null);
  const [posture, setPosture] = useState<SecurityPosture | null>(null);
  const [sealOpen, setSealOpen] = useState(false);
  const [x25519Public, setX25519Public] = useState("");
  const [mlkem768Public, setMlkem768Public] = useState("");
  const [archiveLabel, setArchiveLabel] = useState("");
  const [note, setNote] = useState<string | null>(null);
  const [error, setError] = useState<string | null>(null);

  async function run(operation: Operation) {
    if (busy || (operation === "create" && !canCreate)) return;
    setBusy(operation);
    setNote(null);
    setError(null);
    if (operation === "verify" || operation === "create") setReport(null);
    if (operation === "latest" || operation === "create") setCheckpoint(null);
    if (operation === "keys") setKeys(null);
    if (operation === "posture") setPosture(null);
    try {
      if (operation === "verify") setReport(await api<Report>("/v1/ops/audit/verify", { timeoutMs: config.auditVerifyTimeoutMs }));
      if (operation === "latest") setCheckpoint(await api<Checkpoint>("/v1/ops/audit/checkpoints/latest"));
      if (operation === "create") {
        setCheckpoint(await api<Checkpoint>("/v1/ops/audit/checkpoints", { method: "POST" }));
        setNote("Checkpoint created. Run verification to check its signature and the audit chain.");
      }
      if (operation === "keys") setKeys(await api<PublicKeys>("/v1/public/integrity/keys", { anonymous: true }));
      if (operation === "posture") setPosture(await api<SecurityPosture>("/v1/ops/security/posture"));
      if (operation === "seal") {
        const sealed = await api<SealedCheckpoint>("/v1/ops/audit/checkpoints/latest/sealed", {
          method: "POST",
          body: {
            x25519Public: x25519Public.trim(),
            mlkem768Public: mlkem768Public.trim(),
            context: archiveLabel.trim() || undefined,
          },
        });
        downloadJson(sealed, "elepay-audit-checkpoint-sealed.json");
        setNote(`Sealed checkpoint ${sealed.checkpointId} with ${sealed.kemSuite} for recipient ${sealed.recipientKeyId}.`);
      }
    } catch (e) {
      if (e instanceof ApiError && (operation === "latest" || operation === "seal") && e.status === 404) {
        setNote("No signed checkpoint is available.");
      } else if (e instanceof ApiError && operation === "create" && e.status === 409) {
        setNote("No new audit entries to checkpoint.");
      } else {
        setError(e instanceof Error ? e.message : "The audit request failed.");
      }
    } finally {
      setBusy(null);
    }
  }

  const canDownload = checkpoint && Number.isSafeInteger(checkpoint.lastEntryId) && Number.isSafeInteger(checkpoint.entries);
  const canSeal = Boolean(x25519Public.trim() && mlkem768Public.trim());
  return (
    <section className="card" aria-busy={Boolean(busy)}>
      <h2>Audit integrity &amp; post-quantum security</h2>
      <p className="small muted">Check the audit chain, inspect active post-quantum suites and guardrails, and export sealed checkpoints for off-site archival.</p>
      <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
        <button type="button" disabled={Boolean(busy)} onClick={() => void run("verify")}>{busy === "verify" ? "Verifying…" : "Verify audit chain"}</button>
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("posture")}>{busy === "posture" ? "Loading…" : "Security & PQC posture"}</button>
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("latest")}>Load latest checkpoint</button>
        {canCreate && <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("create")}>Create checkpoint</button>}
        <button type="button" className="secondary" disabled={Boolean(busy)} onClick={() => void run("keys")}>Load public keys</button>
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {note && <p className="notice" role="status">{note}</p>}
      {posture && (
        <section aria-live="polite">
          <h3>{postureSummaryLabel(posture)}</h3>
          <p className="small muted">Environment: {posture.environment} ({posture.productionMode ? "production mode" : "non-production mode"})</p>
          <div style={{ display: "grid", gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))", gap: "0.75rem", marginTop: "0.75rem" }}>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Audit Signatures</strong>
              <p className="small mono">{posture.crypto.signatureSuite}</p>
              <p className="small muted">{posture.crypto.signatureQuantumSafe ? "Quantum-safe hybrid (ML-DSA-65 + Ed25519)" : "Classical only"} · {posture.auditIntegrity.pinnedCheckpointKeyCount} pinned key(s)</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Sealed Envelopes</strong>
              <p className="small mono">{posture.crypto.kemSuite}</p>
              <p className="small muted">{posture.crypto.kemQuantumSafe ? "Quantum-safe hybrid (X25519 + ML-KEM-768)" : "Classical only"}</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Outbound Bank/Rail TLS</strong>
              <p className="small mono">{posture.crypto.tlsNamedGroups.join(", ")}</p>
              <p className="small muted">{posture.crypto.tlsPqMandatory ? "PQ mandatory" : posture.crypto.tlsHybridPqEnabled ? "Hybrid PQ enabled" : "Classical only"} ({posture.crypto.tlsProvider})</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Native Auth Tokens</strong>
              <p className="small mono">{posture.nativeAuthTokens.algorithm}</p>
              <p className="small muted">{posture.nativeAuthTokens.quantumSafe ? "ML-DSA post-quantum" : "Classical"} · HS256 {posture.nativeAuthTokens.hs256TransitionClosed ? "closed" : "open"}{posture.nativeAuthTokens.ephemeral ? " · ephemeral key" : ""}</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Vault Key Ring</strong>
              <p className="small mono">{posture.vaultKeyRing.currentKeyId}</p>
              <p className="small muted">{posture.vaultKeyRing.keyCount} key(s){posture.vaultKeyRing.ephemeral ? " · ephemeral" : " · configured"}</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Money Controls</strong>
              <p className="small mono">{posture.moneyControls.allWired ? "All required controls wired" : "Missing controls"}</p>
              <p className="small muted">{Object.keys(posture.moneyControls.components).length} components checked</p>
            </div>
            <div className="card" style={{ margin: 0, padding: "0.75rem" }}>
              <strong>Active Guardrails</strong>
              <p className="small muted">
                Signing: {posture.guardrails.requestSigningEnforced ? (posture.guardrails.requestSigningV2Required ? "v2" : "on") : "off"} · Edge: {posture.guardrails.edgeProtectionEnabled ? "on" : "off"} · Rate limit: {posture.guardrails.sharedRateLimitsRequired ? "shared" : "local"}
              </p>
              <p className="small muted">
                WebAuthn: {posture.guardrails.adminSecurityKeyRequired ? "required" : "optional"} · Step-up: {posture.guardrails.stepUpEnforced ? "on" : "off"} · DB TLS: {posture.guardrails.dbSslMode || "default"} · Redis TLS: {posture.guardrails.redisSslEnabled ? "on" : "off"}
              </p>
            </div>
          </div>
        </section>
      )}
      {report && (
        <section aria-live="polite">
          <h3>{auditIntegrityLabel(report)}</h3>
          <p>{report.entriesVerified} entries checked · {report.checkpoints.length} signed checkpoints checked</p>
          {report.failure && <p className="notice error">{report.failure}</p>}
        </section>
      )}
      {checkpoint && (
        <section>
          <h3>Signed checkpoint</h3>
          <p>Entry {checkpoint.lastEntryId} · {checkpoint.algorithm} · {new Date(checkpoint.createdAt).toLocaleString()}</p>
          <p className="small mono">Key {checkpoint.keyId}</p>
          <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
            {canDownload
              ? <button type="button" className="secondary" onClick={() => downloadJson(checkpoint, "elepay-audit-checkpoint.json")}>Download signed checkpoint</button>
              : <p className="notice">Use the API to export this checkpoint without losing numeric precision.</p>}
            <button type="button" className="secondary" onClick={() => setSealOpen((v) => !v)}>
              {sealOpen ? "Hide PQ sealing form" : "Seal for PQ off-site archive"}
            </button>
          </div>
          {sealOpen && (
            <form
              style={{ marginTop: "0.75rem", display: "grid", gap: "0.5rem" }}
              onSubmit={(e) => {
                e.preventDefault();
                if (canSeal) void run("seal");
              }}
            >
              <label className="small">
                Recipient X25519 public key (base64 X.509)
                <input type="text" className="mono" value={x25519Public} onChange={(e) => setX25519Public(e.target.value)} required />
              </label>
              <label className="small">
                Recipient ML-KEM-768 public key (base64 X.509)
                <input type="text" className="mono" value={mlkem768Public} onChange={(e) => setMlkem768Public(e.target.value)} required />
              </label>
              <label className="small">
                Archive label (optional, bound into AAD)
                <input type="text" value={archiveLabel} onChange={(e) => setArchiveLabel(e.target.value)} placeholder="e.g. bog-q4-2026" />
              </label>
              <div>
                <button type="submit" disabled={Boolean(busy) || !canSeal}>
                  {busy === "seal" ? "Sealing…" : "Download PQ sealed checkpoint"}
                </button>
              </div>
            </form>
          )}
        </section>
      )}
      {keys && (
        <section>
          <h3>Published signing keys</h3>
          <p className="small muted">Compare these fingerprints against a trusted copy. A key displayed here is not an independent trust record.</p>
          <ul>{keys.keys.map((key) => <li key={key.key_id} className="mono" style={{ overflowWrap: "anywhere" }}>
            {key.key_id}{key.key_id === keys.current ? " (current)" : ""}: {key.fingerprint ?? "Fingerprint unavailable"}
          </li>)}</ul>
          <button type="button" className="secondary" onClick={() => downloadJson(keys, "elepay-audit-public-keys.json")}>Download public keys</button>
        </section>
      )}
    </section>
  );
}
