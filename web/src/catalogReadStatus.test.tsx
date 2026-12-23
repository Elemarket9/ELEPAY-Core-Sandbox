import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { CatalogReadStatus, catalogReadState } from "./CatalogReadStatus";

describe("inventory catalog read status", () => {
  it("shows retry on a failed read, not an empty inventory message", () => {
    const html = renderToStaticMarkup(<CatalogReadStatus state={catalogReadState(false, "disconnected", 0, 0)} onRetry={() => {}} />);
    expect(html).toContain('role="alert"');
    expect(html).toContain("Retry loading products");
    expect(html).not.toContain("No products yet");
  });
  it("does not offer stale results after a failed refresh or while loading", () => {
    expect(catalogReadState(false, "disconnected", 3, 3)).toBe("unavailable");
    expect(catalogReadState(true, "disconnected", 3, 3)).toBe("loading");
  });
  it("distinguishes a genuinely empty catalog from no search matches", () => {
    expect(catalogReadState(false, null, 0, 0)).toBe("empty");
    expect(catalogReadState(false, null, 3, 0)).toBe("no-match");
    expect(catalogReadState(false, null, 3, 1)).toBe("ready");
  });
});
