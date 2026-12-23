import { useState } from "react";
import { api } from "./api";
import { useApiQuery } from "./useApiQuery";

interface ComplaintRow {
  id: string; customerId: string | null; customerName: string | null; type: string; description: string | null; status: string;
  resolution: string | null; fromDispute: boolean; openedBy: string; createdAt: string; statusAt: string;
}

export const COMPLAINT_TYPES: Record<string, string> = {
  SERVICE_ERROR: "Something did not work",
  DISPUTE: "Disagrees with a payment",
  FRAUD: "Fraud or scam",
  HARDSHIP: "Hardship: struggling to pay",
  SYSTEM_DOWNTIME: "Service was down",
  "MISCONDUCT OTHER": "Staff conduct or other",
};

const STATUS: Record<string, string> = {
  OPENED: "New", PENDING_RESOLUTION: "In progress", REOPENED: "Reopened", RESOLVED: "Resolved", CLOSED: "Closed",
};

/** "Waiting 3 days", so the longest wait stands out. */
export function waiting(createdAt: string, now: number): string {
  const days = Math.floor((now - new Date(createdAt).getTime()) / 86_400_000);
  return days < 1 ? "Today" : days === 1 ? "1 day" : `${days} days`;
}

/** Complaints and hardship cases, oldest first. */
export function Complaints({ canDecide, ask }: { canDecide: boolean; ask: (title: string) => Promise<string | null> }) {
  const [finishedOnly, setFinishedOnly] = useState(false);
  const queue = useApiQuery<ComplaintRow[]>(finishedOnly
    ? "/v1/ops/complaints?finishedOnly=true"
    : "/v1/ops/complaints?openOnly=true");
  const rows = queue.data;
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function move(row: ComplaintRow, status: string) {
    if (busy || !rows?.some((current) => current.id === row.id)) return;
    setBusy(true);
    setError(null);
    try {
      let resolution: string | null = null;
      if (status === "RESOLVED") {
        resolution = (await ask("What was decided, and what did you tell the customer?"))?.trim() ?? null;
        if (!resolution) return;
      }
      await api(`/v1/complaints/${encodeURIComponent(row.id)}/status`, { body: { status, resolution } });
      queue.reload();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
      queue.reload();
    } finally {
      setBusy(false);
    }
  }

  return (
    <div>
      <div className="panel" style={{ marginBottom: "0.85rem" }}>
        <div className="flex-between">
          <label>Complaint queue{" "}
            <select value={finishedOnly ? "finished" : "active"} disabled={busy} onChange={(e) => {
              setError(null);
              setFinishedOnly(e.target.value === "finished");
            }} style={{ width: "auto" }}>
              <option value="active">Active</option>
              <option value="finished">Finished</option>
            </select>
          </label>
          <button type="button" className="small secondary" disabled={busy || queue.loading} onClick={queue.reload}>Refresh complaints</button>
        </div>
        <p className="small muted">{finishedOnly ? "Up to 200 recent decisions, newest first." : "Up to 200 active complaints, longest waits first."}</p>
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      {queue.error && <p className="notice error" role="alert">Complaint history unavailable: {queue.error}</p>}
      {queue.loading && <p className="muted" role="status">Loading complaints…</p>}
      <div className="table-wrap">
        <table className="grid">
          <thead><tr><th>{finishedOnly ? "Finished on" : "Waiting"}</th><th>Customer</th><th>Complaint</th><th>Status</th><th>Actions</th></tr></thead>
          <tbody>
            {rows?.map((r) => {
              const done = r.status === "RESOLVED" || r.status === "CLOSED";
              return (
                <tr key={r.id}>
                  <td className="small">{done ? new Date(r.statusAt).toLocaleString() : waiting(r.createdAt, Date.now())}</td>
                  <td className="small">{r.customerName ?? "Not a wallet customer"}</td>
                  <td className="small">
                    <strong>{COMPLAINT_TYPES[r.type] ?? r.type}</strong>
                    <div>{r.description}</div>
                    {r.resolution && <div className="muted">{done ? "Decision" : "Previous decision"}: {r.resolution}</div>}
                  </td>
                  <td><span className={`tag ${done ? "active" : "pending"}`}>{STATUS[r.status] ?? r.status}</span></td>
                  <td className="num">
                    {r.fromDispute ? <span className="small muted">Decided under Disputes</span> : canDecide && (
                      done ? <button type="button" className="small secondary" disabled={busy} onClick={() => void move(r, "REOPENED")}>Reopen</button> : (
                        <>
                          {r.status !== "PENDING_RESOLUTION" && <button type="button" className="small secondary" disabled={busy} onClick={() => void move(r, "PENDING_RESOLUTION")}>Start</button>}
                          <button type="button" className="small" disabled={busy} onClick={() => void move(r, "RESOLVED")}>Resolve</button>
                        </>
                      )
                    )}
                  </td>
                </tr>
              );
            })}
            {rows?.length === 0 && <tr><td colSpan={5} className="muted" style={{ textAlign: "center", padding: "1.5rem" }}>{finishedOnly ? "No finished complaints recorded." : "No complaints waiting."}</td></tr>}
          </tbody>
        </table>
      </div>
    </div>
  );
}
