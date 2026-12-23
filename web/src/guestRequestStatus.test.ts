import { afterEach, describe, expect, it, vi } from "vitest";
import { watchGuestRequest } from "./GuestTable";

afterEach(() => { vi.useRealTimers(); });

describe("guest order status reads", () => {
  it("waits for a slow read and stops after the waiter accepts", async () => {
    vi.useFakeTimers();
    let resolve!: (value: { id: string; status: "ACCEPTED" }) => void;
    const response = new Promise<{ id: string; status: "ACCEPTED" }>((done) => { resolve = done; });
    const read = vi.fn(() => response);
    const publish = vi.fn();
    const stop = watchGuestRequest("order", read, publish, 10);
    await vi.advanceTimersByTimeAsync(50);
    expect(read).toHaveBeenCalledTimes(1);
    resolve({ id: "order", status: "ACCEPTED" });
    await vi.advanceTimersByTimeAsync(70);
    expect(publish).toHaveBeenCalledExactlyOnceWith({ id: "order", status: "ACCEPTED" });
    expect(read).toHaveBeenCalledTimes(1);
    stop();
  });

  it("ignores a late response after the guest leaves", async () => {
    vi.useFakeTimers();
    let resolve!: (value: { id: string; status: "ACCEPTED" }) => void;
    const response = new Promise<{ id: string; status: "ACCEPTED" }>((done) => { resolve = done; });
    const publish = vi.fn();
    const stop = watchGuestRequest("order", () => response, publish, 10);
    await vi.advanceTimersByTimeAsync(10);
    stop();
    resolve({ id: "order", status: "ACCEPTED" });
    await vi.advanceTimersByTimeAsync(50);
    expect(publish).not.toHaveBeenCalled();
  });

  it("continues reading after a network interruption and a valid pending result", async () => {
    vi.useFakeTimers();
    const read = vi.fn<() => Promise<{ id: string; status: "PENDING" | "DECLINED" }>>()
      .mockRejectedValueOnce(new TypeError("offline"))
      .mockResolvedValueOnce({ id: "order", status: "PENDING" })
      .mockResolvedValueOnce({ id: "order", status: "DECLINED" });
    const publish = vi.fn();
    const stop = watchGuestRequest("order", read, publish, 10);
    await vi.advanceTimersByTimeAsync(60);
    expect(read).toHaveBeenCalledTimes(3);
    expect(publish).toHaveBeenCalledExactlyOnceWith({ id: "order", status: "DECLINED" });
    stop();
  });
});
