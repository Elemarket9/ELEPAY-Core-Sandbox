export const RESTAURANT_MANAGER_PATH = "/restaurant-manager";
export const RESTAURANT_APPLY_PATH = `${RESTAURANT_MANAGER_PATH}/apply`;

export function restaurantSetupPath(merchantId: string): string {
  return `${RESTAURANT_MANAGER_PATH}?restaurant=${encodeURIComponent(merchantId)}&view=setup`;
}

export interface RestaurantMembership {
  id: string;
  tradingName: string;
  role: string;
  status: string;
  kind: string;
  restaurantPilot?: boolean;
}

export function restaurantManagerMemberships(rows: RestaurantMembership[]): RestaurantMembership[] {
  return rows.filter((row) => row.kind === "merchant" && row.restaurantPilot === true
    && (row.role === "owner" || row.role === "admin"));
}

export function restaurantMemberForLink(rows: RestaurantMembership[], wanted: string | null): RestaurantMembership | null {
  const owned = restaurantManagerMemberships(rows);
  return wanted ? owned.find((row) => row.id === wanted) ?? null : owned[0] ?? null;
}

export function restaurantWorkspaceStatus(member: RestaurantMembership): "pending" | "active" | "unavailable" {
  if (member.status === "pending_review") return "pending";
  return member.status === "active" ? "active" : "unavailable";
}
