import { describe, expect, it } from "vitest";
import { formatServiceStatuses, searchArticles } from "./HelpCentre";
import { waiting } from "./Complaints";

describe("self-service and complaints", () => {
  it("finds answers containing every word, in any order", () => {
    const a = [{ audience: "payer", question: "I did not get a prompt", answer: "Check pending approvals" }, { audience: "payer", question: "PIN", answer: "Never share it" }];
    expect(searchArticles(a, "approvals PROMPT")).toEqual([a[0]]);
    expect(searchArticles(a, " ")).toEqual(a);
    expect(searchArticles(a, "refund")).toEqual([]);
  });

  it("hides internal sandbox/adapter suffixes and keeps worst status when collapsing", () => {
    const out = formatServiceStatuses([
      { kind: "momo", network: "demo", state: "working" },
      { kind: "momo", network: "demo-alt", state: "disrupted" },
      { kind: "card", network: "sandbox", state: "working" },
      { kind: "ghqr", network: null, state: "working" },
      { kind: "momo", network: "MTN", state: "working" },
    ]);
    expect(out).toEqual([
      { key: "momo", label: "Mobile money", state: "disrupted" },
      { key: "card", label: "Cards", state: "working" },
      { key: "ghqr", label: "GhQR", state: "working" },
      { key: "momo:mtn", label: "Mobile money · MTN", state: "working" },
    ]);
  });

  it("says how long a complaint has waited", () => {
    const now = Date.parse("2026-12-16T12:00:00Z");
    expect(waiting("2026-12-16T01:00:00Z", now)).toBe("Today");
    expect(waiting("2026-12-15T11:00:00Z", now)).toBe("1 day");
    expect(waiting("2026-12-09T11:00:00Z", now)).toBe("7 days");
  });
});
