import { BrandMark } from "./ui/Icons";
import { kitchenLaunchPath } from "./kds/setup";
import { RestaurantTeam } from "./RestaurantTeam";
import { useRef, useState, type FormEvent } from "react";
import { api, ApiError, newKey } from "./api";
import { signOut } from "./auth";
import { config } from "./config";
import { formatMoney } from "./money";
import { EndOfDayReconciliation } from "./pos/LaunchViews";
import { FloorPlanView } from "./pos/FloorPlanView";
import { type DailyReport } from "./pos/reportingHelpers";
import { KitchenSetup, OrdersAndReceipts } from "./Merchant";
import { InventoryAndStock, PosRegister } from "./MerchantTools";
import { RestaurantSetup } from "./RestaurantSetup";
import { useApiQuery } from "./useApiQuery";
import { RESTAURANT_APPLY_PATH, RESTAURANT_MANAGER_PATH, restaurantManagerMemberships, restaurantMemberForLink,
  restaurantSetupPath, restaurantWorkspaceStatus, type RestaurantMembership } from "./restaurantManagerRoutes";

const tabs = [
  ["home", "Today"], ["setup", "Finish setup"], ["team", "Team"], ["menu", "Menu & stock"], ["floor", "Tables"],
  ["kitchen", "Kitchen"], ["register", "Register setup"], ["orders", "Orders & receipts"], ["close", "Closeout"],
] as const;
type Tab = typeof tabs[number][0];

export function RestaurantManager({ applicant }: { applicant: boolean }) {
  const query = useApiQuery<RestaurantMembership[]>("/v1/merchants");
  const params = new URLSearchParams(window.location.search);
  const wanted = params.get("restaurant");
  const [selected, setSelected] = useState(wanted);
  const managed = restaurantManagerMemberships(query.data ?? []);
  const merchant = restaurantMemberForLink(query.data ?? [], selected);
  const pending = managed.find((member) => member.status === "pending_review");
  const approved = managed.find((member) => member.status === "active");

  return <>
    <header className="app-header shell-merchant">
      <a className="brand" href={RESTAURANT_MANAGER_PATH}>
        <BrandMark size={26} />
        <span>ELEPAY Restaurant Manager</span>
        <span className="brand-context badge-merchant">{applicant ? "Apply" : "Pilot"}</span>
      </a>
      <button className="link nav-signout" type="button" onClick={() => void signOut().then(() => window.location.assign(window.location.href))}>Sign out</button>
    </header>
    <main className={applicant || !merchant ? "narrow" : "workspace-main"}>
      {query.loading && <p role="status">Loading your restaurants…</p>}
      {query.error && <p className="notice error" role="alert">Could not load your restaurants.{" "}
        <button type="button" className="secondary small" onClick={query.reload}>Retry</button></p>}
      {query.data && (applicant
        ? pending
          ? <ApplicationStatus merchant={pending} reload={query.reload} />
          : approved ? <div className="panel"><h1>Your restaurant is approved</h1>
              <a href={restaurantSetupPath(approved.id)}>Finish setup for {approved.tradingName}</a></div>
            : <RestaurantApplication />
        : <>
          {managed.length > 1 && <label>Restaurant<select value={merchant?.id ?? ""} onChange={(e) => setSelected(e.target.value)}>
            {!merchant && <option value="" disabled>Choose a restaurant</option>}
            {managed.map((m) => <option key={m.id} value={m.id}>{m.tradingName}</option>)}
          </select></label>}
          {!merchant && (selected
            ? <p role="alert">This restaurant workspace isn’t available to your account.{" "}
                <a href={RESTAURANT_MANAGER_PATH}>See your restaurants</a></p>
            : <><h1>No restaurant workspace yet</h1><p>Apply under the account you want to use as the restaurant owner.</p>
                <a href={RESTAURANT_APPLY_PATH}>Apply for the restaurant pilot</a></>)}
          {merchant && restaurantWorkspaceStatus(merchant) !== "active" && <ApplicationStatus merchant={merchant} reload={query.reload} />}
          {merchant && restaurantWorkspaceStatus(merchant) === "active" && <RestaurantWorkspace key={merchant.id}
            merchant={merchant} startSetup={params.get("view") === "setup"} />}
        </>)}
    </main>
  </>;
}

function ApplicationStatus({ merchant, reload }: { merchant: RestaurantMembership; reload: () => void }) {
  const status = restaurantWorkspaceStatus(merchant);
  return <div className="panel">
    <h1>{merchant.tradingName}</h1>
    {status === "pending" ? <p role="status">Application received. ELEPAY Ops will review it before you can set up your restaurant.</p>
      : <p role="status">Restaurant Manager is not active. Contact the ELEPAY pilot team for help.</p>}
    <button type="button" className="secondary" onClick={reload}>Check application status</button>
  </div>;
}

type PilotForm = { legalName: string; tradingName: string; contactPhone: string; contactEmail: string; registrationNumber: string };
const fields: Array<{ id: keyof PilotForm; label: string; max: number; type?: string; required?: boolean }> = [
  { id: "tradingName", label: "Restaurant name", max: 100, required: true },
  { id: "legalName", label: "Registered business or owner name", max: 200, required: true },
  { id: "contactPhone", label: "Contact phone", max: 40, type: "tel", required: true },
  { id: "contactEmail", label: "Contact email (optional)", max: 200, type: "email" },
  { id: "registrationNumber", label: "Business registration number (optional)", max: 50 },
];

function RestaurantApplication() {
  const [form, setForm] = useState<PilotForm>({ legalName: "", tradingName: "", contactPhone: "", contactEmail: "", registrationNumber: "" });
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [uncertain, setUncertain] = useState(false);
  const running = useRef(false);
  const key = useRef<string | null>(null);
  async function submit(e: FormEvent) {
    e.preventDefault();
    if (running.current) return;
    const body = {
      kind: "merchant", legalName: form.legalName.trim(), tradingName: form.tradingName.trim(),
      contactPhone: form.contactPhone.trim(), contactEmail: form.contactEmail.trim() || null,
      registrationNumber: form.registrationNumber.trim() || null,
    };
    if (!body.legalName || !body.tradingName || !body.contactPhone) { setError("Enter the restaurant name, legal name and contact phone."); return; }
    key.current ??= newKey();
    running.current = true;
    setBusy(true);
    setError("");
    try {
      const saved = await api<RestaurantMembership>("/v1/merchants/restaurant-pilot", { body, idempotencyKey: key.current });
      window.location.assign(restaurantSetupPath(saved.id));
    } catch (err) {
      const retrySame = !(err instanceof ApiError) || err.status >= 500 || [408, 409, 425, 429].includes(err.status);
      if (!retrySame && !uncertain) key.current = null;
      setUncertain(uncertain || retrySame);
      setError(uncertain || retrySame ? "We couldn’t confirm the submission. Retry the same application or check your restaurant status."
        : (err instanceof Error ? err.message : "Could not submit the application."));
    } finally {
      running.current = false;
      setBusy(false);
    }
  }
  return <form className="panel" onSubmit={(e) => void submit(e)}>
    <h1>Join the ELEPAY restaurant pilot</h1>
    <p>Apply as the restaurant owner. The pilot records sales and payments you receive directly, without ELEPAY holding your funds.</p>
    {fields.map(({ id, label, max, type, required }) => <label key={id}>{label}
      <input required={required} type={type ?? "text"} maxLength={max} value={form[id]} readOnly={busy || uncertain}
        onChange={(e) => setForm((f) => ({ ...f, [id]: e.target.value }))} />
    </label>)}
    {error && <p role="alert" className="notice error">{error}</p>}
    <div className="flex-row">
      <button type="submit" disabled={busy}>{busy ? "Submitting…" : uncertain ? "Retry same application" : "Submit application"}</button>
      <a href={RESTAURANT_MANAGER_PATH}>Check restaurant status</a>
    </div>
  </form>;
}

function RestaurantWorkspace({ merchant, startSetup }: { merchant: RestaurantMembership; startSetup: boolean }) {
  const [tab, setTab] = useState<Tab>(startSetup ? "setup" : "home");
  const options = useApiQuery<{ merchantId: string; custodyMode: string }>(`/v1/pos/payment-options?merchantId=${encodeURIComponent(merchant.id)}`);
  if (options.loading) return <p role="status">Checking restaurant tools…</p>;
  if (options.error) return <p role="alert" className="notice error">Could not load restaurant tools.{" "}
    <button type="button" className="secondary small" onClick={options.reload}>Retry</button></p>;
  if (options.data?.merchantId !== merchant.id || options.data.custodyMode !== "NON_CUSTODIAL") {
    return <p role="alert" className="notice error">This restaurant is not set up for the non-custodial pilot. Contact the ELEPAY pilot team.</p>;
  }
  const id = merchant.id;
  return <div className="workspace-shell">
    <aside className="workspace-sidebar" aria-label="Restaurant Manager">
      <div className="sidebar-context">
        <div className="sidebar-context-title">{merchant.tradingName}</div>
        <div className="sidebar-context-meta">
          <span className="tag active">Restaurant Manager</span>
          <span className="tag info">Direct pay</span>
        </div>
      </div>
      <nav className="sidebar-nav">{tabs.map(([value, label]) => <button key={value} type="button" className={`sidebar-btn${tab === value ? " active" : ""}`}
        aria-pressed={tab === value} onClick={() => setTab(value)}>{label}</button>)}</nav>
    </aside>
    <section className="workspace-content">
      <div className="page-header">
        <div>
          <h1 style={{ marginBottom: "0.15rem" }}>{tabs.find(([value]) => value === tab)?.[1]}</h1>
          <p className="page-header-subtitle">{merchant.tradingName} · Non-custodial restaurant workspace</p>
        </div>
        {tab !== "kitchen" && (
          <a href={kitchenLaunchPath(id)} className="code-chip" style={{ textDecoration: "none" }}>Open kitchen display</a>
        )}
      </div>
      {tab === "home" && <Today merchantId={id} openSetup={() => setTab("setup")} />}
      {tab === "setup" && <>
        <p>Set up your branch, menu, staff and devices, then test one order from waiter to kitchen to receipt and closeout.</p>
        <RestaurantSetup merchantId={id} openMenu={() => setTab("menu")} openFloor={() => setTab("floor")} openKitchen={() => setTab("kitchen")} openRegister={() => setTab("register")} />
      </>}
      {tab === "team" && <RestaurantTeam merchantId={id} openInvites={() => setTab("setup")}
        openRegister={() => setTab("register")} openKitchen={() => setTab("kitchen")} />}
      {tab === "menu" && <InventoryAndStock merchantId={id} />}
      {tab === "floor" && <FloorPlanView merchantId={id} canManageBranches />}
      {tab === "kitchen" && <>
        <div className="flex-row" style={{ marginBottom: "0.85rem" }}>
          <a href={kitchenLaunchPath(id)}><button type="button" className="small">Open kitchen display</button></a>
        </div>
        <KitchenSetup merchantId={id} canManage />
      </>}
      {tab === "register" && <PosRegister merchant={merchant} />}
      {tab === "orders" && <OrdersAndReceipts merchantId={id} />}
      {tab === "close" && <EndOfDayReconciliation merchantId={id} />}
    </section>
  </div>;
}

export function restaurantTodayReportPath(merchantId: string): string {
  // Leaving the date unset lets the report service select today's Ghana business day.
  return `/v1/pos/reports/daily?${new URLSearchParams({ merchantId })}`;
}

export function restaurantTodayReport(report: DailyReport | null, merchantId: string): DailyReport | null {
  return report?.merchantId === merchantId && report.branchId === null && !!report.businessDate ? report : null;
}

function Today({ merchantId, openSetup }: { merchantId: string; openSetup: () => void }) {
  const query = useApiQuery<DailyReport>(restaurantTodayReportPath(merchantId));
  const report = restaurantTodayReport(query.data, merchantId);
  const noActivityYet = !!report && report.sales.totalCollectedPesewas === 0 && report.sales.openOrderCount === 0
    && report.shiftCash.openShiftCount === 0 && report.shiftCash.closedShiftCount === 0;
  return <div className="panel">
    {report && <p>Business day: {report.businessDate} · {report.timezone || config.defaultTimezone}</p>}
    <button type="button" className="secondary small" onClick={query.reload} disabled={query.loading}>Refresh today’s totals</button>
    {query.loading && <p role="status">Loading today’s activity…</p>}
    {query.error && <p className="notice error" role="alert">Today’s activity could not load.</p>}
    {query.data && !report && <p className="notice error" role="alert">Today’s report didn’t match this restaurant. Try refreshing.</p>}
    {report && <dl>
      <dt>Payments recorded</dt><dd>{formatMoney(report.sales.totalCollectedPesewas)}</dd>
      <dt>Open orders</dt><dd>{report.sales.openOrderCount}</dd>
      <dt>Open cashier shifts</dt><dd>{report.shiftCash.openShiftCount}</dd>
      <dt>Closed cashier shifts</dt><dd>{report.shiftCash.closedShiftCount}</dd>
    </dl>}
    {noActivityYet && (
      <p className="notice info" style={{ marginTop: "1rem" }}>
        No sales or shifts recorded today. New to ELEPAY?{" "}
        <button type="button" className="link" onClick={openSetup}>Review your setup checklist</button>{" "}
        to finish branches, menu, kitchen display, POS register, and waiter invites.
      </p>
    )}
  </div>;
}
