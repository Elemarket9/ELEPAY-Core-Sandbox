import { renderToStaticMarkup } from "react-dom/server";
import { describe, expect, it, vi } from "vitest";
import { BranchSetupPanel } from "./RestaurantSetup";
import { kitchenStationLabel, KitchenSetup } from "./Merchant";

const branches = [
  { id: "accra", name: "Accra", active: true },
  { id: "kumasi", name: "Kumasi", active: true },
  { id: "old", name: "Old branch", active: false },
];
const stations = [
  { id: "a", name: "Kitchen", branchId: "accra", output: "SCREEN", isDefault: true },
  { id: "k", name: "Kitchen", branchId: "kumasi", output: "SCREEN", isDefault: true },
];
vi.mock("./useApiQuery", () => ({
  useApiQuery: (path: string) => ({
    data: path.endsWith("/branches") ? branches : path.includes("/stations/") ? stations : [],
    loading: false, error: null, reload: vi.fn(),
  }),
}));

describe("multi-branch restaurant setup", () => {
  const props = { loaded: true, readError: "", busy: false, name: "Takoradi", setName: vi.fn(), retry: vi.fn(), add: vi.fn() };
  it("allows the owner to add another branch and keeps existing locations visible", () => {
    const html = renderToStaticMarkup(<BranchSetupPanel {...props} branches={branches.slice(0, 2)} />);
    expect(html).toContain("Accra");
    expect(html).toContain("Kumasi");
    expect(html).toContain('<button type="submit">Add branch</button>');
  });

  it("does not present a failed branch lookup as an empty restaurant", () => {
    const html = renderToStaticMarkup(<BranchSetupPanel {...props} loaded={false} readError="Unavailable" branches={[]} />);
    expect(html).toContain("Retry branches");
    expect(html).not.toContain("Add branch");
  });

  it("makes identical station names distinguishable by branch", () => {
    expect(kitchenStationLabel(stations[0], branches)).toBe("Kitchen · Accra");
    expect(kitchenStationLabel(stations[1], branches)).toBe("Kitchen · Kumasi");
    expect(kitchenStationLabel({ name: "Pass", branchId: null }, branches)).toBe("Pass · All branches (shared)");
  });

  it("renders active branch choices and requires an explicit pairing target", () => {
    vi.stubGlobal("window", { location: { origin: "https://example.test" } });
    try {
      const html = renderToStaticMarkup(<KitchenSetup merchantId="merchant" canManage />);
      expect(html).toContain("Kitchen · Accra");
      expect(html).toContain("Kitchen · Kumasi");
      expect(html).toContain('value="accra"');
      expect(html).toContain('value="kumasi"');
      expect(html).not.toContain('value="old"');
      expect(html).toContain("Choose a station and branch");
      expect(html).toContain("All branches (shared station)");
      expect(html).toMatch(/<button[^>]*disabled=""[^>]*>Pair a kitchen device<\/button>/);
    } finally { vi.unstubAllGlobals(); }
  });
});
