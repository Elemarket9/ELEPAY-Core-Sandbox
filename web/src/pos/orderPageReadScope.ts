/** Keep one request active per selected filter set; invalidate it when that view is left. */
export function createOrderPageReadScope() {
  let active: symbol | null = null;
  return {
    begin() {
      if (active !== null) return null;
      const token = Symbol();
      active = token;
      return {
        isCurrent: () => active === token,
        finish: () => { if (active === token) active = null; },
      };
    },
    invalidate() { active = null; },
  };
}
