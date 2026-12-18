import { describe, expect, it } from "vitest";
import { sandboxTarget } from "./sandboxNavigation";

describe("public sandbox browser links", () => {
  it("keeps return targets inside the published public workspace allowlist", () => {
    expect(sandboxTarget("/merchant/waiter")?.track).toBe("restaurant");
    expect(sandboxTarget("/developer?view=API%20Explorer")?.track).toBe("developer");
    expect(sandboxTarget("/merchant?view=Refunds")?.track).toBe("merchant");
    expect(sandboxTarget("/app")?.track).toBe("customer");
    for (const target of ["/ops","//other.example","https://other.example","/merchant?redirect=https://other.example"]) {
      expect(sandboxTarget(target)).toBeUndefined();
    }
  });
});
