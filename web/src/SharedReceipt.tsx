import { useEffect, useState } from "react";
import { api, ApiError } from "./api";
import { formatMoney } from "./money";

interface Receipt {
  shop: string; receiptNumber: string; paidAt: string; offlineSale?: boolean; tillSaleAt?: string | null;
  items: { name: string; quantity: number; totalPesewas: number }[];
  subtotalPesewas: number; discountPesewas: number; taxPesewas: number; tipPesewas: number; totalPesewas: number;
}

export type ReceiptReadProblem = { message: string; retry: boolean };
export function receiptReadProblem(error: unknown): ReceiptReadProblem {
  if (error instanceof ApiError) {
    if (error.status === 404) return { message: "Receipt not found. Ask the shop for the correct receipt link.", retry: false };
    if (error.status < 500 && error.status !== 408 && error.status !== 429) {
      return { message: "This receipt could not be opened. Contact the shop for help.", retry: false };
    }
  }
  return { message: "Couldn’t load the receipt right now.", retry: true };
}

export function ReceiptReadError({ problem, onRetry }: { problem: ReceiptReadProblem; onRetry: () => void }) {
  return <main className="narrow">
    <p className="notice error" role="alert">{problem.message}</p>
    {problem.retry && <button type="button" className="secondary" onClick={onRetry}>Try again</button>}
  </main>;
}

/** A receipt the shop shared with its customer. */
export function SharedReceipt({ token }: { token: string }) {
  const [receipt, setReceipt] = useState<Receipt | null>(null);
  const [error, setError] = useState<ReceiptReadProblem | null>(null);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let live = true;
    api<Receipt>(`/v1/public/receipts/${encodeURIComponent(token)}`, { anonymous: true })
      .then((r) => { if (live) setReceipt(r); })
      .catch((e: unknown) => { if (live) setError(receiptReadProblem(e)); });
    return () => { live = false; };
  }, [token, attempt]);
  if (error) return <ReceiptReadError problem={error} onRetry={() => { setError(null); setAttempt((n) => n + 1); }} />;
  if (!receipt) return <main className="narrow"><p role="status">Loading the receipt…</p></main>;
  const label = receipt.tillSaleAt ? "Paid (till time): " : receipt.offlineSale ? "Recorded: " : "";
  const time = receipt.tillSaleAt || receipt.paidAt;
  const extra: [string, number][] = [["Discount", -receipt.discountPesewas], ["Tax", receipt.taxPesewas], ["Tip", receipt.tipPesewas]];
  return (
    <main className="narrow">
      <h1>{receipt.shop}</h1>
      <p className="small muted">Receipt {receipt.receiptNumber} · {label}{new Date(time).toLocaleString()}</p>
      <table className="grid">
        <tbody>
          {receipt.items.map((i, n) => <tr key={n}><td>{i.quantity} × {i.name}</td><td className="num">{formatMoney(i.totalPesewas)}</td></tr>)}
          {extra.some(([, amount]) => amount !== 0) && <tr><td>Subtotal</td><td className="num">{formatMoney(receipt.subtotalPesewas)}</td></tr>}
          {extra.filter(([, amount]) => amount !== 0).map(([name, amount]) => <tr key={name}><td>{name}</td><td className="num">{formatMoney(amount)}</td></tr>)}
          <tr><td><strong>Total paid</strong></td><td className="num"><strong>{formatMoney(receipt.totalPesewas)}</strong></td></tr>
        </tbody>
      </table>
      <button type="button" className="secondary" onClick={() => window.print()}>Print</button>
    </main>
  );
}
