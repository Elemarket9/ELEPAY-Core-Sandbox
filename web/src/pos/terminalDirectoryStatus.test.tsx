import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { TerminalDirectoryStatus } from "./PosTerminalBar";

describe("POS terminal directory status", () => {
  it("offers a read-only retry when the directory fails", () => {
    const html = renderToStaticMarkup(<TerminalDirectoryStatus loading={false} error="Unavailable" count={null} retry={() => {}} />);
    expect(html).toContain('role="alert"');
    expect(html).toContain('type="button"');
    expect(html).toContain("Retry terminal list");
    expect(html).not.toContain("No terminals available");
  });

  it("only reports an empty directory after a completed read", () => {
    const loading = renderToStaticMarkup(<TerminalDirectoryStatus loading error={null} count={null} retry={() => {}} />);
    const ready = renderToStaticMarkup(<TerminalDirectoryStatus loading={false} error={null} count={1} retry={() => {}} />);
    const empty = renderToStaticMarkup(<TerminalDirectoryStatus loading={false} error={null} count={0} retry={() => {}} />);
    expect(empty).toContain("No terminals available");
    expect(loading).toContain("Loading terminals");
    expect(ready).toBe("");
  });
});
