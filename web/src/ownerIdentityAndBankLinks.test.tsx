import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { identityMessage, looksLikeGhanaCard } from "./OwnerIdentity";
import { linkState, protocolName, type BankLink } from "./BankLinks";
import { AccountNamePreviewStatus } from "./AccountNamePreview";

describe("owner identity (Ghana Card)", () => {
  it("reports a verified identity with the masked registry name and card ending only", () => {
    const m = identityMessage({ status: "verified", maskedName: "K*** A*** M***", documentLast3: "789", verifiedAt: "2026-12-21T00:00:00Z" });
    expect(m?.tone).toBe("ok");
    expect(m?.text).toBe("Identity verified: K*** A*** M*** (Ghana Card ending 789).");
  });

  it("explains a card that belongs to someone else, and says test checks do not count", () => {
    expect(identityMessage({ status: "name_mismatch", maskedName: null, documentLast3: "123", verifiedAt: null })?.text)
      .toContain("does not match the name on your ELEPAY account");
    expect(identityMessage({ status: "simulated", maskedName: "Y*** B***", documentLast3: "1", verifiedAt: null })?.text)
      .toContain("does not verify your identity");
    expect(identityMessage({ status: "not_started", maskedName: null, documentLast3: null, verifiedAt: null })).toBeNull();
  });

  it("only submits a Ghana Card shaped number", () => {
    expect(looksLikeGhanaCard("gha-123456789-0")).toBe(true);
    expect(looksLikeGhanaCard("GHA-12345678-0")).toBe(false);
    expect(looksLikeGhanaCard("123456789")).toBe(false);
  });
});

describe("bank links (ops)", () => {
  const link = (over: Partial<BankLink>): BankLink => ({
    protocol: "iso8583", slot: "primary", railId: "edge-a", institutions: ["BANK1"], contract: "ISO_8583:abc",
    paused: false, connected: true, awaitingBankAnswer: 0, oldestAwaitingSince: null,
    pauseSetting: "rails.bank_link.iso8583.primary.paused", ...over,
  });

  it("shows a paused link as paused whatever its session state", () => {
    expect(linkState(link({ paused: true, connected: true })).label).toBe("Paused");
    expect(linkState(link({ connected: false })).label).toBe("Not connected");
    expect(linkState(link({ protocol: "iso20022", connected: null })).label).toBe("Active");
    expect(protocolName("iso20022")).toBe("ISO 20022");
  });
});

describe("payout destination name preview wording", () => {
  it("can say why a merchant destination's name was not confirmed", () => {
    expect(renderToStaticMarkup(
      <AccountNamePreviewStatus state={{ status: "unconfirmed", registeredName: null }}
        unconfirmedText="The registered name does not match your business's legal name or the founding owner's name." />,
    )).toContain("founding owner");
    expect(renderToStaticMarkup(<AccountNamePreviewStatus state={{ status: "unconfirmed", registeredName: null }} />))
      .toContain("could not be confirmed here");
  });
});
