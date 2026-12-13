import {useEffect,useRef,useState} from "react";
import {api, ApiError, newKey} from "./api";
import {formatMoney} from "./money";
type Merchant={id:string;tradingName:string;role:string};
type Branch={id:string;name:string;active:boolean};
type Table={id:string;tableNumber:string;status:string;currentOrderId:string|null;ownedByMe:boolean};
type Item={variantId:string;name:string;pricePesewas:number};
type Order={orderId:string;tableNumber:string;orderNumber:string;kitchenStatus:string;orderStatus:string;totalPesewas:number;billRequested:boolean};
type Line={variantId:string;quantity:number;notes:string;course:string};
type Draft={merchant:string;tableId:string;orderId:string|null;items:Line[];notes:string;key:string};
const errorText=(e:unknown)=>e instanceof Error?e.message:String(e);
const draftKey=(merchant:string)=>"elepay.sandbox.waiter.pending."+merchant;

export function SandboxWaiter(){
 const [members,setMembers]=useState<Merchant[]>([]),[chosen,select]=useState(""),[error,setError]=useState("");
 useEffect(()=>{api<Merchant[]>("/v1/merchants").then(rows=>{setMembers(rows);select(rows.find(x=>x.role==="waiter")?.id??rows.find(x=>x.role==="owner")?.id??"");}).catch(e=>setError(errorText(e)));},[]);
 const merchant=members.find(x=>x.id===chosen);
 return <main className="narrow">
  <h1>Waiter workspace</h1><p className="muted">Send dummy orders to the kitchen. The waiter does not take payments.</p>
  {error&&<p role="alert">{error}</p>}
  {members.length>0&&<label>Workspace<select value={chosen} onChange={e=>select(e.target.value)}>
   {members.filter(x=>x.role==="waiter"||x.role==="owner").map(x=><option key={x.id} value={x.id}>{x.tradingName} · {x.role}</option>)}
  </select></label>}
  {merchant?.role==="waiter"&&<Orders key={merchant.id} merchant={merchant}/>}
  {merchant?.role==="owner"&&<WaiterSetup key={merchant.id} merchant={merchant}/>}
  {!merchant&&!error&&<p>A sandbox shop owner must assign you to a branch before you can take orders.</p>}
 </main>;
}

function WaiterSetup({merchant}:{merchant:Merchant}){
 const [branches,setBranches]=useState<Branch[]>([]),[branch,setBranch]=useState(""),[username,setUsername]=useState(""),[result,setResult]=useState(""),[busy,setBusy]=useState(false);
 useEffect(()=>{api<Branch[]>(`/v1/merchants/${merchant.id}/branches`).then(rows=>{const active=rows.filter(r=>r.active);setBranches(active);setBranch(active[0]?.id??"");}).catch(e=>setResult(errorText(e)));},[merchant.id]);
 return <form onSubmit={async e=>{e.preventDefault();if(busy||!branch)return;setBusy(true);setResult("");
  try{
    await api("/v1/auth/sandbox/waiter",{body:{username,merchantId:merchant.id,branchId:branch}});
    setResult("Waiter access assigned. Sign in as that tester in a separate browser session and open the Waiter workspace.");
  }catch(e){setResult(errorText(e));}finally{setBusy(false);}
 }}>
  <h2>Assign a test waiter</h2>
  <p>Create a separate sandbox account for the waiter first. Keep this owner session open for the register and kitchen.</p>
  <label>Waiter username<input required minLength={3} maxLength={32} value={username} onChange={e=>setUsername(e.target.value)}/></label>
  <label>Branch<select value={branch} onChange={e=>setBranch(e.target.value)}>{branches.map(x=><option key={x.id} value={x.id}>{x.name}</option>)}</select></label>
  <button disabled={busy||!branch}>Assign waiter access</button>
  {result&&<p role="status">{result}</p>}
 </form>;
}

function Orders({merchant}:{merchant:Merchant}){
 const base="/v1/restaurant/waiter/"+merchant.id;
 const [tables,setTables]=useState<Table[]>([]),[menu,setMenu]=useState<Item[]>([]),[orders,setOrders]=useState<Order[]>([]);
 const [selected,select]=useState(""),[lines,setLines]=useState<Line[]>([]),[notes,setNotes]=useState("");
 const [pending,setPending]=useState<Draft|null>(()=>{try{const raw=sessionStorage.getItem(draftKey(merchant.id));return raw?JSON.parse(raw) as Draft:null;}catch{return null;}});
 const [message,setMessage]=useState(""),[busy,setBusy]=useState(false);
 const running=useRef(false);
 async function refresh(){const data=await Promise.all([api<Table[]>(base+"/tables"),api<Item[]>(base+"/menu"),api<Order[]>(base+"/orders")]);setTables(data[0]);setMenu(data[1]);setOrders(data[2]);}
 useEffect(()=>{let open=true;let timer:number|undefined;async function tick(){
  try{const data=await Promise.all([api<Table[]>(base+"/tables"),api<Item[]>(base+"/menu"),api<Order[]>(base+"/orders")]);
   if(open){setTables(data[0]);setMenu(data[1]);setOrders(data[2]);}
  }catch(e){if(open)setMessage(errorText(e));}
  if(open)timer=window.setTimeout(()=>void tick(),4000);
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
   sessionStorage.setItem(draftKey(merchant.id),JSON.stringify(data));setPending(data);
   const path=data.orderId?`/orders/${data.orderId}/items`:"/orders";
   const payload=data.orderId?{items:data.items,notes:data.notes}:{tableId:data.tableId,items:data.items,notes:data.notes};
   const response=await api<{orderNumber:string}>(base+path,{body:payload,idempotencyKey:data.key});
   sessionStorage.removeItem(draftKey(merchant.id));setPending(null);setLines([]);setNotes("");select("");
   setMessage("Sent to kitchen: "+response.orderNumber);await refresh();
  }catch(e){
   if(e instanceof ApiError&&[400,403,404].includes(e.status)){sessionStorage.removeItem(draftKey(merchant.id));setPending(null);}
   setMessage(errorText(e));
  }finally{running.current=false;setBusy(false);}
 }
 async function action(o:Order,kind:"served"|"bill"|"close-table"){
  if(running.current)return;running.current=true;setBusy(true);
  try{await api(base+`/orders/${o.orderId}/${kind}`,{method:"POST",idempotencyKey:newKey()});setMessage("Order updated");await refresh();}
  catch(e){setMessage(errorText(e));}finally{running.current=false;setBusy(false);}
 }
 return <>
  <p role="status">{message}</p>
  <label>Table<select value={selected} onChange={e=>select(e.target.value)} disabled={busy||!!pending}><option value="">Choose a table</option>
  {tables.filter(x=>x.status==="AVAILABLE"||x.ownedByMe&&orders.some(o=>o.orderId===x.currentOrderId&&o.orderStatus==="PENDING")).map(t=><option key={t.id} value={t.id}>{t.tableNumber}</option>)}</select></label>
  <h2>Demo menu</h2>
  <div className="cards">{menu.map(x=>{const l=lines.find(v=>v.variantId===x.variantId);return <section key={x.variantId} className="card">
   <strong>{x.name}</strong><p>{formatMoney(x.pricePesewas)}</p>
   <label>Quantity<input type="number" min={0} max={99} value={l?.quantity??0} disabled={busy||!!pending} onChange={e=>update(x.variantId,{quantity:Math.min(99,Math.max(0,Math.trunc(Number(e.target.value)||0)))})}/></label>
   {!!l&&<><label>Course<select disabled={busy||!!pending} value={l.course} onChange={e=>update(x.variantId,{course:e.target.value})}>{["APPETIZER","MAIN","DESSERT","BEVERAGE","SIDE"].map(c=><option key={c}>{c}</option>)}</select></label>
   <label>Item instructions<input disabled={busy||!!pending} maxLength={200} value={l.notes} onChange={e=>update(x.variantId,{notes:e.target.value})}/></label></>}
  </section>;})}</div>
  <label>Order notes<textarea value={notes} maxLength={500} disabled={busy||!!pending} onChange={e=>setNotes(e.target.value)}/></label>
  <button disabled={busy||(!pending&&(!table||!lines.length))} onClick={()=>void submit()}>{pending?"Retry the same submission":table?.currentOrderId?"Add items to table":"Send to kitchen"}</button>
  <h2>Active orders</h2>{orders.map(o=><section key={o.orderId} className="card">
   <strong>Table {o.tableNumber} · {o.orderNumber}</strong><p>{o.kitchenStatus} · {o.orderStatus} · {formatMoney(o.totalPesewas)}</p>
   {o.kitchenStatus==="READY"&&<button disabled={busy} onClick={()=>void action(o,"served")}>Mark served</button>}
   {o.orderStatus==="PENDING"&&!o.billRequested&&<button disabled={busy} onClick={()=>void action(o,"bill")}>Request bill</button>}
   {o.orderStatus==="PAID"&&o.kitchenStatus==="SERVED"&&<button disabled={busy} onClick={()=>void action(o,"close-table")}>Close paid table</button>}
  </section>)}
 </>;
}
