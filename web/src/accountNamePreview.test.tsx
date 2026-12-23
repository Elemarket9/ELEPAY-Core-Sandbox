import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { AccountNamePreview, AccountNamePreviewStatus } from "./AccountNamePreview";

describe("inline mobile money wallet name", () => {
  it("shows the masked provider result underneath a complete number", () => {
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "verified", registeredName: "A*** B***" }} />,
    )).toContain("Registered mobile money wallet: <strong>A*** B***</strong>");
  });

  it("labels bank matches as bank accounts, not wallets", () => {
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "verified", registeredName: "A*** B***" }} rail="bank" />,
    )).toContain("Registered bank account: <strong>A*** B***</strong>");
  });

  it("hides an unconfigured lookup and offers a read-only retry for provider downtime", () => {
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "disabled", registeredName: null }} onRetry={() => {}} />,
    )).toBe("");
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "unavailable", registeredName: null }} onRetry={() => {}} />,
    )).toContain('type="button" class="secondary small">Retry name lookup');
  });

  it("shows no name on an unavailable lookup and renders nothing for an incomplete number", () => {
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "unavailable", registeredName: null }} />,
    )).toContain("Account name lookup unavailable");
    expect(renderToStaticMarkup(
      <AccountNamePreview endpoint="/test" network="test" number={null} field="phone" />,
    )).toBe("");
  });
});
