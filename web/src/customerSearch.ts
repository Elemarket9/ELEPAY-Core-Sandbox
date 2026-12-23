import { config } from "./config";
import { normalizeGhanaPhone } from "./money";

type SearchableCustomer = { fullName: string; phone: string | null; customerCode: string };

export function matchesCustomerSearch(customer: SearchableCustomer, input: string): boolean {
  const term = input.trim().toLowerCase();
  if (!term) return true;
  if (customer.fullName.toLowerCase().includes(term) || customer.customerCode.toLowerCase().includes(term)) return true;

  const phone = customer.phone ?? "";
  if (!/^[+()\d\s-]+$/.test(term)) return phone.toLowerCase().includes(term);
  const queryDigits = term.replace(/\D/g, "");
  if (!queryDigits) return false;
  const canonical = normalizeGhanaPhone(phone);
  if (canonical) {
    // Match the equivalent local and international forms, including partial searches in either form.
    const local = `0${canonical.slice(config.phoneCountryCode.length)}`;
    return canonical.includes(queryDigits) || local.includes(queryDigits);
  }
  return phone.replace(/\D/g, "").includes(queryDigits);
}
