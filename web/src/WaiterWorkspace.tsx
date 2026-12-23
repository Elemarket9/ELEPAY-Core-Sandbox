import {useEffect,useRef,useState} from "react";
import {api, ApiError, newKey} from "./api";
import {config} from "./config";
import {formatMoney} from "./money";

type Merchant={id:string;tradingName:string;role:string};
type Table={id:string;tableNumber:string;status:string;currentOrderId:string|null;ownedByMe:boolean};
type Item={variantId:string;name:string;pricePesewas:number};
type Order={orderId:string;tableNumber:string;orderNumber:string;kitchenStatus:string;orderStatus:string;totalPesewas:number;billRequested:boolean};
type Colleague={orderId:string;tableNumber:string;orderNumber:string;takenBy:string|null;kitchenStatus:string;totalPesewas:number};
type Guest={id:string;tableNumber:string;totalPesewas:number;items:{variantId:string;name:string;quantity:number;notes:string|null}[]};
type Line={variantId:string;quantity:number;notes:string;course:string};
type Draft={merchant:string;tableId:string;orderId:string|null;items:Line[];notes:string;key:string};
const errorText=(e:unknown)=>e instanceof Error?e.message:String(e);
const draftKey=(merchant:string,subject:string)=>"elepay.waiter.pending."+merchant+"."+subject;

export async function confirmWaiterSend(orderNumber: string, refresh: () => Promise<void>, announce: (text: string) => void): Promise<void> {
 const sent = "Sent to kitchen: " + orderNumber;
 announce(sent);
 try { await refresh(); }
 catch { announce(sent + ". The list could not refresh yet; don’t send the order again."); }
}

export function initialWaiterRestaurant(waiters: ReadonlyArray<{id:string}>, requested: string | null): string {
 if (requested !== null) return waiters.find(row => row.id === requested)?.id ?? "";
 return waiters[0]?.id ?? "";
}

export function WaiterWorkspace({subject}:{subject:string}){
 const [requested]=useState(()=>new URLSearchParams(window.location.search).get("shop"));
 const [members,setMembers]=useState<Merchant[]>([]),[chosen,select]=useState(""),[error,setError]=useState(""),[loading,setLoading]=useState(true);
 useEffect(()=>{let live=true;api<Merchant[]>("/v1/merchants").then(rows=>{
   if(!live)return;
   const waiters=rows.filter(row=>row.role==="waiter");
   setMembers(waiters);select(initialWaiterRestaurant(waiters,requested));
 }).catch(e=>{if(live)setError(errorText(e));}).finally(()=>{if(live)setLoading(false);});return()=>{live=false;};},[requested]);
 const merchant=members.find(x=>x.id===chosen);
 return <main className="narrow">
  <div className="page-header" style={{marginBottom:"1rem"}}>
   <div>
    <span className="tag active" style={{marginBottom:"0.35rem"}}>Waiter</span>
    <h1 style={{marginBottom:"0.15rem"}}>Waiter workspace</h1>
    <p className="page-header-subtitle">Send orders to the kitchen. Waiters do not take payments.</p>
   </div>
  </div>
  {error&&<p className="notice error" role="alert">{error}</p>}
  {(members.length>1 || (!merchant && members.length>0))&&<label>Restaurant<select value={chosen} onChange={e=>select(e.target.value)}>
   {!merchant&&<option value="" disabled>Choose a restaurant</option>}
   {members.map(x=><option key={x.id} value={x.id}>{x.tradingName}</option>)}
  </select></label>}
  {merchant&&<><p><strong>{merchant.tradingName}</strong></p><Orders key={merchant.id+":"+subject} merchant={merchant} subject={subject}/></>}
  {loading&&<p role="status">Loading waiter access…</p>}
  {!loading&&!merchant&&!error&&(requested!==null
   ? <p role="alert" className="notice error">This restaurant’s waiter workspace isn’t available to your account. {members.length>0
     ? "Choose a restaurant above to open a different workspace."
     : "Check that you signed in with the invited account, or ask your manager for help."}</p>
   : <p className="muted">Ask your restaurant manager for a branch-specific waiter invitation.</p>)}
 </main>;
}

function Orders({merchant,subject}:{merchant:Merchant;subject:string}){
 const base="/v1/restaurant/waiter/"+merchant.id;
 const [tables,setTables]=useState<Table[]>([]),[menu,setMenu]=useState<Item[]>([]),[orders,setOrders]=useState<Order[]>([]);
 const [initialLoading,setInitialLoading]=useState(true);
 const [selected,select]=useState(""),[lines,setLines]=useState<Line[]>([]),[notes,setNotes]=useState("");
 const [pending,setPending]=useState<Draft|null>(()=>{try{const raw=sessionStorage.getItem(draftKey(merchant.id,subject));return raw?JSON.parse(raw) as Draft:null;}catch{return null;}});
 const [message,setMessage]=useState(""),[messageTone,setMessageTone]=useState<"ok"|"error">("ok"),[busy,setBusy]=useState(false);
 const [others,setOthers]=useState<Colleague[]>([]);
 const [guests,setGuests]=useState<Guest[]>([]);
 const known=useRef(new Map<string,string>());
 const running=useRef(false);
 const lastPollFailed=useRef(false);
 function announce(text:string,tone:"ok"|"error"="ok"){setMessageTone(tone);setMessage(text);}
 /** An order that leaves the list without this waiter closing it was cancelled, moved or taken over. */
 function showOrders(next:Order[]){
  const open=new Set(next.map(o=>o.orderId));
  const gone=[...known.current].filter(([id])=>!open.has(id)).map(([,table])=>"Table "+table);
  known.current=new Map(next.map(o=>[o.orderId,o.tableNumber]));
  setOrders(next);
  if(gone.length)announce(gone.join(", ")+": this order is no longer yours. The kitchen cancelled it, or it was moved or taken over.","error");
 }
 async function refresh(){const data=await Promise.all([api<Table[]>(base+"/tables"),api<Item[]>(base+"/menu"),api<Order[]>(base+"/orders"),api<Colleague[]>(base+"/colleague-orders"),api<Guest[]>(base+"/guest-requests")]);setGuests(data[4]);setTables(data[0]);setMenu(data[1]);showOrders(data[2]);setOthers(data[3]);lastPollFailed.current=false;}
 useEffect(()=>{let open=true;let timer:number|undefined;async function tick(){
  try{const data=await Promise.all([api<Table[]>(base+"/tables"),api<Item[]>(base+"/menu"),api<Order[]>(base+"/orders"),api<Colleague[]>(base+"/colleague-orders"),api<Guest[]>(base+"/guest-requests")]);
   if(open){setGuests(data[4]);setTables(data[0]);setMenu(data[1]);showOrders(data[2]);setOthers(data[3]);if(lastPollFailed.current){lastPollFailed.current=false;setMessage("");}}
  }catch(e){if(open){lastPollFailed.current=true;announce(errorText(e),"error");}}
  finally{if(open)setInitialLoading(false);}
  if(open)timer=window.setTimeout(()=>void tick(),config.waiterPollIntervalMs);
 }void tick();return()=>{open=false;window.clearTimeout(timer);};},[base]);
 const table=tables.find(x=>x.id===selected);
 function update(id:string,patch:Partial<Line>){
  setLines(prev=>{const line=prev.find(x=>x.variantId===id)??{variantId:id,quantity:0,course:"MAIN",notes:""};const next={...line,...patch};return [...prev.filter(x=>x.variantId!==id),...(next.quantity>0?[next]:[])];});
 }
 async function submit(){
  if(running.current||(!pending&&(!table||!lines.length)))return;
  const data=pending??{merchant:merchant.id,tableId:table!.id,orderId:table!.currentOrderId,items:lines,notes,key:newKey()};
  if(data.merchant!==merchant.id)return;
  running.current=true;setBusy(true);setMessage("");
  try{
   sessionStorage.setItem(draftKey(merchant.id,subject),JSON.stringify(data));setPending(data);
   const path=data.orderId?`/orders/${data.orderId}/items`:"/orders";
   const payload=data.orderId?{items:data.items,notes:data.notes}:{tableId:data.tableId,items:data.items,notes:data.notes};
   const response=await api<{orderNumber:string}>(base+path,{body:payload,idempotencyKey:data.key});
   sessionStorage.removeItem(draftKey(merchant.id,subject));setPending(null);setLines([]);setNotes("");select("");
   await confirmWaiterSend(response.orderNumber, refresh, (text)=>announce(text,"ok"));
  }catch(e){
   if(e instanceof ApiError&&[400,403,404].includes(e.status)){sessionStorage.removeItem(draftKey(merchant.id,subject));setPending(null);}
   announce(errorText(e),"error");
  }finally{running.current=false;setBusy(false);}
 }
 async function action(o:Order,kind:"served"|"bill"|"close-table"){
  if(running.current)return;running.current=true;setBusy(true);
  try{await api(base+`/orders/${o.orderId}/${kind}`,{method:"POST",idempotencyKey:newKey()});if(kind==="close-table")known.current.delete(o.orderId);announce("Order updated","ok");await refresh();}
  catch(e){announce(errorText(e),"error");}finally{running.current=false;setBusy(false);}
 }
 async function answer(g:Guest,kind:"accept"|"decline"){
  if(running.current)return;running.current=true;setBusy(true);
  try{await api(base+`/guest-requests/${g.id}/${kind}`,{method:"POST"});announce(`Table ${g.tableNumber}: ${kind==="accept"?"sent to the kitchen":"declined"}.`,"ok");await refresh();}
  catch(e){announce(errorText(e),"error");}finally{running.current=false;setBusy(false);}
 }
 async function takeOver(o:Colleague){
  if(running.current||!window.confirm(`Take over table ${o.tableNumber} from ${o.takenBy??"your colleague"}?`))return;
  running.current=true;setBusy(true);
  try{await api(base+`/orders/${o.orderId}/take-over`,{method:"POST"});announce(`Table ${o.tableNumber} is now yours.`,"ok");await refresh();}
  catch(e){announce(errorText(e),"error");}finally{running.current=false;setBusy(false);}
 }
 const pendingTableLabel=pending?tables.find(t=>t.id===pending.tableId)?.tableNumber??"selected table":null;
 return <>
  {message&&<p className={`notice ${messageTone}`} role={messageTone==="error"?"alert":"status"}>{message}</p>}
  {pending&&<p className="notice warn" role="alert">An order submission for <strong>{pendingTableLabel}</strong> ({pending.items.reduce((sum,i)=>sum+i.quantity,0)} items) was not confirmed. Retry below instead of creating a duplicate order.</p>}
  {initialLoading&&<p className="muted" role="status">Loading tables, menu, and orders…</p>}
  {guests.length>0&&<><h2>Guests want to order</h2>{guests.map(g=><section key={g.id} className="card">
   <strong>Table {g.tableNumber} · {formatMoney(g.totalPesewas)}</strong>
   <ul>{g.items.map(i=><li key={i.variantId}>{i.quantity} × {i.name}{i.notes&&<> ({i.notes})</>}</li>)}</ul>
   <button disabled={busy} onClick={()=>void answer(g,"accept")}>Accept and send to kitchen</button>{" "}
   <button className="secondary" disabled={busy} onClick={()=>void answer(g,"decline")}>Decline</button>
  </section>)}</>}
  {!initialLoading&&tables.length===0&&<p className="muted">No tables are assigned to this branch yet. Ask your manager to set up the floor plan.</p>}
  <label>Table<select value={selected} onChange={e=>select(e.target.value)} disabled={busy||!!pending}><option value="">Choose a table</option>
  {tables.filter(x=>x.status==="AVAILABLE"||x.ownedByMe&&orders.some(o=>o.orderId===x.currentOrderId&&o.orderStatus==="PENDING")).map(t=><option key={t.id} value={t.id}>{t.tableNumber}</option>)}</select></label>
  <h2>Menu</h2>
  {!initialLoading&&menu.length===0&&<p className="muted">No menu items are available for this branch yet. Ask your manager to add items.</p>}
  <div className="cards">{menu.map(x=>{const l=lines.find(v=>v.variantId===x.variantId);return <section key={x.variantId} className="card">
   <strong>{x.name}</strong><p>{formatMoney(x.pricePesewas)}</p>
   <label>Quantity<input type="number" min={0} max={99} value={l?.quantity??0} disabled={busy||!!pending} onChange={e=>update(x.variantId,{quantity:Math.min(99,Math.max(0,Math.trunc(Number(e.target.value)||0)))})}/></label>
   {!!l&&<><label>Course<select disabled={busy||!!pending} value={l.course} onChange={e=>update(x.variantId,{course:e.target.value})}>{["APPETIZER","MAIN","DESSERT","BEVERAGE","SIDE"].map(c=><option key={c}>{c}</option>)}</select></label>
   <label>Item instructions<input disabled={busy||!!pending} maxLength={200} value={l.notes} onChange={e=>update(x.variantId,{notes:e.target.value})}/></label></>}
  </section>;})}</div>
  <label>Order notes<textarea value={notes} maxLength={500} disabled={busy||!!pending} onChange={e=>setNotes(e.target.value)}/></label>
  <button disabled={busy||(!pending&&(!table||!lines.length))} onClick={()=>void submit()}>{pending?"Retry the same submission":table?.currentOrderId?"Add items to table":"Send to kitchen"}</button>
  <h2>Active orders</h2>
  {!initialLoading&&orders.length===0&&<p className="muted">No active orders right now.</p>}
  {orders.map(o=><section key={o.orderId} className="card">
   <strong>Table {o.tableNumber} · {o.orderNumber}</strong><p>{o.kitchenStatus} · {o.orderStatus} · {formatMoney(o.totalPesewas)}</p>
   {o.kitchenStatus==="READY"&&<button disabled={busy} onClick={()=>void action(o,"served")}>Mark served</button>}
   {o.orderStatus==="PENDING"&&!o.billRequested&&<button disabled={busy} onClick={()=>void action(o,"bill")}>Request bill</button>}
   {o.orderStatus==="PAID"&&o.kitchenStatus==="SERVED"&&<button disabled={busy} onClick={()=>void action(o,"close-table")}>Close paid table</button>}
  </section>)}
  {others.length>0&&<><h2>Colleagues' tables</h2>{others.map(o=><section key={o.orderId} className="card">
   <strong>Table {o.tableNumber} · {o.orderNumber}</strong><p>{o.takenBy??"Another waiter"} · {o.kitchenStatus} · {formatMoney(o.totalPesewas)}</p>
   <button className="secondary" disabled={busy} onClick={()=>void takeOver(o)}>Take over</button>
  </section>)}</>}
 </>;
}
