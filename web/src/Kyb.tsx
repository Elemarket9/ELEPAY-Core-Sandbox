import { useCallback, useEffect, useMemo, useState, type FormEvent, type ReactNode } from "react";
import { api, ApiError } from "./api";
import { config } from "./config";
import { formatMoney, normalizeGhanaPhone, parseMoney } from "./money";

// ---- types --------------------------------------------------------------------------------------

export type KybProfile = {
  businessType: string | null; registrationNumber: string | null; tin: string | null; incorporationDate: string | null;
  industry: string | null; description: string | null; website: string | null; digitalAddress: string | null;
  streetAddress: string | null; city: string | null; region: string | null;
  expectedMonthlyVolumePesewas: number | null; averageTicketPesewas: number | null; sellsOnline: boolean;
};
export type KybPerson = {
  id: string; fullName: string; director: boolean; significantControl?: boolean; ownershipBps: number; dateOfBirth: string | null;
  nationality: string | null; idDocumentLast3: string; pep: boolean; pepDetails: string | null;
};
export type KybDocument = {
  id: string; documentType: string; personId: string | null; fileName: string; contentType: string; sizeBytes: number;
  sha256: string; status: "UPLOADED" | "ACCEPTED" | "REJECTED"; reviewNote: string | null; uploadedAt: string;
};
export type KybMissing = { code: string; message: string };
export type KybFile = {
  merchantId: string; status: "DRAFT" | "SUBMITTED" | "CHANGES_REQUESTED" | "APPROVED" | "REJECTED";
  profile: KybProfile; people: KybPerson[]; documents: KybDocument[]; missing: KybMissing[];
  ownershipThresholdBps: number; termsVersion: string; termsAcceptedAt: string | null; submittedAt: string | null;
  reviewerNote: string | null;
  options: { businessTypes: string[]; industries: string[]; highRiskIndustries: string[]; regions: string[]; documentTypes: string[] };
};

// ---- pure helpers (tested) ----------------------------------------------------------------------

export const KYB_STEPS = ["Business", "Location & sales", "People", "Documents", "Review"] as const;
export type KybStep = 0 | 1 | 2 | 3 | 4;

/** Which wizard step fixes a missing item. */
export function stepForMissing(code: string): KybStep {
  if (/^profile\.(business_type|registration_number|tin|industry|description)$/.test(code)) return 0;
  if (code.startsWith("profile.")) return 1;
  if (code.startsWith("people.")) return 2;
  if (code.startsWith("documents.")) return 3;
  return 4;
}

/** The first step with something missing, or Review when nothing is. */
export function firstIncompleteStep(missing: KybMissing[]): KybStep {
  return missing.reduce<KybStep>((min, m) => Math.min(min, stepForMissing(m.code)) as KybStep, 4);
}

export function stepIsComplete(step: KybStep, missing: KybMissing[]): boolean {
  return step < 4 && !missing.some((m) => stepForMissing(m.code) === step);
}

export function label(code: string | null | undefined): string {
  if (!code) return "";
  const special: Record<string, string> = {
    SOLE_PROPRIETORSHIP: "Sole proprietorship", LIMITED_COMPANY: "Limited liability company",
    COMPANY_LIMITED_BY_GUARANTEE: "Company limited by guarantee (NGO, association)", PARTNERSHIP: "Partnership",
    PERSON_ID: "ID document (Ghana Card or passport)", COMPANY_EXTRACT: "Company extract (Registrar of Companies)",
    TIN_CERTIFICATE: "TIN certificate", NGO_AND_CHARITY: "NGO and charity", E_COMMERCE: "E-commerce",
  };
  if (special[code]) return special[code];
  const words = code.toLowerCase().split("_").join(" ");
  return words.charAt(0).toUpperCase() + words.slice(1).replace(/\band\b/g, "and");
}

export function formatPercent(bps: number): string {
  return `${(bps / 100).toFixed(bps % 100 === 0 ? 0 : 2)}%`;
}

/** Percent text (for example "60" or "12.5") to basis points, or null if not a valid share. */
export function percentToBps(text: string): number | null {
  const t = text.trim().replace(/%$/, "");
  if (!/^\d{1,3}(\.\d{1,2})?$/.test(t)) return null;
  const bps = Math.round(Number(t) * 100);
  return bps >= 0 && bps <= 10_000 ? bps : null;
}

export function looksLikeGhanaPostGps(value: string): boolean {
  return /^[A-Z]{2}-\d{3,4}-\d{3,4}$/.test(value.trim().toUpperCase());
}

export function documentsRequired(businessType: string | null): string[] {
  switch (businessType) {
    case "SOLE_PROPRIETORSHIP": return ["BUSINESS_REGISTRATION_CERTIFICATE"];
    case "PARTNERSHIP": return ["BUSINESS_REGISTRATION_CERTIFICATE", "PARTNERSHIP_AGREEMENT"];
    case "LIMITED_COMPANY":
    case "COMPANY_LIMITED_BY_GUARANTEE": return ["CERTIFICATE_OF_INCORPORATION", "COMPANY_EXTRACT"];
    default: return [];
  }
}

export const MAX_UPLOAD_BYTES = config.maxUploadBytes;

export function fileProblem(file: { size: number; type: string; name: string }): string | null {
  if (file.size === 0) return "That file is empty.";
  if (file.size > MAX_UPLOAD_BYTES) return "Files can be up to 5 MB. Scan at a lower resolution or upload a PDF.";
  const ok = ["application/pdf", "image/jpeg", "image/png"].includes(file.type) || /\.(pdf|jpe?g|png)$/i.test(file.name);
  return ok ? null : "Upload a PDF, JPEG or PNG file.";
}

export function kybStatusTone(status: KybFile["status"]): { tag: string; text: string } {
  switch (status) {
    case "SUBMITTED": return { tag: "info", text: "In review" };
    case "CHANGES_REQUESTED": return { tag: "warn", text: "Changes requested" };
    case "APPROVED": return { tag: "active", text: "Verified" };
    case "REJECTED": return { tag: "failed", text: "Not approved" };
    default: return { tag: "pending", text: "Not submitted" };
  }
}

async function readAsBase64(file: File): Promise<string> {
  const buffer = new Uint8Array(await file.arrayBuffer());
  let binary = "";
  for (let i = 0; i < buffer.length; i += 0x8000) binary += String.fromCharCode(...buffer.subarray(i, i + 0x8000));
  return btoa(binary);
}

function message(e: unknown): string {
  if (e instanceof ApiError) return e.message;
  return e instanceof Error ? e.message : String(e);
}

// ---- sign-up: create the business -----------------------------------------------------------------

type CreatedMerchant = { id: string; tradingName: string; status: string; role: string };

/** Shown when the signed-in person has no business yet: create it, then continue to verification. */
export function BusinessSignup({ onCreated }: { onCreated: (m: CreatedMerchant) => void }) {
  const [legalName, setLegalName] = useState("");
  const [tradingName, setTradingName] = useState("");
  const [kind, setKind] = useState("merchant");
  const [phone, setPhone] = useState("");
  const [email, setEmail] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<string | null>(null);

  async function submit(e: FormEvent) {
    e.preventDefault();
    const normalized = normalizeGhanaPhone(phone);
    if (!normalized) { setError("Enter a Ghana phone number, for example 024 123 4567."); return; }
    setBusy(true); setError(null);
    try {
      const m = await api<CreatedMerchant>("/v1/merchants", {
        body: { legalName: legalName.trim(), tradingName: (tradingName || legalName).trim(), kind, contactPhone: normalized,
          contactEmail: email.trim() || undefined },
      });
      onCreated(m);
    } catch (err) {
      setError(message(err));
    } finally {
      setBusy(false);
    }
  }

  return <div className="onboarding-shell">
    <div className="onboarding-intro">
      <p className="eyebrow">Business account</p>
      <h1>Accept payments with ELEPAY</h1>
      <p className="muted">Tell us about your business. Next you’ll verify it: about 10 minutes with your registration documents and
        the Ghana Cards of your directors and owners at hand.</p>
      <ol className="onboarding-checklist">
        <li>Registration certificate from the Registrar of Companies</li>
        <li>GRA TIN (or the owner’s Ghana Card PIN for a sole proprietor)</li>
        <li>GhanaPost GPS address of your main place of business</li>
        <li>Ghana Card or passport for each director and owner</li>
      </ol>
      <p className="small muted" style={{ marginTop: "1rem" }}>
        Running a direct-pay restaurant? <a href="/restaurant-manager/apply">Apply for the Restaurant Pilot</a> instead.{" "}
        Integrating via API? After creating your business, configure keys and webhooks in the <a href="/developer">Developer Platform</a>.
      </p>
    </div>
    <form className="panel onboarding-card" onSubmit={(e) => void submit(e)}>
      <h2>Your business</h2>
      <label>Registered business name<input required maxLength={200} value={legalName} onChange={(e) => setLegalName(e.target.value)}
        placeholder="As on your registration certificate" autoComplete="organization" /></label>
      <label>Name customers see <span className="muted small">(optional)</span><input maxLength={100} value={tradingName}
        onChange={(e) => setTradingName(e.target.value)} placeholder={legalName || "Trading name"} /></label>
      <label>What will you use ELEPAY for?<select value={kind} onChange={(e) => setKind(e.target.value)}>
        <option value="merchant">Selling to customers (shop, restaurant, online store)</option>
        <option value="delivery">Delivery or logistics</option>
        <option value="marketplace">Running a marketplace with sellers</option>
      </select></label>
      <div className="grid-2">
        <label>Business phone<input required inputMode="tel" value={phone} onChange={(e) => setPhone(e.target.value)} placeholder="024 123 4567" /></label>
        <label>Business email<input type="email" maxLength={200} value={email} onChange={(e) => setEmail(e.target.value)} placeholder="Where we send receipts and notices" /></label>
      </div>
      {error && <p className="notice error" role="alert">{error}</p>}
      <button type="submit" disabled={busy || !legalName.trim() || !phone.trim()}>{busy ? "Creating…" : "Continue to verification"}</button>
    </form>
  </div>;
}

// ---- the wizard ---------------------------------------------------------------------------------

export function KybWizard({ merchantId, role, onSubmitted }: { merchantId: string; role: string; onSubmitted?: () => void }) {
  const [file, setFile] = useState<KybFile | null>(null);
  const [step, setStep] = useState<KybStep>(0);
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(true);
  const editable = (role === "owner" || role === "admin") && (file?.status === "DRAFT" || file?.status === "CHANGES_REQUESTED");

  const load = useCallback(async (jump: boolean) => {
    setLoading(true);
    try {
      const f = await api<KybFile>(`/v1/merchants/${encodeURIComponent(merchantId)}/kyb`);
      setFile(f);
      if (jump) setStep(f.status === "DRAFT" || f.status === "CHANGES_REQUESTED" ? firstIncompleteStep(f.missing) : 4);
      setError(null);
    } catch (e) {
      setError(message(e));
    } finally {
      setLoading(false);
    }
  }, [merchantId]);

  useEffect(() => { void load(true); }, [load]);

  if (loading) return <div className="panel"><p className="muted" role="status">Loading verification…</p></div>;
  if (!file) return (
    <div className="panel">
      <p className="notice error" role="alert">
        {error ?? "Verification could not be loaded."}{" "}
        <button type="button" className="secondary small" onClick={() => void load(true)}>Retry</button>
      </p>
    </div>
  );

  const tone = kybStatusTone(file.status);
  const update = (f: KybFile) => { setFile(f); setError(null); };

  return <section className="kyb" aria-label="Business verification">
    <div className="kyb-header">
      <div>
        <p className="eyebrow">Business verification</p>
        <h2>{file.status === "APPROVED" ? "Your business is verified" : file.status === "SUBMITTED" ? "We’re reviewing your business"
          : "Verify your business to start accepting payments"}</h2>
      </div>
      <span className={`tag ${tone.tag}`}>{tone.text}</span>
    </div>

    <StatusTracker file={file} />
    {file.status === "CHANGES_REQUESTED" && file.reviewerNote && <p className="notice warn" role="status">
      <strong>Our team asked for changes:</strong> {file.reviewerNote}</p>}
    {!editable && (file.status === "DRAFT" || file.status === "CHANGES_REQUESTED") && <p className="notice" role="status">
      Only the business owner or an admin can fill in verification.</p>}

    <ol className="stepper" aria-label="Verification steps">
      {KYB_STEPS.map((name, i) => {
        const done = stepIsComplete(i as KybStep, file.missing);
        return <li key={name} className={`${i === step ? "current" : ""} ${done ? "done" : ""}`}>
          <button type="button" onClick={() => setStep(i as KybStep)} aria-current={i === step ? "step" : undefined}>
            <span className="stepper-dot" aria-hidden="true">{done ? "✓" : i + 1}</span>
            <span className="stepper-label">{name}</span>
          </button>
        </li>;
      })}
    </ol>

    {error && <p className="notice error" role="alert">{error}</p>}
    <div className="panel kyb-step">
      {step === 0 && <BusinessStep file={file} editable={editable} onSaved={(f) => { update(f); setStep(1); }} onError={setError} />}
      {step === 1 && <LocationStep file={file} editable={editable} onSaved={(f) => { update(f); setStep(2); }} onError={setError} />}
      {step === 2 && <PeopleStep file={file} editable={editable} onChange={update} onError={setError} onNext={() => setStep(3)} />}
      {step === 3 && <DocumentsStep file={file} editable={editable} onChange={update} onError={setError} onNext={() => setStep(4)} />}
      {step === 4 && <ReviewStep file={file} role={role} editable={editable} onJump={setStep}
        onSubmitted={(f) => { update(f); onSubmitted?.(); }} onError={setError} />}
    </div>
  </section>;
}

function StatusTracker({ file }: { file: KybFile }) {
  const stages = [
    { key: "draft", name: "Details", done: file.status !== "DRAFT" },
    { key: "submitted", name: "Submitted", done: ["SUBMITTED", "APPROVED", "REJECTED"].includes(file.status) },
    { key: "review", name: "Compliance review", done: ["APPROVED", "REJECTED"].includes(file.status) },
    { key: "live", name: "Ready to accept payments", done: file.status === "APPROVED" },
  ];
  return <ol className="status-track" aria-label="Verification progress">
    {stages.map((s) => <li key={s.key} className={s.done ? "done" : ""}>{s.name}</li>)}
  </ol>;
}

type StepProps = { file: KybFile; editable: boolean; onError: (e: string | null) => void };

function BusinessStep({ file, editable, onSaved, onError }: StepProps & { onSaved: (f: KybFile) => void }) {
  const p = file.profile;
  const [businessType, setBusinessType] = useState(p.businessType ?? "");
  const [registrationNumber, setRegistrationNumber] = useState(p.registrationNumber ?? "");
  const [tin, setTin] = useState(p.tin ?? "");
  const [incorporationDate, setIncorporationDate] = useState(p.incorporationDate ?? "");
  const [industry, setIndustry] = useState(p.industry ?? "");
  const [description, setDescription] = useState(p.description ?? "");
  const [busy, setBusy] = useState(false);
  const highRisk = file.options.highRiskIndustries.includes(industry);

  async function save(e: FormEvent) {
    e.preventDefault();
    setBusy(true);
    try {
      onSaved(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/profile`, { method: "PUT", body: {
        ...file.profile, businessType: businessType || null, registrationNumber: registrationNumber || null, tin: tin || null,
        incorporationDate: incorporationDate || null, industry: industry || null, description: description || null,
      } }));
    } catch (err) { onError(message(err)); } finally { setBusy(false); }
  }

  return <form onSubmit={(e) => void save(e)}>
    <StepTitle title="About the business" hint="Use the details exactly as registered with the Registrar of Companies." />
    <fieldset disabled={!editable || busy}>
      <label>Type of business<select value={businessType} onChange={(e) => setBusinessType(e.target.value)} required>
        <option value="">Choose…</option>
        {file.options.businessTypes.map((t) => <option key={t} value={t}>{label(t)}</option>)}
      </select></label>
      <div className="grid-2">
        <label>Registration number<input value={registrationNumber} onChange={(e) => setRegistrationNumber(e.target.value.toUpperCase())}
          placeholder={businessType === "SOLE_PROPRIETORSHIP" || businessType === "PARTNERSHIP" ? "BN123456789" : "CS123456789"} maxLength={40} /></label>
        <label>Date registered<input type="date" value={incorporationDate} max={new Date().toISOString().slice(0, 10)}
          onChange={(e) => setIncorporationDate(e.target.value)} /></label>
      </div>
      <label>Tax identification number (TIN)<input value={tin} onChange={(e) => setTin(e.target.value.toUpperCase())} maxLength={20}
        placeholder={businessType === "SOLE_PROPRIETORSHIP" ? "Your Ghana Card PIN, e.g. GHA-123456789-0" : "C0012345678"} />
        <span className="field-hint">A sole proprietor can use their Ghana Card PIN, which is their TIN.</span></label>
      <label>Industry<select value={industry} onChange={(e) => setIndustry(e.target.value)} required>
        <option value="">Choose…</option>
        {file.options.industries.map((t) => <option key={t} value={t}>{label(t)}</option>)}
      </select></label>
      {highRisk && <p className="notice warn small">This industry has extra checks: list everyone who owns 5% or more, not 10%.</p>}
      <label>What does the business sell?<textarea rows={3} maxLength={1000} value={description}
        onChange={(e) => setDescription(e.target.value)} placeholder="For example: home-cooked meals delivered to offices in Accra" /></label>
    </fieldset>
    <StepActions editable={editable} busy={busy} />
  </form>;
}

function LocationStep({ file, editable, onSaved, onError }: StepProps & { onSaved: (f: KybFile) => void }) {
  const p = file.profile;
  const [digitalAddress, setDigitalAddress] = useState(p.digitalAddress ?? "");
  const [streetAddress, setStreetAddress] = useState(p.streetAddress ?? "");
  const [city, setCity] = useState(p.city ?? "");
  const [region, setRegion] = useState(p.region ?? "");
  const [volume, setVolume] = useState(p.expectedMonthlyVolumePesewas != null ? String(p.expectedMonthlyVolumePesewas / 100) : "");
  const [ticket, setTicket] = useState(p.averageTicketPesewas != null ? String(p.averageTicketPesewas / 100) : "");
  const [sellsOnline, setSellsOnline] = useState(p.sellsOnline);
  const [website, setWebsite] = useState(p.website ?? "");
  const [busy, setBusy] = useState(false);
  const gpsOk = !digitalAddress || looksLikeGhanaPostGps(digitalAddress);

  async function save(e: FormEvent) {
    e.preventDefault();
    const v = volume.trim() ? parseMoney(volume) : null;
    const t = ticket.trim() ? parseMoney(ticket) : null;
    if ((volume.trim() && v == null) || (ticket.trim() && t == null)) { onError("Enter amounts in cedis, for example 25,000."); return; }
    setBusy(true);
    try {
      onSaved(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/profile`, { method: "PUT", body: {
        ...file.profile, digitalAddress: digitalAddress || null, streetAddress: streetAddress || null, city: city || null,
        region: region || null, expectedMonthlyVolumePesewas: v, averageTicketPesewas: t, sellsOnline,
        website: website || null,
      } }));
    } catch (err) { onError(message(err)); } finally { setBusy(false); }
  }

  return <form onSubmit={(e) => void save(e)}>
    <StepTitle title="Where you trade and how much" hint="Your main place of business and the sales you expect. Estimates are fine." />
    <fieldset disabled={!editable || busy}>
      <div className="grid-2">
        <label>GhanaPost GPS address<input value={digitalAddress} onChange={(e) => setDigitalAddress(e.target.value.toUpperCase())}
          placeholder="GA-183-8164" maxLength={20} aria-invalid={!gpsOk} />
          {!gpsOk && <span className="field-hint error">Use the format GA-183-8164.</span>}</label>
        <label>Region<select value={region} onChange={(e) => setRegion(e.target.value)}>
          <option value="">Choose…</option>
          {file.options.regions.map((r) => <option key={r} value={r}>{r}</option>)}
        </select></label>
      </div>
      <div className="grid-2">
        <label>Street address <span className="muted small">(optional)</span><input value={streetAddress} maxLength={300}
          onChange={(e) => setStreetAddress(e.target.value)} placeholder="Shop 12, Oxford Street" /></label>
        <label>City or town<input value={city} maxLength={80} onChange={(e) => setCity(e.target.value)} placeholder="Accra" /></label>
      </div>
      <div className="grid-2">
        <label>Expected sales per month ({config.defaultCurrency})<input inputMode="decimal" value={volume} onChange={(e) => setVolume(e.target.value)} placeholder="25,000" /></label>
        <label>Typical sale ({config.defaultCurrency})<input inputMode="decimal" value={ticket} onChange={(e) => setTicket(e.target.value)} placeholder="80" /></label>
      </div>
      <label className="checkbox"><input type="checkbox" checked={sellsOnline} onChange={(e) => setSellsOnline(e.target.checked)} />
        We also sell online</label>
      {sellsOnline && <label>Website or online shop<input value={website} maxLength={300} onChange={(e) => setWebsite(e.target.value)}
        placeholder="https://" /></label>}
    </fieldset>
    <StepActions editable={editable} busy={busy} />
  </form>;
}

function PeopleStep({ file, editable, onChange, onError, onNext }: StepProps & { onChange: (f: KybFile) => void; onNext: () => void }) {
  const empty = { fullName: "", director: true, significantControl: false, ownership: "", dateOfBirth: "", nationality: "GH", idNumber: "", pep: false, pepDetails: "" };
  const [form, setForm] = useState(empty);
  const [adding, setAdding] = useState(file.people.length === 0);
  const [busy, setBusy] = useState(false);
  const total = file.people.reduce((s, p) => s + p.ownershipBps, 0);
  const threshold = formatPercent(file.ownershipThresholdBps);
  const type = file.profile.businessType;

  async function add(e: FormEvent) {
    e.preventDefault();
    const bps = form.ownership.trim() ? percentToBps(form.ownership) : 0;
    if (bps == null) { onError("Enter the share as a percentage, for example 60."); return; }
    setBusy(true);
    try {
      onChange(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/people`, { body: {
        fullName: form.fullName, director: form.director, significantControl: form.significantControl, ownershipBps: bps, dateOfBirth: form.dateOfBirth || null,
        nationality: form.nationality, idNumber: form.idNumber, pep: form.pep, pepDetails: form.pep ? form.pepDetails : null,
      } }));
      setForm(empty); setAdding(false);
    } catch (err) { onError(message(err)); } finally { setBusy(false); }
  }

  async function remove(id: string) {
    setBusy(true);
    try { onChange(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/people/${id}`, { method: "DELETE" })); }
    catch (err) { onError(message(err)); } finally { setBusy(false); }
  }

  return <div>
    <StepTitle title="Directors, owners and controllers" hint={type === "SOLE_PROPRIETORSHIP" ? "Add yourself as the sole owner with a 100% share."
      : type === "PARTNERSHIP" ? "List every partner and their ownership share."
        : `List all directors, natural persons with ${threshold} or more direct or indirect ownership, anyone with significant control, and Ghanaian politically exposed persons with any interest.`} />
    {file.people.length > 0 && <div className="table-wrap"><table className="grid">
      <thead><tr><th>Name</th><th>Role</th><th className="num">Share</th><th>ID</th><th /></tr></thead>
      <tbody>{file.people.map((p) => <tr key={p.id}>
        <td><strong>{p.fullName}</strong>{p.pep && <span className="tag warn" style={{ marginLeft: 6 }}>Public office</span>}</td>
        <td>{[p.director ? "Director" : null, p.ownershipBps > 0 ? "Owner" : null, p.significantControl ? "Controller" : null].filter(Boolean).join(" · ")}</td>
        <td className="num">{formatPercent(p.ownershipBps)}</td>
        <td className="mono small">…{p.idDocumentLast3}</td>
        <td className="num">{editable && <button type="button" className="small secondary" disabled={busy} onClick={() => void remove(p.id)}>Remove</button>}</td>
      </tr>)}</tbody>
      <tfoot><tr><td colSpan={2} className="muted">Total listed ownership</td><td className="num"><strong>{formatPercent(total)}</strong></td><td colSpan={2} /></tr></tfoot>
    </table></div>}

    {editable && !adding && <button type="button" className="secondary" onClick={() => setAdding(true)}>Add a person</button>}
    {editable && adding && <form className="subform" onSubmit={(e) => void add(e)}>
      <fieldset disabled={busy}>
        <div className="grid-2">
          <label>Full name, as on their ID<input required value={form.fullName} maxLength={200} onChange={(e) => setForm({ ...form, fullName: e.target.value })} /></label>
          <label>Date of birth<input type="date" required value={form.dateOfBirth} onChange={(e) => setForm({ ...form, dateOfBirth: e.target.value })} /></label>
        </div>
        <div className="grid-2">
          <label>Nationality<select value={form.nationality} onChange={(e) => setForm({ ...form, nationality: e.target.value })}>
            <option value="GH">Ghanaian</option><option value="NG">Nigerian</option><option value="TG">Togolese</option>
            <option value="CI">Ivorian</option><option value="BF">Burkinabè</option><option value="GB">British</option>
            <option value="US">American</option><option value="CN">Chinese</option><option value="LB">Lebanese</option>
            <option value="IN">Indian</option>
          </select></label>
          <label>{form.nationality === "GH" ? "Ghana Card number" : "Passport number"}<input required value={form.idNumber}
            onChange={(e) => setForm({ ...form, idNumber: e.target.value.toUpperCase() })} placeholder={form.nationality === "GH" ? "GHA-123456789-0" : ""} maxLength={30} /></label>
        </div>
        <div className="grid-2">
          <label className="checkbox"><input type="checkbox" checked={form.director} onChange={(e) => setForm({ ...form, director: e.target.checked })} />Director</label>
          <label>Direct or indirect ownership (%)<input inputMode="decimal" value={form.ownership} onChange={(e) => setForm({ ...form, ownership: e.target.value })} placeholder="0" /></label>
        </div>
        <label className="checkbox"><input type="checkbox" checked={form.significantControl} onChange={(e) => setForm({ ...form, significantControl: e.target.checked })} />Significant control over the business, even without shares</label>
        <label className="checkbox"><input type="checkbox" checked={form.pep} onChange={(e) => setForm({ ...form, pep: e.target.checked })} />
          Holds or has held a prominent public position (or is a close family member or associate of someone who has)</label>
        {form.pep && <label>Which position?<input required maxLength={500} value={form.pepDetails} onChange={(e) => setForm({ ...form, pepDetails: e.target.value })} /></label>}
        <p className="small muted">We keep only a protected fingerprint and the last three characters of the ID number.</p>
        <div className="actions">
          <button type="submit">Add person</button>
          {file.people.length > 0 && <button type="button" className="secondary" onClick={() => setAdding(false)}>Cancel</button>}
        </div>
      </fieldset>
    </form>}
    <div className="step-actions"><button type="button" onClick={onNext} disabled={file.people.length === 0}>Continue</button></div>
  </div>;
}

function DocumentsStep({ file, editable, onChange, onError, onNext }: StepProps & { onChange: (f: KybFile) => void; onNext: () => void }) {
  const [uploading, setUploading] = useState<string | null>(null);
  const needed = useMemo(() => {
    const list: Array<{ key: string; type: string; personId: string | null; title: string }> = documentsRequired(file.profile.businessType)
      .map((t) => ({ key: t, type: t, personId: null, title: label(t) }));
    for (const p of file.people) list.push({ key: `PERSON_ID:${p.id}`, type: "PERSON_ID", personId: p.id, title: `ID for ${p.fullName}` });
    return list;
  }, [file.profile.businessType, file.people]);

  async function upload(slot: { key: string; type: string; personId: string | null }, f: File | undefined) {
    if (!f) return;
    const problem = fileProblem(f);
    if (problem) { onError(problem); return; }
    setUploading(slot.key);
    try {
      onChange(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/documents`, { timeoutMs: config.kybUploadTimeoutMs, body: {
        documentType: slot.type, personId: slot.personId, fileName: f.name, contentBase64: await readAsBase64(f),
      } }));
    } catch (err) { onError(message(err)); } finally { setUploading(null); }
  }

  async function remove(id: string) {
    try { onChange(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/documents/${id}`, { method: "DELETE" })); }
    catch (err) { onError(message(err)); }
  }

  const docsFor = (type: string, personId: string | null) => file.documents.filter((d) => d.documentType === type && (d.personId ?? null) === personId);

  return <div>
    <StepTitle title="Documents" hint="Clear photos or scans, PDF, JPEG or PNG, up to 5 MB each. Documents are encrypted and seen only by our compliance team." />
    {!file.profile.businessType && <p className="notice">Choose your type of business first, so we know which documents to ask for.</p>}
    <ul className="doc-list">
      {needed.map((slot) => {
        const docs = docsFor(slot.type, slot.personId);
        const ok = docs.some((d) => d.status !== "REJECTED");
        return <li key={slot.key} className={ok ? "done" : ""}>
          <div className="doc-title"><span className="doc-check" aria-hidden="true">{ok ? "✓" : ""}</span>{slot.title}</div>
          {docs.map((d) => <div key={d.id} className="doc-file">
            <span className="mono small">{d.fileName}</span>
            <span className="muted small">{Math.max(1, Math.round(d.sizeBytes / 1024))} KB</span>
            <span className={`tag ${d.status === "ACCEPTED" ? "active" : d.status === "REJECTED" ? "failed" : "pending"}`}>
              {d.status === "UPLOADED" ? "Uploaded" : d.status === "ACCEPTED" ? "Accepted" : "Not accepted"}</span>
            {d.reviewNote && <span className="small">{d.reviewNote}</span>}
            {editable && d.status !== "ACCEPTED" && <button type="button" className="small secondary" onClick={() => void remove(d.id)}>Remove</button>}
          </div>)}
          {editable && !ok && <label className="file-pick">
            <input type="file" accept="application/pdf,image/jpeg,image/png" disabled={uploading !== null}
              onChange={(e) => { void upload(slot, e.target.files?.[0]); e.target.value = ""; }} />
            <span className="button secondary small">{uploading === slot.key ? "Uploading…" : "Choose file"}</span>
          </label>}
        </li>;
      })}
    </ul>
    <div className="step-actions"><button type="button" onClick={onNext}>Continue</button></div>
  </div>;
}

function ReviewStep({ file, role, editable, onJump, onSubmitted, onError }: StepProps & {
  role: string; onJump: (s: KybStep) => void; onSubmitted: (f: KybFile) => void;
}) {
  const [accept, setAccept] = useState(false);
  const [allOwners, setAllOwners] = useState(false);
  const [truthful, setTruthful] = useState(false);
  const [busy, setBusy] = useState(false);
  const p = file.profile;

  async function submit() {
    setBusy(true);
    try {
      onSubmitted(await api<KybFile>(`/v1/merchants/${file.merchantId}/kyb/submission`, { body: {
        termsVersion: file.termsVersion, acceptTerms: accept, confirmAllOwnersListed: allOwners, confirmInformationTrue: truthful,
      } }));
    } catch (err) { onError(message(err)); } finally { setBusy(false); }
  }

  const rows: Array<[string, ReactNode, KybStep]> = [
    ["Business type", label(p.businessType) || "—", 0], ["Registration number", p.registrationNumber ?? "—", 0],
    ["TIN", p.tin ?? "—", 0], ["Industry", label(p.industry) || "—", 0],
    ["Address", [p.digitalAddress, p.streetAddress, p.city, p.region].filter(Boolean).join(", ") || "—", 1],
    ["Expected sales per month", p.expectedMonthlyVolumePesewas != null ? formatMoney(p.expectedMonthlyVolumePesewas) : "—", 1],
    ["Directors and owners", file.people.map((x) => x.fullName).join(", ") || "—", 2],
    ["Documents", `${file.documents.length} uploaded`, 3],
  ];

  return <div>
    <StepTitle title={file.status === "SUBMITTED" || file.status === "APPROVED" ? "What you submitted" : "Check and submit"}
      hint={file.submittedAt ? `Submitted ${new Date(file.submittedAt).toLocaleString()}.` : "Make sure everything is right before you submit."} />
    {file.missing.length > 0 && <div className="notice warn" role="status">
      <strong>Still needed</strong>
      <ul className="missing-list">{file.missing.map((m) => <li key={m.code}>
        <button type="button" className="link" onClick={() => onJump(stepForMissing(m.code))}>{m.message}</button></li>)}</ul>
    </div>}
    <dl className="summary-list">{rows.map(([k, v, s]) => <div key={k}>
      <dt>{k}</dt><dd>{v}</dd>
      {editable && <dd className="summary-edit"><button type="button" className="link" onClick={() => onJump(s)}>Change</button></dd>}
    </div>)}</dl>
    {editable && role === "owner" && <>
      <label className="checkbox"><input type="checkbox" checked={allOwners} onChange={(e) => setAllOwners(e.target.checked)} />
        <span>{file.profile.businessType === "SOLE_PROPRIETORSHIP" ? "I have listed the single 100% proprietor." : file.profile.businessType === "PARTNERSHIP" ? "I have listed all partners." : `I have listed all directors, natural persons with at least ${formatPercent(file.ownershipThresholdBps)} direct or indirect ownership, people with significant control, and Ghanaian politically exposed persons with any interest.`}</span></label>
      <label className="checkbox"><input type="checkbox" checked={truthful} onChange={(e) => setTruthful(e.target.checked)} />
        <span>The information and documents are true and complete. I’ll tell ELEPAY if they change.</span></label>
      <label className="checkbox"><input type="checkbox" checked={accept} onChange={(e) => setAccept(e.target.checked)} />
        <span>I accept the <a href="/legal/merchant-terms" target="_blank" rel="noreferrer">ELEPAY merchant terms</a> (version {file.termsVersion}).</span></label>
      <div className="step-actions">
        <button type="button" disabled={busy || file.missing.length > 0 || !accept || !allOwners || !truthful} onClick={() => void submit()}>
          {busy ? "Submitting…" : "Submit for review"}</button>
      </div>
    </>}
    {editable && role !== "owner" && <p className="notice">Everything is ready when nothing is listed as still needed. The business owner submits it.</p>}
    {file.status === "SUBMITTED" && <p className="notice info">Our compliance team usually reviews within one working day. We’ll contact you if anything else is needed.</p>}
  </div>;
}

function StepTitle({ title, hint }: { title: string; hint: string }) {
  return <div className="step-title"><h3>{title}</h3><p className="muted">{hint}</p></div>;
}

function StepActions({ editable, busy }: { editable: boolean; busy: boolean }) {
  if (!editable) return null;
  return <div className="step-actions"><button type="submit" disabled={busy}>{busy ? "Saving…" : "Save and continue"}</button></div>;
}

// ---- staff review --------------------------------------------------------------------------------

/** Compliance staff read a merchant's KYB file, open and judge each document, and can send it back. */
export function KybReviewPanel({ merchantId, onClose }: { merchantId: string; onClose: () => void }) {
  const [file, setFile] = useState<KybFile | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<string | null>(null);
  const [note, setNote] = useState("");
  const [busy, setBusy] = useState(false);

  const load = useCallback(() => {
    setLoading(true);
    api<KybFile>(`/v1/ops/merchants/${encodeURIComponent(merchantId)}/kyb`)
      .then((res) => { setFile(res); setError(null); })
      .catch((e) => setError(message(e)))
      .finally(() => setLoading(false));
  }, [merchantId]);
  useEffect(load, [load]);

  async function open(d: KybDocument) {
    setBusy(true);
    try {
      const c = await api<{ fileName: string; contentType: string; contentBase64: string }>(
        `/v1/ops/merchants/${encodeURIComponent(merchantId)}/kyb/documents/${encodeURIComponent(d.id)}/content`);
      const bytes = Uint8Array.from(atob(c.contentBase64), (ch) => ch.charCodeAt(0));
      const url = URL.createObjectURL(new Blob([bytes], { type: c.contentType }));
      window.open(url, "_blank", "noopener");
      window.setTimeout(() => URL.revokeObjectURL(url), config.kybObjectUrlRevokeMs);
    } catch (e) { setError(message(e)); } finally { setBusy(false); }
  }

  async function judge(d: KybDocument, decision: "accept" | "reject") {
    const rawReason = decision === "reject" ? window.prompt("What is wrong with this document? The merchant will see this.") : null;
    if (decision === "reject" && rawReason === null) return;
    const reason = rawReason?.trim() ?? null;
    if (decision === "reject" && !reason) {
      setError("Enter a rejection reason for the merchant.");
      return;
    }
    setBusy(true);
    try { setFile(await api<KybFile>(`/v1/ops/merchants/${encodeURIComponent(merchantId)}/kyb/documents/${encodeURIComponent(d.id)}/review`, { body: { decision, note: reason } })); setError(null); }
    catch (e) { setError(message(e)); } finally { setBusy(false); }
  }

  async function sendBack() {
    setBusy(true);
    try { setFile(await api<KybFile>(`/v1/ops/merchants/${encodeURIComponent(merchantId)}/kyb/changes-requested`, { body: { note } })); setNote(""); setError(null); }
    catch (e) { setError(message(e)); } finally { setBusy(false); }
  }

  if (!file) return (
    <div className="panel">
      {error ? (
        <p className="notice error" role="alert">
          {error}{" "}
          <button type="button" className="secondary small" onClick={load}>Retry</button>
        </p>
      ) : loading ? (
        <p className="muted" role="status">Loading KYB file…</p>
      ) : null}
    </div>
  );
  const p = file.profile;
  const tone = kybStatusTone(file.status);
  const pending = file.documents.filter((d) => d.status !== "ACCEPTED").length;
  return <div className="panel kyb-review">
    <div className="kyb-header">
      <h3>KYB file <span className={`tag ${tone.tag}`} style={{ marginLeft: 8, verticalAlign: "middle" }}>{tone.text}</span></h3>
      <button type="button" className="small secondary" onClick={onClose}>Close</button>
    </div>
    {error && <p className="notice error" role="alert">{error}</p>}
    <dl className="summary-list compact">
      <div><dt>Type</dt><dd>{label(p.businessType) || "—"}</dd></div>
      <div><dt>Registration</dt><dd className="mono">{p.registrationNumber ?? "—"}</dd></div>
      <div><dt>TIN</dt><dd className="mono">{p.tin ?? "—"}</dd></div>
      <div><dt>Industry</dt><dd>{label(p.industry) || "—"}{p.industry && file.options.highRiskIndustries.includes(p.industry) && <span className="tag warn" style={{ marginLeft: 6 }}>High risk</span>}</dd></div>
      <div><dt>Address</dt><dd>{[p.digitalAddress, p.streetAddress, p.city, p.region].filter(Boolean).join(", ") || "—"}</dd></div>
      <div><dt>Expected volume</dt><dd>{p.expectedMonthlyVolumePesewas != null ? `${formatMoney(p.expectedMonthlyVolumePesewas)} / month` : "—"}</dd></div>
      <div><dt>Website</dt><dd>{p.website ?? "—"}</dd></div>
      <div><dt>Sells</dt><dd>{p.description ?? "—"}</dd></div>
    </dl>
    <h4>People</h4>
    <table className="grid"><tbody>{file.people.map((x) => <tr key={x.id}>
      <td>{x.fullName}{x.pep && <span className="tag warn" style={{ marginLeft: 6 }}>PEP: {x.pepDetails}</span>}</td>
      <td>{[x.director ? "Director" : null, x.significantControl ? "Controller" : null].filter(Boolean).join(" · ")}</td><td className="num">{formatPercent(x.ownershipBps)}</td>
      <td className="small muted">{x.nationality} · ID …{x.idDocumentLast3} · born {x.dateOfBirth}</td>
    </tr>)}</tbody></table>
    <h4>Documents {pending > 0 && <span className="muted small">({pending} to review)</span>}</h4>
    <table className="grid"><tbody>{file.documents.map((d) => <tr key={d.id}>
      <td>{label(d.documentType)}{d.personId && <span className="muted small"> · {file.people.find((x) => x.id === d.personId)?.fullName}</span>}</td>
      <td><button type="button" className="link" onClick={() => void open(d)}>{d.fileName}</button></td>
      <td><span className={`tag ${d.status === "ACCEPTED" ? "active" : d.status === "REJECTED" ? "failed" : "pending"}`}>{label(d.status)}</span></td>
      <td className="num">{d.status !== "ACCEPTED" && <>
        <button type="button" className="small" disabled={busy} onClick={() => void judge(d, "accept")}>Accept</button>{" "}
        <button type="button" className="small secondary" disabled={busy} onClick={() => void judge(d, "reject")}>Reject</button>
      </>}</td>
    </tr>)}</tbody></table>
    {file.status === "SUBMITTED" && <div className="subform">
      <label>Send back to the merchant with a note<textarea rows={2} maxLength={1000} value={note} onChange={(e) => setNote(e.target.value)} /></label>
      <button type="button" className="secondary" disabled={busy || !note.trim()} onClick={() => void sendBack()}>Request changes</button>
    </div>}
    <p className="small muted">Approving the merchant needs a submitted file with every document accepted. Opening a document is recorded in the audit log.</p>
  </div>;
}
