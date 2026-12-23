import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it } from "vitest";
import { PendingWaiterInvitesReadStatus } from "./RestaurantSetup";

describe("restaurant invite list recovery", () => {
  it("offers retry without saying there are no invites when a read fails", () => {
    const html = renderToStaticMarkup(<PendingWaiterInvitesReadStatus loading={false}
      error="Temporary failure" count={null} retry={() => {}} />);
    expect(html).toContain('role="alert"');
    expect(html).toContain("Retry invitation list");
    expect(html).not.toContain("No waiter invitations pending");
  });
  it("keeps a refresh distinct from a successfully read empty list", () => {
    const loading = renderToStaticMarkup(<PendingWaiterInvitesReadStatus loading
      error={null} count={null} retry={() => {}} />);
    const empty = renderToStaticMarkup(<PendingWaiterInvitesReadStatus loading={false}
      error={null} count={0} retry={() => {}} />);
    expect(loading).toContain("Loading pending waiter invitations");
    expect(empty).toContain("No waiter invitations pending");
  });
});
