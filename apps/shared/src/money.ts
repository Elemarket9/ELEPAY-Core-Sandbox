import { defaultCurrencySymbolFor, getMobileConfig } from "./config";

/** Formats integer minor units using configured currency decimal precision. */
export function formatMoney(minor: number, currency?: string): string {
  const cfg = getMobileConfig();
  const code = (currency ?? cfg.currencyCode).trim().toUpperCase();
  const minorUnits = Math.max(0, Math.min(4, cfg.currencyMinorUnits));
  const divisor = 10 ** minorUnits;
  const negative = minor < 0;
  const abs = Math.abs(Math.trunc(minor));
  const whole = Math.floor(abs / divisor);
  const formattedWhole = String(whole).replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const symbol = code === cfg.currencyCode ? cfg.currencySymbol : defaultCurrencySymbolFor(code);
  if (minorUnits === 0) return `${negative ? "-" : ""}${symbol}${formattedWhole}`;
  const frac = String(abs % divisor).padStart(minorUnits, "0");
  return `${negative ? "-" : ""}${symbol}${formattedWhole}.${frac}`;
}

/** Formats integer minor units as a plain decimal string for form inputs (e.g. "12.50"). */
export function formatMinorToInput(minor: number): string {
  const minorUnits = Math.max(0, Math.min(4, getMobileConfig().currencyMinorUnits));
  const divisor = 10 ** minorUnits;
  return (minor / divisor).toFixed(minorUnits);
}

/** Parses a user-entered currency amount ("12", "12.5", "12.50") into minor units, or null if invalid. */
export function parseMoney(input: string): number | null {
  const minorUnits = Math.max(0, Math.min(4, getMobileConfig().currencyMinorUnits));
  const divisor = 10 ** minorUnits;
  const raw = input.trim();
  const fracPattern = minorUnits > 0 ? `(\\.\\d{1,${minorUnits}})?` : "";
  // Only remove commas from unambiguous thousands groups.
  const trimmed = new RegExp(`^\\d{1,3}(,\\d{3})+${fracPattern}$`).test(raw)
    ? raw.replace(/,/g, "")
    : raw;
  if (!new RegExp(`^\\d{1,9}${fracPattern}$`).test(trimmed)) return null;
  const [whole, frac = ""] = trimmed.split(".");
  return Number(whole) * divisor + (minorUnits > 0 ? Number(frac.padEnd(minorUnits, "0")) : 0);
}

/** Normalizes a phone number to <countryCode><nationalNumber> using configured country prefix rules. */
export function normalizePhone(input: string, countryCode?: string, nationalLength?: number): string | null {
  const cfg = getMobileConfig();
  const cc = (countryCode ?? cfg.phoneCountryCode).replace(/\D/g, "");
  const natLen = nationalLength ?? cfg.phoneNationalLength;
  let digits = input.replace(/\D/g, "");
  if (digits.startsWith("0") && digits.length === natLen + 1) {
    digits = cc + digits.slice(1);
  }
  const pattern = new RegExp(`^${cc}[1-9]\\d{${natLen - 1}}$`);
  return pattern.test(digits) ? digits : null;
}

/** Normalizes a Ghana phone number to 233XXXXXXXXX (or configured country prefix), matching the ELEPAY server rule. */
export function normalizeGhanaPhone(input: string): string | null {
  return normalizePhone(input);
}
