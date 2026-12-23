/**
 * Cache partition only, not authentication. Server APIs still verify the bearer.
 * The issuer is included so equal subject strings from distinct issuers never share a board.
 */
export async function staffKitchenScope(token: string): Promise<string | null> {
  try {
    const payload = token.split(".")[1].replace(/-/g, "+").replace(/_/g, "/");
    const claims = JSON.parse(new TextDecoder().decode(
      Uint8Array.from(atob(payload), value => value.charCodeAt(0)),
    )) as { iss?: unknown; sub?: unknown };
    if (typeof claims.iss !== "string" || !claims.iss || typeof claims.sub !== "string" || !claims.sub) return null;
    const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(JSON.stringify([claims.iss, claims.sub])));
    return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, "0")).join("");
  } catch { return null; }
}

export function kitchenSetupKey(paired: boolean, staffScope: string | null): string | null {
  if (paired) return "elepay.kds.setup";
  return staffScope ? `elepay.kds.staff.${staffScope}.setup` : null;
}

export function kitchenLaunchPath(merchantId: string): string {
  return `/kitchen?shop=${encodeURIComponent(merchantId)}`;
}

/** A targeted link never falls back to another restaurant. Pairing remains authoritative. */
export function kitchenLaunchMerchant<T extends { id: string }>(merchants: T[], requested: string | null): T | null {
  return requested === null ? merchants[0] ?? null : merchants.find((m) => m.id === requested) ?? null;
}
