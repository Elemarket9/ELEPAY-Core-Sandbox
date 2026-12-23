import { useState } from "react";
import { api, ApiError } from "./api";
import { config } from "./config";
import { todayInAccra, type BranchView, type DailyReport } from "./pos/reportingHelpers";
import { useApiQuery } from "./useApiQuery";

interface Member { subject: string; role: string; branchId: string | null }
interface Invite { id: string; email: string; branchId: string; expiresAt: string }
interface CashierEntry { id: string; name: string; active: boolean; role: string; manager: boolean }

const roleLabels: Record<string, string> = {
  owner: "Owner", admin: "Restaurant admin", finance: "Finance", cashier: "Cashier", waiter: "Waiter",
  CASHIER: "Cashier", SUPERVISOR: "Supervisor", MANAGER: "Till manager",
};

export function restaurantBranchLabel(branchId: string | null, branches: BranchView[] | null): string {
  if (!branchId) return "Not branch-assigned";
  const branch = branches?.find((row) => row.id === branchId);
  return branch ? `${branch.name}${branch.active ? "" : " (inactive)"}` : "Assigned branch unavailable";
}

/** Turn a till cashier off when they leave (their badge and PIN stop working), back on, or give them a new PIN. */
function CashierActions({ cashier, reload }: { cashier: CashierEntry; reload: () => void }) {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState<string | null>(null);
  const path = `/v1/pos/cashiers/${encodeURIComponent(cashier.id)}`;
  async function run(label: string, call: () => Promise<unknown>) {
    setBusy(true);
    setMessage(null);
    try {
      await call();
      setMessage(label);
      reload();
    } catch (err) {
      setMessage(err instanceof ApiError ? err.message : String(err));
    } finally {
      setBusy(false);
    }
  }
  function newPin() {
    const pin = window.prompt(`New PIN for ${cashier.name} (4 to 8 digits)`);
    if (!pin) return;
    void run("PIN changed", () => api(`${path}/pin`, { method: "PUT", body: { pin } }));
  }
  return <>
    <button type="button" className="secondary small" disabled={busy}
      onClick={() => void run(cashier.active ? "Turned off" : "Turned on",
        () => api(`${path}/active`, { method: "PUT", body: { active: !cashier.active } }))}>
      {cashier.active ? "Turn off" : "Turn on"}
    </button>{" "}
    <button type="button" className="secondary small" disabled={busy || !cashier.active} onClick={newPin}>New PIN</button>
    {message && <span className="small muted"> {message}</span>}
  </>;
}

function ReadState({ label, query }: { label: string; query: { loading: boolean; error: string | null; reload: () => void } }) {
  if (query.loading) return <p role="status">Loading {label}…</p>;
  return query.error ? <p role="alert" className="notice error">Could not load {label}.{" "}
    <button type="button" className="secondary small" onClick={query.reload}>Retry</button></p> : null;
}

export function RestaurantTeam({ merchantId, openInvites, openRegister, openKitchen }: {
  merchantId: string; openInvites: () => void; openRegister: () => void; openKitchen: () => void;
}) {
  const id = encodeURIComponent(merchantId);
  const base = `/v1/merchants/${id}`;
  const members = useApiQuery<Member[]>(`${base}/members`);
  const branches = useApiQuery<BranchView[]>(`${base}/branches`);
  const invites = useApiQuery<Invite[]>(`${base}/waiter-invites`);
  const cashiers = useApiQuery<CashierEntry[]>(`/v1/pos/cashiers/merchant/${id}`);
  const day = todayInAccra();
  const report = useApiQuery<DailyReport>(`/v1/pos/reports/daily?merchantId=${id}&date=${day}`);
  const shifts = report.data?.merchantId === merchantId && report.data.businessDate === day ? report.data.shiftCash.shifts : null;
  const branchName = (branch: string | null) => restaurantBranchLabel(branch, branches.data);
  return <>
    <div className="flex-row">
      <button type="button" className="secondary" onClick={openInvites}>Manage waiter invitations</button>
      <button type="button" className="secondary" onClick={openRegister}>Open register setup</button>
      <button type="button" className="secondary" onClick={openKitchen}>Manage kitchen devices</button>
      <button type="button" className="secondary" onClick={() => { members.reload(); branches.reload(); invites.reload(); cashiers.reload(); report.reload(); }}>Refresh team</button>
    </div>
    <ReadState label="branch names" query={branches} />
    <section className="panel">
      <h2>Restaurant accounts</h2>
      <p>These are the accounts with a role in this restaurant.</p>
      <ReadState label="restaurant accounts" query={members} />
      {members.data?.length === 0 && <p>No accounts are listed.</p>}
      {!!members.data?.length && <div className="table-wrap"><table className="grid">
        <thead><tr><th>Account</th><th>Role</th><th>Branch</th></tr></thead>
        <tbody>{members.data.map((m) => <tr key={m.subject}>
          <td className="mono">{m.subject}</td><td>{roleLabels[m.role] ?? m.role}</td>
          <td>{m.branchId ? branchName(m.branchId) : "All branches"}</td>
        </tr>)}</tbody>
      </table></div>}
    </section>
    <section className="panel">
      <h2>Pending waiter invitations</h2>
      <ReadState label="waiter invitations" query={invites} />
      {invites.data?.length === 0 && <p>No invitations pending.</p>}
      {!!invites.data?.length && <ul>{invites.data.map((i) => <li key={i.id}>
        {i.email} · {branchName(i.branchId)} · expires {new Date(i.expiresAt).toLocaleString(config.defaultLocale, { timeZone: config.defaultTimezone })}
      </li>)}</ul>}
    </section>
    <section className="panel">
      <h2>Registered till staff</h2>
      <p>These are POS registrations, separate from the sign-in accounts above.</p>
      <ReadState label="registered till staff" query={cashiers} />
      {cashiers.data?.length === 0 && <p>No till staff registered.</p>}
      {!!cashiers.data?.length && <div className="table-wrap"><table className="grid">
        <thead><tr><th>Name</th><th>Till role</th><th>Status</th><th>Actions</th></tr></thead>
        <tbody>{cashiers.data.map((c) => <tr key={c.id}><td>{c.name}</td>
          <td>{roleLabels[c.role] ?? c.role}{c.manager && c.role !== "MANAGER" ? " · manager access" : ""}</td>
          <td>{c.active ? "Active" : "Inactive"}</td>
          <td><CashierActions cashier={c} reload={cashiers.reload} /></td></tr>)}</tbody>
      </table></div>}
    </section>
    <section className="panel">
      <h2>Cashier shifts today</h2>
      <p>{day} · {config.defaultTimezone}. This shows POS shift records, not staff attendance.</p>
      <ReadState label="cashier shifts" query={report} />
      {shifts?.length === 0 && <p>No shifts recorded today.</p>}
      {!!shifts?.length && <div className="table-wrap"><table className="grid">
        <thead><tr><th>Cashier</th><th>Branch</th><th>Shift</th></tr></thead>
        <tbody>{shifts.map((shift) => <tr key={shift.shiftId}><td>{shift.cashierName ?? "Name unavailable"}</td>
          <td>{branchName(shift.branchId)}</td><td>{shift.status === "OPEN" ? "Open" : shift.status === "CLOSED" ? "Closed" : shift.status}</td></tr>)}</tbody>
      </table></div>}
    </section>
  </>;
}
