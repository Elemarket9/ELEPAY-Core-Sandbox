import { useEffect, useRef, useState, type FormEvent } from "react";
import { api, ApiError } from "./api";
import { config } from "./config";
import { normalizeGhanaPhone } from "./money";
import { IconLock, IconSmartphone } from "./ui/Icons";

export interface UssdBindingView {
  merchantId: string;
  ussdWithdrawalPhone: string;
  coolingOffUntil: string | null;
  active: boolean;
  coolingOffHours?: number;
}

export interface UssdBindingStatusInfo {
  tone: "ok" | "warn";
  label: string;
  isCoolingOff: boolean;
  unlocksAtLabel: string | null;
}

const VIEW_ROLES: ReadonlySet<string> = new Set(["owner", "admin", "finance"]);

/** Only owner, admin, and finance roles may view the merchant's bound USSD withdrawal SIM. */
export function canViewUssdBinding(role: string | null | undefined): boolean {
  if (!role) return false;
  return VIEW_ROLES.has(role.trim().toLowerCase());
}

/** Only the business owner may re-bind the single USSD withdrawal SIM. */
export function canManageUssdBinding(role: string | null | undefined): boolean {
  if (!role) return false;
  return role.trim().toLowerCase() === "owner";
}

/**
 * Normalizes a mobile phone number to E.164 digits matching backend `References.msisdn`
 * (rejecting invalid national prefixes starting with 0).
 */
export function normalizeUssdBindingPhone(input: string): string | null {
  const normalized = normalizeGhanaPhone(input);
  if (!normalized) return null;
  const prefix = config.phoneCountryCode;
  const national = normalized.slice(prefix.length);
  if (!/^[1-9]\d*$/.test(national)) return null;
  return normalized;
}

/** Formats a stored MSISDN using configured country code and national length. */
export function formatUssdMsisdn(raw: string | null | undefined): string {
  if (!raw || !raw.trim()) return "Not configured";
  const cc = config.phoneCountryCode;
  const expectedLen = cc.length + config.phoneNationalLength;
  const normalized = normalizeUssdBindingPhone(raw);
  if (normalized && normalized.startsWith(cc) && normalized.length === expectedLen) {
    const national = normalized.slice(cc.length);
    if (national.length === 9) {
      return `+${cc} ${national.slice(0, 2)} ${national.slice(2, 5)} ${national.slice(5)}`;
    }
    return `+${cc} ${national}`;
  }
  return raw.trim();
}

/** Masks the middle digits of an MSISDN for compact display using configured phone settings. */
export function maskUssdMsisdn(raw: string | null | undefined): string {
  if (!raw || !raw.trim()) return "—";
  const cc = config.phoneCountryCode;
  const expectedLen = cc.length + config.phoneNationalLength;
  const normalized = normalizeUssdBindingPhone(raw);
  if (normalized && normalized.startsWith(cc) && normalized.length === expectedLen) {
    const national = normalized.slice(cc.length);
    return `0${national.slice(0, 2)}***${national.slice(-4)}`;
  }
  const digits = raw.replace(/\D/g, "");
  if (digits.length >= 6) {
    return `${digits.slice(0, 3)}***${digits.slice(-4)}`;
  }
  return raw.trim();
}

/** Returns true when a user-entered phone matches the currently bound USSD withdrawal SIM. */
export function isSameUssdPhone(currentPhone: string | null | undefined, candidateInput: string): boolean {
  const current = currentPhone ? normalizeUssdBindingPhone(currentPhone) : null;
  const candidate = normalizeUssdBindingPhone(candidateInput);
  return current !== null && candidate !== null && current === candidate;
}

/** Formats an ISO timestamp in the configured merchant timezone. */
export function formatCoolingOffTimestamp(iso: string, locale = config.defaultLocale, timeZone = config.defaultTimezone): string | null {
  const parsed = Date.parse(iso);
  if (!Number.isFinite(parsed)) return null;
  try {
    return new Intl.DateTimeFormat(locale, {
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
      timeZone,
    }).format(new Date(parsed));
  } catch {
    return new Date(parsed).toISOString().replace("T", " ").slice(0, 16) + " UTC";
  }
}

function coolingOffPrefix(hours: number | undefined): string {
  return typeof hours === "number" && Number.isFinite(hours) && hours > 0
    ? `${hours}h cooling-off`
    : "Cooling-off";
}

function coolingOffPhrase(hours: number | undefined): string {
  return typeof hours === "number" && Number.isFinite(hours) && hours > 0
    ? `the ${hours}-hour cooling-off period`
    : "the cooling-off period";
}

/** Derives the status badge tone and copy for a merchant's single-SIM USSD binding. */
export function ussdBindingStatus(
  binding: Pick<UssdBindingView, "active" | "coolingOffUntil" | "coolingOffHours">,
  now = Date.now(),
): UssdBindingStatusInfo {
  const prefix = coolingOffPrefix(binding.coolingOffHours);
  if (binding.coolingOffUntil != null) {
    const unlockMs = Date.parse(binding.coolingOffUntil);
    if (!Number.isFinite(unlockMs)) {
      return {
        tone: "warn",
        label: `${prefix} active`,
        isCoolingOff: true,
        unlocksAtLabel: null,
      };
    }
    if (unlockMs > now) {
      const formatted = formatCoolingOffTimestamp(binding.coolingOffUntil);
      return {
        tone: "warn",
        label: formatted ? `${prefix} until ${formatted}` : `${prefix} active`,
        isCoolingOff: true,
        unlocksAtLabel: formatted,
      };
    }
  }
  if (!binding.active) {
    return {
      tone: "warn",
      label: `${prefix} active`,
      isCoolingOff: true,
      unlocksAtLabel: null,
    };
  }
  return {
    tone: "ok",
    label: "Active — SIM locked",
    isCoolingOff: false,
    unlocksAtLabel: null,
  };
}

export interface UssdBindingCardProps {
  merchantId: string;
  role: string;
}

/** Resolves a USSD binding fetch outcome so failed loads always clear stale SIM state. */
export function resolveUssdBindingLoad(
  outcome: { ok: true; data: UssdBindingView } | { ok: false },
): UssdBindingView | null {
  return outcome.ok ? outcome.data : null;
}

/** True only while the component is mounted and still showing the merchant whose SIM update was submitted. */
export function isCurrentUssdBindingSave(
  currentMerchantId: string,
  requestMerchantId: string,
  mounted: boolean,
): boolean {
  return mounted && currentMerchantId === requestMerchantId;
}

export function UssdBindingCard({ merchantId, role }: UssdBindingCardProps) {
  const canView = canViewUssdBinding(role);
  const canManage = canManageUssdBinding(role);

  const [binding, setBinding] = useState<UssdBindingView | null>(null);
  const [loading, setLoading] = useState(canView);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [reloadKey, setReloadKey] = useState(0);

  const [editing, setEditing] = useState(false);
  const [phoneInput, setPhoneInput] = useState("");
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<string | null>(null);
  const [saveSuccess, setSaveSuccess] = useState<string | null>(null);
  const activeMerchantRef = useRef(merchantId);
  const mountedRef = useRef(true);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
    };
  }, []);

  useEffect(() => {
    activeMerchantRef.current = merchantId;
    setBinding(null);
    setEditing(false);
    setPhoneInput("");
    setSaving(false);
    setSaveError(null);
    setSaveSuccess(null);
  }, [merchantId]);

  useEffect(() => {
    if (!canView) return;
    let current = true;
    setLoading(true);
    setLoadError(null);
    api<UssdBindingView>(`/v1/merchants/${encodeURIComponent(merchantId)}/ussd-binding`).then(
      (res) => {
        if (!current) return;
        setBinding(resolveUssdBindingLoad({ ok: true, data: res }));
      },
      (err) => {
        if (!current) return;
        setBinding(resolveUssdBindingLoad({ ok: false }));
        setLoadError(err instanceof Error ? err.message : "Could not load USSD SIM binding.");
      },
    ).finally(() => {
      if (current) setLoading(false);
    });
    return () => { current = false; };
  }, [merchantId, canView, reloadKey]);

  if (!canView) return null;

  const status = binding ? ussdBindingStatus(binding) : null;
  const normalizedCandidate = normalizeUssdBindingPhone(phoneInput);
  const unchangedPhone = binding ? isSameUssdPhone(binding.ussdWithdrawalPhone, phoneInput) : false;

  async function handleUpdate(e: FormEvent) {
    e.preventDefault();
    if (!canManage || saving) return;
    const targetMerchantId = merchantId;
    setSaveError(null);
    setSaveSuccess(null);

    const normalized = normalizeUssdBindingPhone(phoneInput);
    if (!normalized) {
      setSaveError(`Enter a valid mobile number (local format or +${config.phoneCountryCode}...).`);
      return;
    }
    if (binding && isSameUssdPhone(binding.ussdWithdrawalPhone, phoneInput)) {
      setSaveError("That number is already your bound USSD withdrawal SIM.");
      return;
    }

    setSaving(true);
    try {
      const updated = await api<UssdBindingView>(`/v1/merchants/${encodeURIComponent(targetMerchantId)}/ussd-binding`, {
        method: "PUT",
        body: { phone: normalized },
      });
      if (!isCurrentUssdBindingSave(activeMerchantRef.current, targetMerchantId, mountedRef.current)) return;
      setBinding(updated);
      setEditing(false);
      setPhoneInput("");
      const updatedStatus = ussdBindingStatus(updated);
      setSaveSuccess(
        updatedStatus.unlocksAtLabel
          ? `Bound USSD SIM updated to ${formatUssdMsisdn(updated.ussdWithdrawalPhone)}. Previous SIM access was revoked and USSD withdrawals are locked until ${updatedStatus.unlocksAtLabel}.`
          : `Bound USSD SIM updated to ${formatUssdMsisdn(updated.ussdWithdrawalPhone)}. Previous SIM access was revoked and USSD withdrawals are locked during ${coolingOffPhrase(updated.coolingOffHours)}.`,
      );
    } catch (err) {
      if (!isCurrentUssdBindingSave(activeMerchantRef.current, targetMerchantId, mountedRef.current)) return;
      setSaveError(err instanceof ApiError || err instanceof Error ? err.message : "Could not update bound USSD SIM.");
    } finally {
      if (isCurrentUssdBindingSave(activeMerchantRef.current, targetMerchantId, mountedRef.current)) {
        setSaving(false);
      }
    }
  }

  return (
    <section className="panel ussd-binding-card" aria-label="Bound USSD Withdrawal SIM">
      <div className="ussd-binding-header">
        <div className="ussd-binding-title">
          <IconSmartphone size={16} />
          <h3>Bound USSD Withdrawal SIM</h3>
        </div>
        {status && (
          <span className={`tag ${status.tone} ussd-binding-badge`} role="status">
            {status.label}
          </span>
        )}
      </div>

      <p className="small muted" style={{ margin: "0.35rem 0 0.85rem" }}>
        Only this SIM card can access <strong>4. My Business</strong> over USSD to check earnings and withdraw to your verified settlement accounts without internet.
      </p>

      {loading && <p className="small muted" role="status">Loading bound USSD SIM…</p>}

      {loadError && (
        <p className="notice error" role="alert">
          {loadError}{" "}
          <button type="button" className="secondary small" onClick={() => setReloadKey((n) => n + 1)}>
            Retry
          </button>
        </p>
      )}

      {binding && (
        <>
          <div className="ussd-binding-sim-row">
            <div className="ussd-binding-sim-info">
              <span className="ussd-binding-sim-label">
                <IconLock size={13} /> Bound SIM number
              </span>
              <strong className="mono ussd-binding-sim-number">
                {formatUssdMsisdn(binding.ussdWithdrawalPhone)}
              </strong>
            </div>

            {canManage && !editing && (
              <button
                type="button"
                className="secondary small"
                onClick={() => {
                  setEditing(true);
                  setSaveError(null);
                  setSaveSuccess(null);
                  setPhoneInput("");
                }}
              >
                Change bound SIM
              </button>
            )}
          </div>

          {status?.isCoolingOff && (
            <p className="notice warn" role="status">
              {status.unlocksAtLabel
                ? `USSD withdrawals are locked during ${coolingOffPhrase(binding.coolingOffHours)} until ${status.unlocksAtLabel}. Earnings and balance checks remain available.`
                : `USSD withdrawals are locked during ${coolingOffPhrase(binding.coolingOffHours)}. Earnings and balance checks remain available.`}
            </p>
          )}

          {!canManage && (
            <p className="small muted" style={{ margin: "0.6rem 0 0" }}>
              Only the business owner can change the bound USSD SIM.
            </p>
          )}

          {canManage && editing && (
            <form className="subform ussd-binding-form" onSubmit={(e) => void handleUpdate(e)} noValidate>
              <p className="notice warn" style={{ marginTop: 0 }}>
                Changing the bound SIM immediately revokes USSD access from the previous SIM and locks USSD withdrawals for {coolingOffPhrase(binding.coolingOffHours)}.
              </p>
              <fieldset disabled={saving} style={{ border: 0, padding: 0, margin: 0 }}>
                <label>
                  New bound USSD SIM number
                  <input
                    type="tel"
                    inputMode="tel"
                    autoComplete="off"
                    className="mono"
                    placeholder={`+${config.phoneCountryCode} ...`}
                    maxLength={20}
                    value={phoneInput}
                    onChange={(e) => {
                      setPhoneInput(e.target.value);
                      setSaveError(null);
                    }}
                    aria-invalid={phoneInput.trim() !== "" && (!normalizedCandidate || unchangedPhone)}
                  />
                  <span className="field-hint">
                    Enter the owner&apos;s mobile number in local format or +{config.phoneCountryCode} international format.
                  </span>
                </label>

                <div className="actions" style={{ marginTop: "0.75rem" }}>
                  <button
                    type="submit"
                    disabled={saving || !normalizedCandidate || unchangedPhone}
                  >
                    {saving ? "Updating SIM…" : "Update bound SIM"}
                  </button>
                  <button
                    type="button"
                    className="secondary"
                    disabled={saving}
                    onClick={() => {
                      setEditing(false);
                      setPhoneInput("");
                      setSaveError(null);
                    }}
                  >
                    Cancel
                  </button>
                </div>
              </fieldset>
              {saveError && <p className="notice error" role="alert">{saveError}</p>}
            </form>
          )}

          {saveSuccess && <p className="notice ok" role="status">{saveSuccess}</p>}
        </>
      )}
    </section>
  );
}
