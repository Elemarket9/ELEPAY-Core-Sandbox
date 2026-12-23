export type CatalogReadState = "loading" | "unavailable" | "empty" | "no-match" | "ready";

export function catalogReadState(loading: boolean, error: string | null, total: number, matches: number): CatalogReadState {
  if (loading) return "loading";
  if (error) return "unavailable";
  if (total === 0) return "empty";
  if (matches === 0) return "no-match";
  return "ready";
}

export function CatalogReadStatus({ state, onRetry }: { state: CatalogReadState; onRetry: () => void }) {
  if (state === "loading") return <p className="muted" role="status">Loading products…</p>;
  if (state === "unavailable") return <p className="notice error" role="alert">Could not load products.{" "}
    <button type="button" className="secondary small" onClick={onRetry}>Retry loading products</button>
  </p>;
  if (state === "empty") return <p className="muted">No products yet. Add your first product to start tracking stock and selling at the register.</p>;
  if (state === "no-match") return <p className="muted" role="status">No products match your search.</p>;
  return null;
}
