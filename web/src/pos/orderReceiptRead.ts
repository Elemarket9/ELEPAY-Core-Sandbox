import { ApiError } from "../api";

type ReceiptRead<T> = { state: "found"; receipt: T } | { state: "missing" | "unavailable" };

export async function readOrderReceipt<T extends { orderId: string }>(
  orderId: string, load: () => Promise<T>,
): Promise<ReceiptRead<T>> {
  try {
    const receipt = await load();
    return receipt?.orderId === orderId ? { state: "found", receipt } : { state: "unavailable" };
  } catch (error) {
    return { state: error instanceof ApiError && error.status === 404 ? "missing" : "unavailable" };
  }
}
