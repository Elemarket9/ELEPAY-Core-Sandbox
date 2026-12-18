export const sandboxWeb = import.meta.env.VITE_ELEPAY_SANDBOX_LAUNCH === "true";
export const sandboxPaths = {
  customer: [
    ["Wallet","/app"],["Statements","/app?view=Export%20Statements"],
  ],
  merchant: [
    ["Collect a test payment","/merchant?view=Collect"],["Transactions","/merchant?view=Transactions"],
    ["Refunds","/merchant?view=Refunds"],["Settlements","/merchant?view=Settlements"],
    ["Payouts","/merchant?view=Payouts"],["Disputes","/merchant?view=Disputes"],
    ["Inventory","/merchant?view=Inventory%20%26%20Stock"],["Invoices","/merchant?view=Invoices%20%26%20Quotes"],
    ["Customers and loyalty","/merchant?view=Customers%20%26%20Loyalty"],
    ["Payroll","/merchant?view=Payroll%20%26%20Employees"],["Accounting","/merchant?view=Business%20Accounting"],
  ],
  restaurant: [
    ["Waiter workspace","/merchant/waiter"],["POS register","/merchant?view=POS%20Register"],
    ["Kitchen display","/kitchen"],["Kitchen setup","/merchant?view=Restaurant%20%26%20KDS"],
    ["Orders and receipts","/merchant?view=Orders%20%26%20Receipts"],["End of day","/merchant?view=End%20of%20Day"],
  ],
  developer: [
    ["API explorer","/developer?view=API%20Explorer"],["Test keys","/developer?view=API%20Keys"],
    ["Webhooks","/developer?view=Webhooks"],["Delivery logs and replay","/developer?view=Delivery%20Logs%20%26%20Replay"],
    ["API reference","/v3/api-docs"],
  ],
} as const;
export type SandboxTrack = keyof typeof sandboxPaths;
export function sandboxView<T extends string>(values: readonly T[], fallback: T): T {
  const requested = sandboxWeb ? new URLSearchParams(window.location.search).get("view") : null;
  return values.find(value => value === requested) ?? fallback;
}
export function sandboxTarget(raw: string | null): { label: string; href: string; track: SandboxTrack } | undefined {
  if (!raw) return;
  for (const track of Object.keys(sandboxPaths) as SandboxTrack[]) {
    for (const [label,href] of sandboxPaths[track]) {
      if (href === raw) return {label,href,track};
    }
  }
  if (raw === "/merchant") return {label:"Merchant",href:raw,track:"merchant"};
  if (raw === "/developer") return {label:"Developer",href:raw,track:"developer"};
}
