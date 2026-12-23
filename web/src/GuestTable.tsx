import { useEffect, useRef, useState } from "react";
import { api, ApiError, newKey } from "./api";
import { config } from "./config";
import { formatMoney } from "./money";

interface MenuItem { variantId: string; name: string; category: string | null; pricePesewas: number }
interface Menu { restaurant: string; tableNumber: string; items: MenuItem[] }
interface Choice { quantity: number; notes: string }
type Status = "PENDING" | "ACCEPTED" | "DECLINED" | "EXPIRED";
interface Asked { id: string; status: Status }
type Submission = { key: string; body: { items: ({ variantId: string } & Choice)[] } };

export function guestOrderWasRejected(error: unknown, previouslyUnconfirmed: boolean) {
  if (previouslyUnconfirmed || !(error instanceof ApiError)) return false;
  return (error.status === 400 && ["invalid_order", "invalid_item", "request_key_required"].includes(error.code))
    || (error.status === 409 && error.code === "too_many_requests")
    || (error.status === 404 && error.code === "not_found");
}

export function confirmedGuestRequest(result: Asked | null): result is Asked {
  return typeof result?.id === "string" && !!result.id && Object.hasOwn(STATUS_TEXT, result.status);
}

/** Read one status at a time. A completed order or ended view cannot be updated by a late read. */
export function watchGuestRequest(id: string, read: () => Promise<Asked>, publish: (answer: Asked) => void,
                                  intervalMs = config.guestTablePollIntervalMs): () => void {
  let live = true;
  let timer: ReturnType<typeof setTimeout>;
  const schedule = () => { timer = setTimeout(() => void check(), intervalMs); };
  async function check() {
    if (!live) return;
    try {
      const answer = await read();
      if (!live) return;
      if (confirmedGuestRequest(answer) && answer.id === id && answer.status !== "PENDING") {
        publish(answer);
        return;
      }
    } catch { /* Retry the read, never resubmit the order. */ }
    if (live) schedule();
  }
  schedule();
  return () => { live = false; clearTimeout(timer); };
}

const MAX_EACH = config.guestTableMaxQtyPerItem;
const STATUS_TEXT: Record<Status, string> = {
  PENDING: "Waiting for a waiter to accept your order.",
  ACCEPTED: "Your waiter accepted the order and sent it to the kitchen.",
  DECLINED: "The waiter could not take this order. Please ask a member of staff.",
  EXPIRED: "Nobody answered in time. Please call a waiter, or send your order again.",
};

/** Menu items under their category, in the order the server sent them. */
export function byCategory(items: MenuItem[]): [string, MenuItem[]][] {
  const groups = new Map<string, MenuItem[]>();
  for (const item of items) {
    const name = item.category ?? "Menu";
    groups.set(name, [...(groups.get(name) ?? []), item]);
  }
  return [...groups];
}

/** Opened from the QR code on a restaurant table. */
export function GuestTable({ token }: { token: string }) {
  const base = `/v1/public/tables/${encodeURIComponent(token)}`;
  const [menu, setMenu] = useState<Menu | null>(null);
  const [chosen, setChosen] = useState<Record<string, Choice>>({});
  const [asked, setAsked] = useState<Asked | null>(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const [pending, setPending] = useState<Submission | null>(null);
  const inFlight = useRef(false);
  const editingLocked = busy || pending !== null;

  useEffect(() => {
    let live = true;
    api<Menu>(base, { anonymous: true }).then((m) => { if (live) setMenu(m); })
      .catch((e) => { if (live) setError(e instanceof ApiError ? e.message : "No connection. Reload the page to try again."); });
    return () => { live = false; };
  }, [base]);

  const waitingRequest = asked?.status === "PENDING" ? asked.id : null;
  useEffect(() => {
    if (waitingRequest === null) return;
    return watchGuestRequest(waitingRequest,
      () => api<Asked>(`${base}/requests/${encodeURIComponent(waitingRequest)}`, { anonymous: true }),
      (answer) => setAsked((current) => current?.status === "PENDING" && current.id === waitingRequest ? answer : current));
  }, [waitingRequest, base]);

  const items = menu?.items ?? [];
  const order = items.filter((i) => chosen[i.variantId]?.quantity > 0);
  const total = order.reduce((sum, i) => sum + i.pricePesewas * chosen[i.variantId].quantity, 0);
  const change = (id: string, patch: Partial<Choice>) =>
    setChosen((all) => ({ ...all, [id]: { ...(all[id] ?? { quantity: 0, notes: "" }), ...patch } }));

  async function send() {
    if (inFlight.current || (!pending && !order.length)) return;
    const submission = pending ?? {
      key: newKey(),
      body: { items: order.map((i) => ({ variantId: i.variantId, ...chosen[i.variantId] })) },
    };
    inFlight.current = true;
    setBusy(true);
    setError("");
    try {
      const result = await api<Asked>(`${base}/requests`, {
        anonymous: true, body: submission.body, idempotencyKey: submission.key,
      });
      if (!confirmedGuestRequest(result)) throw new Error("The server did not confirm this order.");
      setAsked(result);
      setPending(null);
      setChosen({});
    } catch (e) {
      if (guestOrderWasRejected(e, pending !== null)) {
        setPending(null);
        setError(e instanceof Error ? e.message : "The waiter could not receive this order.");
      } else {
        setPending(submission);
        setError("We couldn't confirm whether the waiter received this order. Retry the same order or ask a waiter before starting another.");
      }
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  return (
    <main className="narrow">
      <h1>{menu?.restaurant ?? "Menu"}</h1>
      {menu && <p>Table <strong>{menu.tableNumber}</strong>. A waiter checks your order before it goes to the kitchen. You pay the restaurant as usual.</p>}
      {error && <p className="notice error" role="alert">{error}</p>}
      {!menu && !error && <p role="status">Loading the menu…</p>}
      {asked && (
        <section className="panel" role="status">
          <p>{STATUS_TEXT[asked.status]}</p>
          {asked.status !== "PENDING" && <button type="button" onClick={() => setAsked(null)}>Order something else</button>}
        </section>
      )}
      {menu && asked?.status !== "PENDING" && (
        <>
          {items.length === 0 && <p>The menu is empty. Please ask a member of staff.</p>}
          {byCategory(items).map(([category, list]) => (
            <section key={category}>
              <h2>{category}</h2>
              {list.map((i) => {
                const q = chosen[i.variantId]?.quantity ?? 0;
                return (
                  <div key={i.variantId} className="card">
                    <div className="flex-between">
                      <span><strong>{i.name}</strong><br />{formatMoney(i.pricePesewas)}</span>
                      <span className="flex-row">
                        <button type="button" className="secondary" aria-label={`One ${i.name} less`} disabled={editingLocked || q === 0} onClick={() => change(i.variantId, { quantity: q - 1 })}>−</button>
                        <span aria-live="polite">{q}</span>
                        <button type="button" className="secondary" aria-label={`One ${i.name} more`} disabled={editingLocked || q >= MAX_EACH} onClick={() => change(i.variantId, { quantity: q + 1 })}>+</button>
                      </span>
                    </div>
                    {q > 0 && (
                      <label className="small">Note for the kitchen
                        <input value={chosen[i.variantId].notes} maxLength={200} disabled={editingLocked} onChange={(e) => change(i.variantId, { notes: e.target.value })} />
                      </label>
                    )}
                  </div>
                );
              })}
            </section>
          ))}
          <p><strong>Total: {formatMoney(total)}</strong> <span className="small muted">before any tax</span></p>
          <button type="button" className="large full-width" disabled={busy || (!pending && !order.length)} onClick={() => void send()}>
            {busy ? "Sending…" : pending ? "Retry same order" : "Send to the waiter"}
          </button>
        </>
      )}
    </main>
  );
}
