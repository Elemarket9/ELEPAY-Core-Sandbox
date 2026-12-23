import { ApiError } from "./api";

export function uncertainPilotReview(error: unknown): boolean {
  return !(error instanceof ApiError) || error.status === 408 || error.status >= 500;
}

export function confirmedPilotDecision(
  row: { id: string; status: string; restaurantPilot?: boolean },
  id: string,
  decision: "approve" | "reject",
): boolean {
  return row.id === id && row.restaurantPilot === true && row.status === (decision === "approve" ? "active" : "rejected");
}


export function confirmedPilotReviewStatus(
  row: { id: string; status: string; restaurantPilot?: boolean },
  id: string,
): boolean {
  return row.id === id && row.restaurantPilot === true && ["active", "rejected", "suspended"].includes(row.status);
}
