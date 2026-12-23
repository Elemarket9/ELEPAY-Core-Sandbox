import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { FloorReadStatus } from "./FloorPlanView";

describe("restaurant floor-plan read", () => {
  const retry = vi.fn();
  it("does not report a missing floor plan while loading or after a failed read", () => {
    const loading = renderToStaticMarkup(<FloorReadStatus read={{ state: "loading" }} empty retry={retry} />);
    expect(loading).toContain("Loading floor plan and tables");
    expect(loading).not.toContain("No floor plan yet");
    const failed = renderToStaticMarkup(<FloorReadStatus read={{ state: "failed", message: "Connection lost" }} empty retry={retry} />);
    expect(failed).toContain("Retry floor plan");
    expect(failed).not.toContain("No floor plan yet");
  });

  it("offers setup guidance only for a confirmed empty floor plan", () => {
    expect(renderToStaticMarkup(<FloorReadStatus read={{ state: "ready" }} empty retry={retry} />)).toContain("No floor plan yet");
    expect(renderToStaticMarkup(<FloorReadStatus read={{ state: "ready" }} empty={false} retry={retry} />)).toBe("");
  });
});
