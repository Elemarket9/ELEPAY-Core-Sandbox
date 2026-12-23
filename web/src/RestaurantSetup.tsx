import {useEffect, useRef, useState, type FormEvent} from "react";
import { api } from "./api";
import { useApiQuery } from "./useApiQuery";
import { waiterInviteLink } from "./restaurantSetupLinks";

export type Branch = { id: string; name: string; active: boolean };
type Pending = {id: string; email: string; branchId: string; expiresAt: string};
type Issued = {id: string; token: string; expiresAt: string};

/** A typed percentage as hundredths of a percent, or null when it is not a rate from 0 to 50. */
export function taxBpsFrom(percent: string): number | null {
  if (!/^\d{1,2}(\.\d{1,2})?$/.test(percent.trim())) return null;
  const bps = Math.round(Number(percent) * 100);
  return bps <= 5000 ? bps : null;
}

export function PendingWaiterInvitesReadStatus({ loading, error, count, retry }: {
  loading: boolean; error: string | null; count: number | null; retry: () => void;
}) {
  if (loading) return <p role="status">Loading pending waiter invitations…</p>;
  if (error) return <p className="notice error" role="alert">Could not load pending waiter invitations.{" "}
    <button type="button" className="secondary small" onClick={retry}>Retry invitation list</button>
  </p>;
  return count === 0 ? <p className="muted">No waiter invitations pending.</p> : null;
}

export function BranchSetupPanel({branches, loaded, readError, busy, name, setName, retry, add}: {
  branches: Branch[]; loaded: boolean; readError: string; busy: boolean; name: string;
  setName: (name: string)=>void; retry: ()=>void; add: (e: FormEvent)=>void;
}) {
  return <section className="panel">
    <h3>Branches</h3>
    <p className="muted">Manage locations under this restaurant account.</p>
    {readError ? <p role="alert">Could not load branches. <button type="button" onClick={retry}>Retry branches</button></p>
      : !loaded ? <p role="status">Loading branches…</p>
      : branches.length ? <ul>{branches.map(b=><li key={b.id}>{b.name}</li>)}</ul>
      : <p>Add your first branch before inviting staff.</p>}
    {loaded && !readError && <form onSubmit={add}>
      <label>Branch name<input value={name} maxLength={100} required disabled={busy} onChange={e=>setName(e.target.value)} /></label>
      <button type="submit" disabled={busy||!name.trim()}>Add branch</button>
    </form>}
  </section>;
}

export function RestaurantSetup({ merchantId, openMenu, openFloor, openKitchen, openRegister }: {
  merchantId: string; openMenu?: () => void; openFloor: () => void; openKitchen: () => void; openRegister: () => void;
}) {
  const encodedId = encodeURIComponent(merchantId);
  const base = `/v1/merchants/${encodedId}/waiter-invites`;
  const [branches, setBranches] = useState<Branch[]>([]);
  const pending = useApiQuery<Pending[]>(base);
  const [branchId, setBranchId] = useState("");
  const [email, setEmail] = useState("");
  const [branchName,setBranchName] = useState("");
  const [branchesLoaded,setBranchesLoaded] = useState(false);
  const [branchReadError,setBranchReadError] = useState("");
  const [branchRevision,setBranchRevision] = useState(0);
  const [taxError, setTaxError] = useState("");
  const [taxRevision, setTaxRevision] = useState(0);
  const [issued, setIssued] = useState<Issued|null>(null);
  const [busy, setBusy] = useState(false);
  const [notice, setNotice] = useState("");
  const [error, setError] = useState("");
  const [taxPercent, setTaxPercent] = useState("");
  const running = useRef(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    let live = true;
    setBranchesLoaded(false); setBranchReadError("");
    api<Branch[]>(`/v1/merchants/${encodedId}/branches`).then(rows => {
      if (!live) return;
      const open = rows.filter(b => b.active);
      setBranches(open); setBranchId(selected => open.some(b => b.id === selected) ? selected : open.length === 1 ? open[0].id : ""); setBranchesLoaded(true);
    }).catch(e => { if (live) setBranchReadError(e instanceof Error ? e.message : String(e)); });
    return () => {live = false; mounted.current = false;};
  }, [encodedId, branchRevision]);

  useEffect(() => {
    let live = true;
    setTaxError("");
    api<{tableTaxBps:number}>(`/v1/pos/settings/${encodedId}`).then(s => {
      if (live) setTaxPercent(String(s.tableTaxBps / 100));
    }).catch(e => {
      if (live) setTaxError(e instanceof Error ? e.message : String(e));
    });
    return () => { live = false; };
  }, [encodedId, taxRevision]);

  async function run(action: () => Promise<void>) {
    if (running.current) return;
    running.current = true; setBusy(true); setError(""); setNotice("");
    try { await action(); }
    catch (e) { if (mounted.current) setError(e instanceof Error ? e.message : "Could not finish the request."); }
    finally { running.current = false; if (mounted.current) setBusy(false); }
  }

  function create(e: FormEvent) {
    e.preventDefault();
    if (!branchesLoaded || !branches.some(b=>b.id===branchId)) return;
    void run(async () => {
      const recipient = email.trim();
      const result = await api<Issued>(base, {body:{branchId,email:recipient}});
      if (!mounted.current) return;
      setIssued(result);
      pending.reload();
      setNotice("Invite created. Share the link privately with this waiter.");
    });
  }

  const link = issued ? waiterInviteLink(window.location.origin, issued.token) : "";
  const hasBranch = branchesLoaded && branches.length > 0;
  return <div aria-label="Restaurant setup checklist">
    <section className="panel" style={{ marginBottom: "1rem" }}>
      <div className="flex-between" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
        <div>
          <h3 style={{ margin: 0 }}>Go-live readiness</h3>
          <p className="small muted" style={{ margin: "0.2rem 0 0" }}>
            Follow these steps in order, then record one test shift from waiter order to kitchen ticket, receipt, and closeout.
          </p>
        </div>
        <span className={`tag ${hasBranch ? "active" : "pending"}`}>
          {hasBranch ? `${branches.length} branch${branches.length === 1 ? "" : "es"} ready` : "Step 1: add a branch"}
        </span>
      </div>
    </section>

    {notice && <p className="notice ok" role="status">{notice}</p>}
    {error && <p className="notice error" role="alert">{error}</p>}

    <div className="cards">
      <BranchSetupPanel branches={branches} loaded={branchesLoaded} readError={branchReadError} busy={busy}
        name={branchName} setName={setBranchName} retry={()=>setBranchRevision(n=>n+1)} add={e=>{
          e.preventDefault();
          const name=branchName.trim(); if(!name || !branchesLoaded || branchReadError)return;
          void run(async()=>{
            const added=await api<Branch>(`/v1/merchants/${encodedId}/branches`,{body:{name}});
            if(!mounted.current)return;
            setBranches(current=>[...current.filter(b=>b.id!==added.id),added]);setBranchId(added.id);setBranchName("");setNotice("Branch added.");
          });
        }} />
      <section className="panel">
        <h3>1. Menu &amp; floor tables</h3>
        <p className="muted">Add your menu items and set up dining tables per branch before inviting waiters.</p>
        <div className="flex-row" style={{ flexWrap: "wrap", gap: "0.5rem" }}>
          {openMenu && <button type="button" className="secondary" onClick={openMenu}>Set up menu items</button>}
          <button type="button" onClick={openFloor}>Set up branch tables</button>
        </div>
      </section>
      <section className="panel">
        <h3>2. Pair a kitchen display</h3>
        <p className="muted">Choose a station and show the tablet a one-time QR code. No manager login is stored on the tablet.</p>
        <button type="button" onClick={openKitchen}>Open kitchen pairing</button>
      </section>
      <section className="panel">
        <h3>3. Open the POS register</h3>
        <p className="muted">Use the register to configure the terminal, sign in as cashier and open a shift.</p>
        <button type="button" onClick={openRegister}>Open POS register</button>
      </section>
      <section className="panel">
        <h3>4. Invite a waiter</h3>
        <p className="muted">They sign in with the verified email you enter. The invite expires after 24 hours and grants waiter access only to the selected branch.</p>
        <form onSubmit={create}>
          <label>Waiter email<input type="email" required maxLength={254} value={email} onChange={e=>setEmail(e.target.value)} disabled={busy} /></label>
          <label>Branch<select value={branchId} onChange={e=>setBranchId(e.target.value)} required disabled={busy||!branchesLoaded||branches.length===0}>
            <option value="">Choose an active branch</option>
            {branches.map(b=><option key={b.id} value={b.id}>{b.name}</option>)}
          </select></label>
          <button type="submit" disabled={busy||!branchesLoaded||!branches.some(b=>b.id===branchId)}>Create waiter invite</button>
        </form>
        {issued && <div style={{ marginTop: "0.75rem" }}>
          <label>Private invite link<input value={link} readOnly /></label>
          <button type="button" className="secondary" onClick={() => {
            if (!navigator.clipboard) { setNotice("Select and copy the private link above."); return; }
            void navigator.clipboard.writeText(link).then(()=>setNotice("Invite link copied.")).catch(()=>setNotice("Select and copy the private link above."));
          }}>Copy invite link</button>
        </div>}
        <PendingWaiterInvitesReadStatus loading={pending.loading} error={pending.error}
          count={pending.data?.length ?? null} retry={pending.reload} />
        {!!pending.data?.length&&<details>
          <summary>Pending waiter invites ({pending.data.length})</summary>
          <ul>{pending.data.map(i => <li key={i.id}>
            {i.email} · {branches.find(b => b.id === i.branchId)?.name ?? "Branch"} · expires {new Date(i.expiresAt).toLocaleString()}
            {" "}<button type="button" className="secondary small" disabled={busy}
              onClick={()=>void run(async()=>{
                await api(base+"/"+encodeURIComponent(i.id),{method:"DELETE"});
                if (!mounted.current) return;
                pending.reload();
                setIssued(active=>active?.id===i.id?null:active);
                setNotice("Invite revoked.");
              })}>Revoke invite for {i.email}</button>
          </li>)}</ul>
        </details>}
      </section>
      <section className="panel">
        <h3>5. Tax on table orders</h3>
        <p className="muted">Added to orders that waiters take at the table. Leave it at 0 if your menu prices already include tax.</p>
        {taxError && (
          <p className="notice error" role="alert">
            Could not load tax settings. {taxError}{" "}
            <button type="button" className="secondary small" onClick={() => setTaxRevision(n => n + 1)}>Retry</button>
          </p>
        )}
        <form onSubmit={e=>{
          e.preventDefault();
          const taxBps=taxBpsFrom(taxPercent);
          if(taxBps===null){setError("Enter a tax rate from 0 to 50, with up to two decimals.");return;}
          void run(async()=>{
            await api(`/v1/pos/settings/${encodedId}/table-tax`,{method:"PUT",body:{taxBps}});
            if(mounted.current)setNotice("Tax saved. It applies to new table orders.");
          });
        }}>
          <label>Tax rate (%)<input inputMode="decimal" value={taxPercent} disabled={busy} onChange={e=>setTaxPercent(e.target.value)} /></label>
          <button type="submit" disabled={busy||taxPercent===""}>Save tax rate</button>
        </form>
      </section>
    </div>
  </div>;
}
