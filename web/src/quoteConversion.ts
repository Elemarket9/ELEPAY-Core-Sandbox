import { ApiError } from "./api";

type DisplayInvoice = { id: string; invoiceNumber: string };
type LinkedQuote = { id: string; convertedInvoiceId: string | null };

export type QuoteConversion = { quoteId: string; merchantId: string; invoiceNumber?: string; error?: string };

export function confirmedConversion(response: unknown, merchantId: string): string | undefined {
  if (typeof response !== "object" || response === null) return;
  const row = response as { merchantId?: unknown; id?: unknown; invoiceNumber?: unknown };
  if (row.merchantId === merchantId && typeof row.id === "string" && row.id.trim()
    && typeof row.invoiceNumber === "string" && row.invoiceNumber.trim()) return row.invoiceNumber;
}

export function definiteConversionError(err: unknown): string | undefined {
  if (err instanceof ApiError && err.status >= 400 && err.status < 500 && err.status !== 408
    && !["quote_already_converted", "invalid_response", "idempotency_in_progress"].includes(err.code)) return err.message;
}

export function quoteConversionNotice(
  attempt: QuoteConversion | null, merchantId: string,
  quotes: readonly LinkedQuote[], invoices: readonly DisplayInvoice[], loading: boolean,
): { kind: "info" | "error"; text: string } | undefined {
  if (attempt?.merchantId !== merchantId) return;
  const invoiceId = quotes.find((row) => row.id === attempt.quoteId)?.convertedInvoiceId;
  const invoiceNumber = attempt.invoiceNumber ?? (invoiceId ? invoices.find((row) => row.id === invoiceId)?.invoiceNumber : undefined);
  if (invoiceNumber) return { kind: "info", text: `Invoice ${invoiceNumber} is ready.` };
  if (loading) return { kind: "info", text: "Checking whether the invoice was created…" };
  return { kind: "error", text: attempt.error ?? "Couldn’t confirm the invoice. Check the Invoices and Quotes lists or refresh them before trying again." };
}
