import {useRef,useState} from "react";
import {api} from "./api";
import {waiterInviteToken,waiterInviteSessionKey} from "./restaurantSetupLinks";

export function WaiterInvite({subject}: {subject?:string}) {
  const [token,setToken]=useState(()=>{
    try{return waiterInviteToken(window.location.hash)||sessionStorage.getItem(waiterInviteSessionKey);}
    catch{return waiterInviteToken(window.location.hash);}
  });
  const [merchant,setMerchant]=useState("");
  const [busy,setBusy]=useState(false);
  const [error,setError]=useState("");
  const running=useRef(false);
  async function accept(){
    if(!token||running.current)return;
    running.current=true;setBusy(true);setError("");
    try{
      const result=await api<{merchantId:string}>("/v1/merchants/waiter-invites/accept",{body:{token}});
      try{sessionStorage.removeItem(waiterInviteSessionKey);}catch{/* storage unavailable */}
      setToken(null);setMerchant(result.merchantId);
    }catch(e){setError(e instanceof Error?e.message:"Could not accept the invitation.");}
    finally{running.current=false;setBusy(false);}
  }
  return <main className="narrow">
    <section className="panel">
      <span className="tag active" style={{ marginBottom: "0.4rem" }}>Waiter Access</span>
      <h1 style={{ marginBottom: "0.35rem" }}>Waiter invitation</h1>
      {merchant ? <p className="notice ok" role="status">Waiter access is ready. <a href={`/merchant/waiter?shop=${encodeURIComponent(merchant)}`}>Open waiter workspace</a></p>
        : token ? <><p>Accept only if your restaurant manager shared this invitation with you. It grants waiter access at one branch and does not grant payment permissions.</p>
        {subject&&<p className="muted">Signed in as <strong>{subject}</strong>.</p>}
        <button type="button" disabled={busy} onClick={()=>void accept()}>{busy?"Accepting…":"Accept waiter invitation"}</button></>
        :<p className="muted">Open the private invite link from your manager. If it expired, ask for a new one.</p>}
      {error&&<p className="notice error" role="alert">{error}</p>}
    </section>
  </main>;
}
