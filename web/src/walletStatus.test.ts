import { describe, expect, it } from "vitest";
import { operationKindLabel, operationStatusClass, operationStatusLabel } from "./Wallet";

describe("wallet operation status", () => {
  it("explains a top-up that was sent back to the payer", () => {
    expect(operationStatusLabel("topup", "returned")).toBe("returned to sender");
    expect(operationStatusClass("returned")).toBe("warn");
  });

  it("leaves other statuses as they are", () => {
    expect(operationStatusLabel("withdrawal", "returned")).toBe("returned");
    expect(operationStatusClass("completed")).toBe("active");
    expect(operationStatusClass("failed")).toBe("failed");
    expect(operationStatusClass("pending")).toBe("pending");
  });

  it("formats activity kinds for consumers", () => {
    expect(operationKindLabel("topup")).toBe("Top-up");
    expect(operationKindLabel("transfer_out")).toBe("Transfer sent");
    expect(operationKindLabel("transfer_in")).toBe("Transfer received");
    expect(operationKindLabel("mandate_charge")).toBe("Scheduled payment");
    expect(operationKindLabel("custom_entry")).toBe("custom entry");
  });
});
