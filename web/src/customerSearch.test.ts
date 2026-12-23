import { describe, expect, it } from "vitest";
import { matchesCustomerSearch } from "./customerSearch";

const customer = { fullName: "Ama Mensah", phone: "+233241234567", customerCode: "CUS-0012" };

describe("finding customers", () => {
  it.each(["0241234567", "024 123 4567", "+233 (24) 123-4567", "233241234567", "024 123", "+23324"])(
    "finds the same stored number via %s", (query) => {
      expect(matchesCustomerSearch(customer, query)).toBe(true);
    },
  );

  it("still works for names, codes, and other stored phone formats", () => {
    expect(matchesCustomerSearch(customer, "  ama men  ")).toBe(true);
    expect(matchesCustomerSearch(customer, "cus-0012")).toBe(true);
    expect(matchesCustomerSearch({ ...customer, phone: "+44 7700 900123" }, "7700-900")).toBe(true);
    expect(matchesCustomerSearch({ ...customer, phone: "0241234567" }, "+233241234567")).toBe(true);
  });

  it("does not return unrelated records on a phone query", () => {
    expect(matchesCustomerSearch(customer, "055 123 4567")).toBe(false);
    expect(matchesCustomerSearch(customer, "+++")).toBe(false);
    expect(matchesCustomerSearch({ ...customer, phone: null }, "024")).toBe(false);
  });
});
