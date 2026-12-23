import { useApiQuery } from "./useApiQuery";

interface StatementImport {
  id: string;
  rail: string;
  filename: string;
  uploaded_at: string;
  total_lines: number;
  matched_lines: number;
  proposed_lines: number;
  unmatched_lines: number;
}

interface FxRun {
  id: string;
  rail: string;
  period: string;
  summary: string;
  imported_by: string;
  created_at: string;
}

export function Reconciliation() {
  const statements = useApiQuery<StatementImport[]>("/v1/ops/reconciliation/statements");
  const fx = useApiQuery<FxRun[]>("/v1/ops/reconciliation/runs");
  return (
    <>
      <section aria-label="Rail statement imports">
        <div className="flex-between">
          <h3>Rail statement imports</h3>
          <button type="button" className="small secondary" disabled={statements.loading} onClick={statements.reload}>Refresh statements</button>
        </div>
        <p className="small muted">Up to 100 recent imports. Proposed matches still need review. Match counts do not include fee discrepancies.</p>
        {statements.error && <p className="notice error" role="alert">Statement history unavailable: {statements.error}</p>}
        {statements.loading && <p className="muted" role="status">Loading rail statements…</p>}
        {statements.data?.length === 0 && <p className="muted">No rail statements imported yet.</p>}
        {statements.data && statements.data.length > 0 && (
          <div className="table-wrap">
            <table className="grid">
              <thead><tr><th>Rail</th><th>Statement</th><th>Imported</th><th className="num">Lines</th><th className="num">Matched</th><th className="num">Proposed</th><th className="num">Unmatched</th></tr></thead>
              <tbody>{statements.data.map((statement) => (
                <tr key={statement.id}>
                  <td><strong>{statement.rail}</strong></td>
                  <td>{statement.filename}</td>
                  <td className="small muted">{new Date(statement.uploaded_at).toLocaleString()}</td>
                  <td className="num">{statement.total_lines}</td>
                  <td className="num">{statement.matched_lines}</td>
                  <td className="num">{statement.proposed_lines}</td>
                  <td className="num">{statement.unmatched_lines}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
      </section>
      <section aria-label="FX reconciliation runs">
        <div className="flex-between">
          <h3>FX reconciliation runs</h3>
          <button type="button" className="small secondary" disabled={fx.loading} onClick={fx.reload}>Refresh FX runs</button>
        </div>
        {fx.error && <p className="notice error" role="alert">FX run history unavailable: {fx.error}</p>}
        {fx.loading && <p className="muted" role="status">Loading FX runs…</p>}
        {fx.data?.length === 0 && <p className="muted">No FX reconciliation runs found.</p>}
        {fx.data && fx.data.length > 0 && (
          <div className="table-wrap">
            <table className="grid">
              <thead><tr><th>Source</th><th>Period</th><th>Summary</th><th>By</th><th>When</th></tr></thead>
              <tbody>{fx.data.map((run) => (
                <tr key={run.id}>
                  <td><strong>{run.rail}</strong></td>
                  <td className="mono small">{run.period}</td>
                  <td className="mono small">{run.summary}</td>
                  <td>{run.imported_by}</td>
                  <td className="small muted">{new Date(run.created_at).toLocaleString()}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}
