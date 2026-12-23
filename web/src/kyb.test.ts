import { describe, expect, it } from "vitest";
import { documentsRequired, fileProblem, firstIncompleteStep, formatPercent, kybStatusTone, label, looksLikeGhanaPostGps,
  percentToBps, stepForMissing, stepIsComplete } from "./Kyb";

describe("KYB wizard", () => {
  it("sends each missing item to the step that fixes it", () => {
    expect(stepForMissing("profile.business_type")).toBe(0);
    expect(stepForMissing("profile.tin")).toBe(0);
    expect(stepForMissing("profile.digital_address")).toBe(1);
    expect(stepForMissing("profile.website")).toBe(1);
    expect(stepForMissing("people.director")).toBe(2);
    expect(stepForMissing("documents.person_id.abc")).toBe(3);
    expect(firstIncompleteStep([{ code: "documents.company_extract", message: "" }, { code: "profile.city", message: "" }])).toBe(1);
    expect(firstIncompleteStep([])).toBe(4);
    expect(stepIsComplete(0, [{ code: "profile.city", message: "" }])).toBe(true);
    expect(stepIsComplete(1, [{ code: "profile.city", message: "" }])).toBe(false);
    expect(stepIsComplete(4, [])).toBe(false);
  });

  it("reads ownership shares as basis points", () => {
    expect(percentToBps("60")).toBe(6000);
    expect(percentToBps("12.5%")).toBe(1250);
    expect(percentToBps("100")).toBe(10000);
    expect(percentToBps("101")).toBeNull();
    expect(percentToBps("abc")).toBeNull();
    expect(formatPercent(1000)).toBe("10%");
    expect(formatPercent(1250)).toBe("12.50%");
  });

  it("checks GhanaPost GPS addresses and uploads", () => {
    expect(looksLikeGhanaPostGps("GA-183-8164")).toBe(true);
    expect(looksLikeGhanaPostGps("ak-485-9323")).toBe(true);
    expect(looksLikeGhanaPostGps("Accra")).toBe(false);
    expect(fileProblem({ size: 0, type: "application/pdf", name: "a.pdf" })).toMatch(/empty/);
    expect(fileProblem({ size: 6 * 1024 * 1024, type: "application/pdf", name: "a.pdf" })).toMatch(/5 MB/);
    expect(fileProblem({ size: 100, type: "application/x-msdownload", name: "a.exe" })).toMatch(/PDF, JPEG or PNG/);
    expect(fileProblem({ size: 100, type: "image/png", name: "id.png" })).toBeNull();
  });

  it("asks each business type for its own documents", () => {
    expect(documentsRequired("SOLE_PROPRIETORSHIP")).toEqual(["BUSINESS_REGISTRATION_CERTIFICATE"]);
    expect(documentsRequired("LIMITED_COMPANY")).toContain("COMPANY_EXTRACT");
    expect(documentsRequired(null)).toEqual([]);
  });

  it("labels codes and statuses for people", () => {
    expect(label("FOOD_AND_RESTAURANTS")).toBe("Food and restaurants");
    expect(label("LIMITED_COMPANY")).toBe("Limited liability company");
    expect(kybStatusTone("SUBMITTED").text).toBe("In review");
    expect(kybStatusTone("APPROVED").tag).toBe("active");
  });
});
