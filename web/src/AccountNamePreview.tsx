import { useEffect, useState } from "react";
import { api } from "./api";

type Preview = { status: "verified" | "unconfirmed" | "unavailable" | "disabled"; registeredName: string | null };
type PreviewState = Preview | { status: "loading"; registeredName: null };

export function AccountNamePreviewStatus({ state, rail = "momo", onRetry, unconfirmedText }: {
  state: PreviewState; rail?: "momo" | "bank"; onRetry?: () => void; unconfirmedText?: string
}) {
  switch (state.status) {
    case "disabled": return null;
    case "loading":
      return <p className="small muted" role="status">Checking registered account name…</p>;
    case "verified":
      if (state.registeredName) return <p className="notice ok" role="status">
        {rail === "bank" ? "Registered bank account" : "Registered mobile money wallet"}: <strong>{state.registeredName}</strong>
      </p>;
      return <p className="small muted" role="status">Account name lookup unavailable.</p>;
    case "unconfirmed":
      return <p className="small muted" role="status">{unconfirmedText ?? "This account name could not be confirmed here."}</p>;
    default:
      return <div>
        <p className="small muted" role="status">Account name lookup unavailable.</p>
        {onRetry && <button type="button" className="secondary small" onClick={onRetry}>Retry name lookup</button>}
      </div>;
  }
}

export function AccountNamePreview(props: { endpoint: string; network: string; number: string | null; field: "phone" | "accountNumber"; rail?: "momo" | "bank"; unconfirmedText?: string }) {
  if (!props.number || !props.network.trim()) return null;
  // Remount immediately when the current checkout/merchant, network or normalized number changes.
  return <Lookup key={JSON.stringify([props.endpoint, props.network, props.number, props.field, props.rail])} {...props} />;
}

function Lookup({ endpoint, network, number, field, rail = "momo", unconfirmedText }: { endpoint: string; network: string; number: string | null; field: "phone" | "accountNumber"; rail?: "momo" | "bank"; unconfirmedText?: string }) {
  const [state, setState] = useState<PreviewState | null>(null);
  const [attempt, setAttempt] = useState(0);
  useEffect(() => {
    let current = true;
    const timer = setTimeout(() => {
      setState({ status: "loading", registeredName: null });
      void api<Preview>(endpoint, {
        body: { network, [field]: number, ...(field === "accountNumber" ? { type: rail } : {}) },
        preserveAuthOn401: true,
      }).then(
        (result) => {
          if (current) setState(result ?? { status: "unavailable", registeredName: null });
        },
        () => { if (current) setState({ status: "unavailable", registeredName: null }); },
      );
    }, 400);
    return () => { current = false; clearTimeout(timer); };
  }, [endpoint, network, number, field, rail, attempt]);

  return state && <AccountNamePreviewStatus state={state} rail={rail} unconfirmedText={unconfirmedText} onRetry={() => {
    setState(null);
    setAttempt(previous => previous + 1);
  }} />;
}
