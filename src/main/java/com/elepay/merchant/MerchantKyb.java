package com.elepay.merchant;

import com.elepay.common.ApiException;
import com.elepay.common.Audit;
import com.elepay.common.SecretCodeHasher;
import com.elepay.identity.Actor;
import com.elepay.identity.Duty;
import com.elepay.security.MasterKeyRing;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * Know-your-business (KYB) file for a merchant: business details, the directors and beneficial owners, and the
 * supporting documents, built step by step by the business owner or an admin and submitted for review.
 *
 * <p>Ghana rules it follows: business names and companies are registered with the Office of the Registrar of
 * Companies; under Companies Regulations, 2023 (L.I. 2473), reg. 44, the unlisted-company threshold is 5%.
 * We use that conservative intake threshold where listing is unknown, also capturing control and domestic PEPs.
 * A Ghana Card PIN serves as an individual's TIN; addresses use the
 * GhanaPost GPS digital address.
 *
 * <p>ID numbers are kept only as a keyed hash and the last three characters. Documents are encrypted at rest
 * and opened only by onboarding staff, and every opening is audited. Staff can't approve a merchant until its file
 * is submitted and every document has been accepted.
 */
@RestController
@RequestMapping("/v1")
public class MerchantKyb {
    public static final String TERMS_VERSION = "2026-12";
    static final int MAX_FILE_BYTES = 5 * 1024 * 1024;
    private static final String ID_HASH_PURPOSE = "kyb-person-id";
    private static final String TIN_HASH_PURPOSE = "kyb-personal-tin";
    private static final String MASKED_CARD_TIN_PREFIX = "GHA-********";

    static final Set<String> BUSINESS_TYPES = Set.of("SOLE_PROPRIETORSHIP", "PARTNERSHIP", "LIMITED_COMPANY",
            "COMPANY_LIMITED_BY_GUARANTEE");
    static final Set<String> HIGH_RISK_INDUSTRIES = Set.of("REAL_ESTATE", "PRECIOUS_METALS_AND_MINING", "MONEY_SERVICES",
            "GAMING_AND_BETTING", "CAR_DEALERS", "TRAVEL_AGENCIES");
    static final Set<String> INDUSTRIES;
    static {
        var all = new java.util.TreeSet<>(Set.of("GENERAL_RETAIL", "FOOD_AND_RESTAURANTS", "GROCERIES", "FASHION",
                "ELECTRONICS", "HEALTH_AND_PHARMACY", "EDUCATION", "TRANSPORT_AND_LOGISTICS", "HOSPITALITY",
                "PROFESSIONAL_SERVICES", "AGRICULTURE", "CONSTRUCTION", "MEDIA_AND_ENTERTAINMENT", "NGO_AND_CHARITY",
                "E_COMMERCE", "SOFTWARE_AND_DIGITAL"));
        all.addAll(HIGH_RISK_INDUSTRIES);
        INDUSTRIES = java.util.Collections.unmodifiableSet(all);
    }
    static final Set<String> REGIONS = Set.of("Ahafo", "Ashanti", "Bono", "Bono East", "Central", "Eastern",
            "Greater Accra", "North East", "Northern", "Oti", "Savannah", "Upper East", "Upper West", "Volta",
            "Western", "Western North");
    static final Set<String> DOCUMENT_TYPES = Set.of("BUSINESS_REGISTRATION_CERTIFICATE", "CERTIFICATE_OF_INCORPORATION",
            "COMPANY_EXTRACT", "COMPANY_CONSTITUTION", "PARTNERSHIP_AGREEMENT", "TIN_CERTIFICATE", "PROOF_OF_ADDRESS",
            "PERSON_ID", "BANK_STATEMENT", "OTHER");

    private final JdbcClient db;
    private final MerchantAccess access;
    private final MasterKeyRing keys;
    private final SecretCodeHasher hasher;
    private final Audit audit;
    private final org.springframework.context.ApplicationEventPublisher events;
    private volatile boolean requiredForApproval;

    MerchantKyb(JdbcClient db, MerchantAccess access, MasterKeyRing keys, SecretCodeHasher hasher, Audit audit,
                org.springframework.context.ApplicationEventPublisher events,
                @Value("${elepay.merchant.kyb.required-for-approval:true}") boolean requiredForApproval) {
        this.db = db;
        this.access = access;
        this.keys = keys;
        this.hasher = hasher;
        this.audit = audit;
        this.events = events;
        this.requiredForApproval = requiredForApproval;
    }

    private com.elepay.identity.StaffRoleGrants staffGrants;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setStaffGrants(com.elepay.identity.StaffRoleGrants staffGrants) {
        this.staffGrants = staffGrants;
    }

    /** For tests that exercise the approval gate on a profile where it is off. */
    public void setRequiredForApproval(boolean required) {
        this.requiredForApproval = required;
    }

    // ---- views -----------------------------------------------------------------------------------

    public record Profile(String businessType, String registrationNumber, String tin, LocalDate incorporationDate,
                          String industry, String description, String website, String digitalAddress,
                          String streetAddress, String city, String region, Long expectedMonthlyVolumePesewas,
                          Long averageTicketPesewas, Boolean sellsOnline) {}

    public record Person(UUID id, String fullName, boolean director, int ownershipBps, LocalDate dateOfBirth,
                         String nationality, String idDocumentLast3, boolean pep, String pepDetails, boolean significantControl) {}

    public record Document(UUID id, String documentType, UUID personId, String fileName, String contentType,
                           int sizeBytes, String sha256, String status, String reviewNote, OffsetDateTime uploadedAt) {}

    public record Missing(String code, String message) {}

    public record KybFile(UUID merchantId, String status, Profile profile, List<Person> people,
                          List<Document> documents, List<Missing> missing, int ownershipThresholdBps,
                          String termsVersion, OffsetDateTime termsAcceptedAt, OffsetDateTime submittedAt,
                          String reviewerNote, Options options) {}

    public record Options(List<String> businessTypes, List<String> industries, List<String> highRiskIndustries,
                          List<String> regions, List<String> documentTypes) {}

    private static final Options OPTIONS = new Options(List.copyOf(new java.util.TreeSet<>(BUSINESS_TYPES)),
            List.copyOf(INDUSTRIES), List.copyOf(new java.util.TreeSet<>(HIGH_RISK_INDUSTRIES)),
            List.copyOf(new java.util.TreeSet<>(REGIONS)), List.copyOf(new java.util.TreeSet<>(DOCUMENT_TYPES)));

    // ---- merchant side -----------------------------------------------------------------------------

    @GetMapping("/merchants/{merchantId}/kyb")
    public KybFile getKyb(@PathVariable UUID merchantId) {
        // Directors' names, dates of birth and PEP details: owner or admin only, never a cashier or a view-scoped key.
        editor(merchantId);
        return file(merchantId);
    }

    @PutMapping("/merchants/{merchantId}/kyb/profile")
    @Transactional
    public KybFile saveKybProfile(@PathVariable UUID merchantId, @RequestBody Profile p) {
        editor(merchantId);
        lockEditable(merchantId);
        if (p == null) throw ApiException.badRequest("missing_profile", "Send the business details");
        String type = upper(p.businessType());
        if (type != null && !BUSINESS_TYPES.contains(type)) throw ApiException.badRequest("invalid_business_type", "Choose a business type from the list");
        String reg = upper(clean(p.registrationNumber(), 40));
        if (reg != null && !reg.matches("[A-Z]{2,3}[0-9]{6,12}")) {
            throw ApiException.badRequest("invalid_registration_number", "Enter the registration number as shown on the certificate, for example CS123456789 or BN123456789");
        }
        String tin = upper(clean(p.tin(), 20));
        String tinHash = null;
        if (tin != null) {
            if (tin.startsWith(MASKED_CARD_TIN_PREFIX)) {
                // Other wizard steps send the saved profile back. Accept only the exact existing mask;
                // a caller must not invent a masked ID to pass the completeness checks.
                record SavedTin(String masked, String hash) {}
                var saved = db.sql("SELECT tin, personal_tin_hash FROM merchant_kyb_profile WHERE merchant_id = ?")
                        .param(merchantId).query((rs, n) -> new SavedTin(rs.getString(1), rs.getString(2))).single();
                if (!"SOLE_PROPRIETORSHIP".equals(type) || !tin.equals(saved.masked())) {
                    throw ApiException.badRequest("invalid_tin", "Enter the full TIN to change it");
                }
                tinHash = saved.hash();
            } else if (tin.matches("GHA-[0-9]{9}-[0-9]")) {
                if (!"SOLE_PROPRIETORSHIP".equals(type)) {
                    throw ApiException.badRequest("invalid_tin", "Enter the registered business TIN for this business type");
                }
                if (!com.elepay.common.GhanaCardFormat.isValidFormat(tin)) {
                    throw ApiException.badRequest("invalid_tin", "Enter a valid Ghana Card PIN (check digit did not match)");
                }
                tinHash = hasher.hash(TIN_HASH_PURPOSE, merchantId.toString(), tin);
                tin = MASKED_CARD_TIN_PREFIX + tin.substring(tin.length() - 3);
            } else if (!tin.matches("[CGPEV][0-9]{10}")) {
                throw ApiException.badRequest("invalid_tin", "Enter the GRA TIN (for example C0012345678), or the owner's Ghana Card PIN for a sole proprietor");
            }
        }
        if (p.incorporationDate() != null && (p.incorporationDate().isAfter(LocalDate.now()) || p.incorporationDate().isBefore(LocalDate.of(1900, 1, 1)))) {
            throw ApiException.badRequest("invalid_incorporation_date", "Enter a real registration date");
        }
        String industry = upper(p.industry());
        if (industry != null && !INDUSTRIES.contains(industry)) throw ApiException.badRequest("invalid_industry", "Choose an industry from the list");
        String website = clean(p.website(), 300);
        if (website != null && !website.matches("https?://[^\\s]+\\.[^\\s]+")) throw ApiException.badRequest("invalid_website", "Enter the full website address, starting with https://");
        String gps = upper(clean(p.digitalAddress(), 20));
        if (gps != null && !gps.matches("[A-Z]{2}-[0-9]{3,4}-[0-9]{3,4}")) {
            throw ApiException.badRequest("invalid_digital_address", "Enter the GhanaPost GPS address, for example GA-183-8164");
        }
        String region = clean(p.region(), 40);
        if (region != null && REGIONS.stream().noneMatch(region::equalsIgnoreCase)) throw ApiException.badRequest("invalid_region", "Choose a region from the list");
        if (region != null) region = REGIONS.stream().filter(region::equalsIgnoreCase).findFirst().orElseThrow();
        if (p.expectedMonthlyVolumePesewas() != null && p.expectedMonthlyVolumePesewas() < 0
                || p.averageTicketPesewas() != null && p.averageTicketPesewas() < 0) {
            throw ApiException.badRequest("invalid_amount", "Amounts can't be negative");
        }
        db.sql("""
                INSERT INTO merchant_kyb_profile (merchant_id, business_type, registration_number, tin, personal_tin_hash, incorporation_date,
                    industry, description, website, digital_address, street_address, city, region,
                    expected_monthly_volume_pesewas, average_ticket_pesewas, sells_online, updated_at)
                VALUES (:m, :type, :reg, :tin, :tin_hash, :inc, :ind, :desc, :web, :gps, :street, :city, :region, :vol, :ticket, :online, now())
                ON CONFLICT (merchant_id) DO UPDATE SET business_type = EXCLUDED.business_type,
                    registration_number = EXCLUDED.registration_number, tin = EXCLUDED.tin, personal_tin_hash = EXCLUDED.personal_tin_hash,
                    incorporation_date = EXCLUDED.incorporation_date, industry = EXCLUDED.industry,
                    description = EXCLUDED.description, website = EXCLUDED.website,
                    digital_address = EXCLUDED.digital_address, street_address = EXCLUDED.street_address,
                    city = EXCLUDED.city, region = EXCLUDED.region,
                    expected_monthly_volume_pesewas = EXCLUDED.expected_monthly_volume_pesewas,
                    average_ticket_pesewas = EXCLUDED.average_ticket_pesewas, sells_online = EXCLUDED.sells_online,
                    updated_at = now()""")
                .param("m", merchantId).param("type", type).param("reg", reg).param("tin", tin).param("tin_hash", tinHash)
                .param("inc", p.incorporationDate()).param("ind", industry).param("desc", clean(p.description(), 1000))
                .param("web", website).param("gps", gps).param("street", clean(p.streetAddress(), 300))
                .param("city", clean(p.city(), 80)).param("region", region)
                .param("vol", p.expectedMonthlyVolumePesewas()).param("ticket", p.averageTicketPesewas())
                .param("online", Boolean.TRUE.equals(p.sellsOnline())).update();
        return file(merchantId);
    }

    public record PersonRequest(String fullName, Boolean director, Integer ownershipBps, LocalDate dateOfBirth,
                                String nationality, String idNumber, Boolean pep, String pepDetails, Boolean significantControl) {}

    @PostMapping("/merchants/{merchantId}/kyb/people")
    @Transactional
    public KybFile addKybPerson(@PathVariable UUID merchantId, @RequestBody PersonRequest r) {
        editor(merchantId);
        lockEditable(merchantId);
        if (r == null) throw ApiException.badRequest("missing_person", "Send the person's details");
        String name = clean(r.fullName(), 200);
        if (name == null || name.split("\\s+").length < 2) throw ApiException.badRequest("invalid_name", "Enter the person's full name as on their ID");
        int bps = r.ownershipBps() == null ? 0 : r.ownershipBps();
        boolean director = Boolean.TRUE.equals(r.director());
        boolean control = Boolean.TRUE.equals(r.significantControl());
        if (bps < 0 || bps > 10_000) throw ApiException.badRequest("invalid_ownership", "Ownership must be between 0% and 100%");
        if (!director && bps == 0 && !control) throw ApiException.badRequest("not_a_key_person", "Add directors, owners or people with significant control");
        if (r.dateOfBirth() == null || r.dateOfBirth().isAfter(LocalDate.now().minusYears(18))
                || r.dateOfBirth().isBefore(LocalDate.now().minusYears(120))) {
            throw ApiException.badRequest("invalid_date_of_birth", "Directors and owners must be 18 or older");
        }
        String nationality = upper(clean(r.nationality(), 2));
        if (nationality == null || !nationality.matches("[A-Z]{2}")) throw ApiException.badRequest("invalid_nationality", "Give the nationality as a two-letter country code, for example GH");
        String id = upper(clean(r.idNumber(), 30));
        if (id == null) throw ApiException.badRequest("missing_id", "Enter the Ghana Card or passport number");
        if ("GH".equals(nationality) && !com.elepay.common.GhanaCardFormat.isValidFormat(id)) {
            throw ApiException.badRequest("invalid_ghana_card", "Enter a valid Ghana Card number as GHA-000000000-0");
        }
        if (!id.matches("[A-Z0-9-]{6,30}")) throw ApiException.badRequest("invalid_id", "Enter the ID number as printed");
        boolean pep = Boolean.TRUE.equals(r.pep());
        String pepDetails = clean(r.pepDetails(), 500);
        if (pep && pepDetails == null) throw ApiException.badRequest("pep_details_required", "Say which public position the person holds or held");
        long total = db.sql("SELECT COALESCE(sum(ownership_bps), 0) FROM merchant_kyb_person WHERE merchant_id = ?")
                .param(merchantId).query(Long.class).single();
        if (total + bps > 10_000) throw ApiException.badRequest("ownership_over_100", "Ownership across everyone listed can't be more than 100%");
        if (db.sql("SELECT count(*) FROM merchant_kyb_person WHERE merchant_id = ?").param(merchantId).query(Long.class).single() >= 25) {
            throw ApiException.conflict("too_many_people", "Up to 25 people can be listed");
        }
        String hash = hasher.hash(ID_HASH_PURPOSE, merchantId.toString(), id);
        for (String existing : db.sql("SELECT id_document_hash FROM merchant_kyb_person WHERE merchant_id = ?").param(merchantId).query(String.class).list()) {
            if (hasher.matches(existing, ID_HASH_PURPOSE, merchantId.toString(), id, null)) {
                throw ApiException.conflict("person_already_listed", "This person is already listed");
            }
        }
        UUID personId = UUID.randomUUID();
        db.sql("""
                INSERT INTO merchant_kyb_person (id, merchant_id, full_name, is_director, ownership_bps, date_of_birth,
                    nationality, id_document_hash, id_document_last3, is_pep, pep_details, significant_control)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(personId, merchantId, name, director, bps, r.dateOfBirth(), nationality, hash,
                        id.substring(id.length() - 3), pep, pep ? pepDetails : null, control).update();
        audit.record(Actor.current().subject(), "merchant.kyb.person_added", "merchant:" + merchantId,
                Map.of("person", personId.toString(), "pep", pep, "significantControl", control));
        // Every director and owner is screened against sanctions and PEP lists; a hit holds the merchant's activation.
        if (events != null) events.publishEvent(new com.elepay.common.SubjectOnboarded("merchant", merchantId, name));
        return file(merchantId);
    }

    @DeleteMapping("/merchants/{merchantId}/kyb/people/{personId}")
    @Transactional
    public KybFile removeKybPerson(@PathVariable UUID merchantId, @PathVariable UUID personId) {
        var who = editor(merchantId);
        lockEditable(merchantId);
        // Person removal cascades to their documents: never let it erase an accepted document.
        if (db.sql("SELECT count(*) FROM merchant_kyb_document WHERE merchant_id = ? AND person_id = ? AND status = 'ACCEPTED'")
                .params(merchantId, personId).query(Long.class).single() > 0) {
            throw ApiException.conflict("kyb_person_has_accepted_documents", "An accepted identity document must be reviewed before removing this person");
        }
        int n = db.sql("DELETE FROM merchant_kyb_person WHERE id = ? AND merchant_id = ?").params(personId, merchantId).update();
        if (n != 1) throw ApiException.notFound("Person not found");
        audit.record(who.actor().subject(), "merchant.kyb.person_removed", "merchant:" + merchantId, Map.of("person", personId.toString()));
        return file(merchantId);
    }

    public record DocumentUpload(String documentType, UUID personId, String fileName, String contentBase64) {}

    @PostMapping("/merchants/{merchantId}/kyb/documents")
    @Transactional
    public KybFile uploadKybDocument(@PathVariable UUID merchantId, @RequestBody DocumentUpload r) {
        var who = editor(merchantId);
        lockEditable(merchantId);
        if (r == null) throw ApiException.badRequest("missing_document", "Attach a document");
        String type = upper(r.documentType());
        if (type == null || !DOCUMENT_TYPES.contains(type)) throw ApiException.badRequest("invalid_document_type", "Choose what kind of document this is");
        if ("PERSON_ID".equals(type)) {
            if (r.personId() == null || db.sql("SELECT count(*) FROM merchant_kyb_person WHERE id = ? AND merchant_id = ?")
                    .params(r.personId(), merchantId).query(Long.class).single() != 1) {
                throw ApiException.badRequest("person_required", "Choose whose ID this is");
            }
        } else if (r.personId() != null) {
            throw ApiException.badRequest("person_not_expected", "Only ID documents belong to a person");
        }
        String fileName = clean(r.fileName(), 200);
        if (fileName == null) throw ApiException.badRequest("missing_file_name", "The file needs a name");
        fileName = fileName.replaceAll("[\\\\/\\p{Cntrl}]", "_");
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(r.contentBase64() == null ? "" : r.contentBase64().replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("invalid_file", "The file could not be read");
        }
        if (bytes.length == 0) throw ApiException.badRequest("empty_file", "The file is empty");
        if (bytes.length > MAX_FILE_BYTES) throw ApiException.badRequest("file_too_large", "Files can be up to 5 MB");
        String contentType = sniff(bytes);
        if (contentType == null || !extensionMatchesContentType(fileName, contentType)) {
            throw ApiException.badRequest("unsupported_file", "Upload a PDF, JPEG or PNG file");
        }
        if (db.sql("SELECT count(*) FROM merchant_kyb_document WHERE merchant_id = ?").param(merchantId).query(Long.class).single() >= 40) {
            throw ApiException.conflict("too_many_documents", "Up to 40 documents can be uploaded; remove one first");
        }
        UUID docId = UUID.randomUUID();
        String sha = sha256(bytes);
        db.sql("""
                INSERT INTO merchant_kyb_document (id, merchant_id, document_type, person_id, file_name, content_type,
                    size_bytes, sha256, encrypted_content, uploaded_by)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(docId, merchantId, type, r.personId(), fileName, contentType, bytes.length, sha,
                        keys.encrypt(MasterKeyRing.Purpose.KYB_DOCUMENT, bytes, context(docId)), who.actor().subject())
                .update();
        audit.record(who.actor().subject(), "merchant.kyb.document_uploaded", "merchant:" + merchantId,
                Map.of("document", docId.toString(), "type", type, "sha256", sha));
        return file(merchantId);
    }

    @DeleteMapping("/merchants/{merchantId}/kyb/documents/{documentId}")
    @Transactional
    public KybFile removeKybDocument(@PathVariable UUID merchantId, @PathVariable UUID documentId) {
        var who = editor(merchantId);
        lockEditable(merchantId);
        int n = db.sql("DELETE FROM merchant_kyb_document WHERE id = ? AND merchant_id = ? AND status <> 'ACCEPTED'")
                .params(documentId, merchantId).update();
        if (n != 1) throw ApiException.notFound("Document not found, or already accepted");
        audit.record(who.actor().subject(), "merchant.kyb.document_removed", "merchant:" + merchantId, Map.of("document", documentId.toString()));
        return file(merchantId);
    }

    public record SubmitRequest(String termsVersion, Boolean acceptTerms, Boolean confirmAllOwnersListed,
                                Boolean confirmInformationTrue) {}

    @PostMapping("/merchants/{merchantId}/kyb/submission")
    @Transactional
    public KybFile submitKyb(@PathVariable UUID merchantId, @RequestBody SubmitRequest r) {
        var who = access.require(merchantId, MerchantAccess.Permission.MANAGE);
        who.actor().requireUser();
        if (!"owner".equals(who.role())) throw ApiException.forbidden("Only the business owner can submit");
        lockEditable(merchantId);
        if (r == null || !TERMS_VERSION.equals(r.termsVersion()) || !Boolean.TRUE.equals(r.acceptTerms())) {
            throw ApiException.badRequest("terms_not_accepted", "Read and accept the current merchant terms");
        }
        if (!Boolean.TRUE.equals(r.confirmAllOwnersListed()) || !Boolean.TRUE.equals(r.confirmInformationTrue())) {
            throw ApiException.badRequest("confirmation_required", "Confirm all required owners, partners, directors and controlling persons are listed and the information is true");
        }
        var missing = missing(merchantId);
        if (!missing.isEmpty()) {
            throw ApiException.unprocessable("kyb_incomplete", "Some details are still missing: " + missing.get(0).message());
        }
        db.sql("""
                UPDATE merchant_kyb_profile SET status = 'SUBMITTED', terms_version = ?, terms_accepted_at = now(),
                    terms_accepted_by = ?, submitted_at = now(), submitted_by = ?, updated_at = now()
                WHERE merchant_id = ?""")
                .params(TERMS_VERSION, who.actor().subject(), who.actor().subject(), merchantId).update();
        audit.record(who.actor().subject(), "merchant.kyb.submitted", "merchant:" + merchantId, Map.of("terms", TERMS_VERSION, "ownershipIntakePolicy", "LI-2473-reg44-conservative"));
        return file(merchantId);
    }

    // ---- staff side --------------------------------------------------------------------------------

    @GetMapping("/ops/merchants/{merchantId}/kyb")
    public KybFile getMerchantKybForReview(@PathVariable UUID merchantId) {
        Actor.current().require(Duty.ONBOARD, Duty.VIEW_MERCHANTS);
        exists(merchantId);
        return file(merchantId);
    }

    public record DocumentContent(UUID id, String fileName, String contentType, String sha256, String contentBase64) {}

    @GetMapping("/ops/merchants/{merchantId}/kyb/documents/{documentId}/content")
    public DocumentContent openKybDocument(@PathVariable UUID merchantId, @PathVariable UUID documentId) {
        Actor actor = Actor.current();
        actor.require(Duty.ONBOARD);
        var row = db.sql("""
                SELECT file_name, content_type, sha256, encrypted_content FROM merchant_kyb_document
                WHERE id = ? AND merchant_id = ?""").params(documentId, merchantId)
                .query((rs, n) -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)})
                .optional().orElseThrow(() -> ApiException.notFound("Document not found"));
        byte[] bytes = keys.decryptBytes(MasterKeyRing.Purpose.KYB_DOCUMENT, row[3], context(documentId));
        if (!sha256(bytes).equals(row[2])) throw ApiException.internal("document_integrity", "The stored document failed its integrity check");
        audit.record(actor.subject(), "merchant.kyb.document_opened", "merchant:" + merchantId, Map.of("document", documentId.toString()));
        return new DocumentContent(documentId, row[0], row[1], row[2], Base64.getEncoder().encodeToString(bytes));
    }

    public record DocumentReview(String decision, String note) {}

    @PostMapping("/ops/merchants/{merchantId}/kyb/documents/{documentId}/review")
    @Transactional
    public KybFile reviewKybDocument(@PathVariable UUID merchantId, @PathVariable UUID documentId, @RequestBody DocumentReview r) {
        Actor actor = Actor.current();
        actor.require(Duty.ONBOARD);
        String decision = r == null || r.decision() == null ? "" : r.decision().toLowerCase(Locale.ROOT);
        if (!Set.of("accept", "reject").contains(decision)) throw ApiException.badRequest("invalid_decision", "Decision must be accept or reject");
        String note = clean(r.note(), 500);
        if ("reject".equals(decision) && note == null) throw ApiException.badRequest("note_required", "Tell the merchant what is wrong with the document");
        // Serialize document review, merchant approval and a request to edit the file.
        if (!"SUBMITTED".equals(lockStatus(merchantId))) {
            throw ApiException.conflict("kyb_not_submitted", "Only documents in a submitted KYB file may be reviewed");
        }
        String uploadedBy = db.sql("SELECT uploaded_by FROM merchant_kyb_document WHERE id = ? AND merchant_id = ? FOR UPDATE")
                .params(documentId, merchantId).query(String.class).optional()
                .orElseThrow(() -> ApiException.notFound("Document not found"));
        if (actor.subject().equals(uploadedBy)) throw ApiException.forbidden("You can't review a document you uploaded");
        if (tiedToBusiness(merchantId, actor)) {
            throw ApiException.forbidden("You can't review the KYB file of a business you belong to or created");
        }
        db.sql("UPDATE merchant_kyb_document SET status = ?, review_note = ? WHERE id = ?")
                .params("accept".equals(decision) ? "ACCEPTED" : "REJECTED", note, documentId).update();
        audit.record(actor.subject(), "merchant.kyb.document_" + decision + "ed", "merchant:" + merchantId, Map.of("document", documentId.toString()));
        return file(merchantId);
    }

    public record ChangesRequest(String note) {}

    @PostMapping("/ops/merchants/{merchantId}/kyb/changes-requested")
    @Transactional
    public KybFile requestKybChanges(@PathVariable UUID merchantId, @RequestBody ChangesRequest r) {
        Actor actor = Actor.current();
        actor.require(Duty.ONBOARD);
        String note = clean(r == null ? null : r.note(), 1000);
        if (note == null) throw ApiException.badRequest("note_required", "Tell the merchant what to change");
        int n = db.sql("""
                UPDATE merchant_kyb_profile SET status = 'CHANGES_REQUESTED', reviewer_note = ?, reviewed_by = ?,
                    reviewed_at = now(), updated_at = now()
                WHERE merchant_id = ? AND status = 'SUBMITTED'""").params(note, actor.subject(), merchantId).update();
        if (n != 1) throw ApiException.conflict("kyb_not_submitted", "Only a submitted file can be sent back");
        audit.record(actor.subject(), "merchant.kyb.changes_requested", "merchant:" + merchantId, Map.of());
        return file(merchantId);
    }

    /**
     * Called by the merchant review when staff approve or reject. Approval needs a submitted file with every
     * document accepted.
     */
    void onReview(UUID merchantId, String decision, String reviewer) {
        if ("approve".equals(decision)) {
            if (requiredForApproval) {
                String status = lockStatus(merchantId);
                if (!"SUBMITTED".equals(status) && !"APPROVED".equals(status)) {
                    throw ApiException.conflict("kyb_not_submitted", "The business hasn't submitted its KYB file yet");
                }
                long open = db.sql("SELECT count(*) FROM merchant_kyb_document WHERE merchant_id = ? AND status <> 'ACCEPTED'")
                        .param(merchantId).query(Long.class).single();
                if (open > 0) throw ApiException.conflict("kyb_documents_not_accepted", "Accept or have the merchant replace every document first");
            }
            db.sql("UPDATE merchant_kyb_profile SET status = 'APPROVED', reviewed_by = ?, reviewed_at = now(), updated_at = now() WHERE merchant_id = ? AND status = 'SUBMITTED'")
                    .params(reviewer, merchantId).update();
        } else if ("reject".equals(decision)) {
            db.sql("UPDATE merchant_kyb_profile SET status = 'REJECTED', reviewed_by = ?, reviewed_at = now(), updated_at = now() WHERE merchant_id = ?")
                    .params(reviewer, merchantId).update();
        }
    }

    // ---- internals ---------------------------------------------------------------------------------

    /** The caller is the business's creator or one of its members, under any of their sign-in identities. */
    private boolean tiedToBusiness(UUID merchantId, Actor actor) {
        List<String> people = new java.util.ArrayList<>(db.sql("SELECT subject FROM merchant_member WHERE merchant_id = ?")
                .param(merchantId).query(String.class).list());
        db.sql("SELECT created_by FROM merchant WHERE id = ?").param(merchantId).query(String.class).optional()
                .ifPresent(people::add);
        String me = actor.subject() == null ? "" : actor.subject().trim();
        if (people.stream().anyMatch(p -> p != null && p.trim().equalsIgnoreCase(me))) return true;
        if (staffGrants == null) return false;
        Set<UUID> tied = staffGrants.accountsFor(people.stream().filter(java.util.Objects::nonNull).toList());
        if (tied.isEmpty()) return false;
        Set<UUID> caller = staffGrants.accountsFor(com.elepay.security.MakerCheckerService.currentActorIdentityTokens(actor.subject()));
        return caller.stream().anyMatch(tied::contains);
    }

    /**
     * Activating a merchant that is not active today needs an approved KYB file, or one that is ready to approve,
     * whichever path the approval takes (direct review or a dual-control fee change after a suspension).
     */
    void requireApprovableForActivation(UUID merchantId) {
        if (!requiredForApproval) return;
        String status = lockStatus(merchantId);
        if ("APPROVED".equals(status)) return;
        if (!"SUBMITTED".equals(status)) {
            throw ApiException.conflict("kyb_not_submitted", "The business hasn't submitted its KYB file yet");
        }
        long open = db.sql("SELECT count(*) FROM merchant_kyb_document WHERE merchant_id = ? AND status <> 'ACCEPTED'")
                .param(merchantId).query(Long.class).single();
        if (open > 0) throw ApiException.conflict("kyb_documents_not_accepted", "Accept or have the merchant replace every document first");
    }

    private MerchantAccess.Access editor(UUID merchantId) {
        var who = access.require(merchantId, MerchantAccess.Permission.MANAGE);
        who.actor().requireUser();
        if (!Set.of("owner", "admin").contains(who.role())) throw ApiException.forbidden("Only the owner or an admin can edit the KYB file");
        return who;
    }

    private void lockEditable(UUID merchantId) {
        db.sql("INSERT INTO merchant_kyb_profile (merchant_id) VALUES (?) ON CONFLICT (merchant_id) DO NOTHING").param(merchantId).update();
        String status = db.sql("SELECT status FROM merchant_kyb_profile WHERE merchant_id = ? FOR UPDATE").param(merchantId)
                .query(String.class).single();
        if (!Set.of("DRAFT", "CHANGES_REQUESTED").contains(status)) {
            throw ApiException.conflict("kyb_locked", "The KYB file is " + status.toLowerCase(Locale.ROOT).replace('_', ' ') + " and can't be changed");
        }
    }

    private void exists(UUID merchantId) {
        if (db.sql("SELECT count(*) FROM merchant WHERE id = ?").param(merchantId).query(Long.class).single() != 1) {
            throw ApiException.notFound("Merchant not found");
        }
    }

    private String lockStatus(UUID merchantId) {
        return db.sql("SELECT status FROM merchant_kyb_profile WHERE merchant_id = ? FOR UPDATE").param(merchantId)
                .query(String.class).optional().orElse("DRAFT");
    }

    private String status(UUID merchantId) {
        return db.sql("SELECT status FROM merchant_kyb_profile WHERE merchant_id = ?").param(merchantId)
                .query(String.class).optional().orElse("DRAFT");
    }

    KybFile file(UUID merchantId) {
        record Meta(String status, String termsVersion, OffsetDateTime termsAt, OffsetDateTime submittedAt, String note) {}
        var profileRow = db.sql("""
                SELECT business_type, registration_number, tin, incorporation_date, industry, description, website,
                       digital_address, street_address, city, region, expected_monthly_volume_pesewas,
                       average_ticket_pesewas, sells_online, status, terms_version, terms_accepted_at, submitted_at, reviewer_note
                FROM merchant_kyb_profile WHERE merchant_id = ?""").param(merchantId)
                .query((rs, n) -> Map.entry(new Profile(rs.getString(1), rs.getString(2), rs.getString(3),
                        rs.getObject(4, LocalDate.class), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8),
                        rs.getString(9), rs.getString(10), rs.getString(11), (Long) rs.getObject(12), (Long) rs.getObject(13),
                        rs.getBoolean(14)), new Meta(rs.getString(15), rs.getString(16),
                        rs.getObject(17, OffsetDateTime.class), rs.getObject(18, OffsetDateTime.class), rs.getString(19))))
                .optional();
        Profile profile = profileRow.map(Map.Entry::getKey).orElse(new Profile(null, null, null, null, null, null, null,
                null, null, null, null, null, null, false));
        Meta meta = profileRow.map(Map.Entry::getValue).orElse(new Meta("DRAFT", null, null, null, null));
        return new KybFile(merchantId, meta.status(), profile, people(merchantId), documents(merchantId),
                missing(merchantId), threshold(profile.businessType()), TERMS_VERSION, meta.termsAt(), meta.submittedAt(),
                meta.note(), OPTIONS);
    }

    private List<Person> people(UUID merchantId) {
        return db.sql("""
                SELECT id, full_name, is_director, ownership_bps, date_of_birth, nationality, id_document_last3, is_pep, pep_details, significant_control
                FROM merchant_kyb_person WHERE merchant_id = ? ORDER BY created_at""").param(merchantId)
                .query((rs, n) -> new Person(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3), rs.getInt(4),
                        rs.getObject(5, LocalDate.class), rs.getString(6), rs.getString(7), rs.getBoolean(8), rs.getString(9), rs.getBoolean(10)))
                .list();
    }

    private List<Document> documents(UUID merchantId) {
        return db.sql("""
                SELECT id, document_type, person_id, file_name, content_type, size_bytes, sha256, status, review_note, uploaded_at
                FROM merchant_kyb_document WHERE merchant_id = ? ORDER BY uploaded_at""").param(merchantId)
                .query((rs, n) -> new Document(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class),
                        rs.getString(4), rs.getString(5), rs.getInt(6), rs.getString(7), rs.getString(8), rs.getString(9),
                        rs.getObject(10, OffsetDateTime.class)))
                .list();
    }

    static int threshold(String businessType) {
        // Business names have a single proprietor; partnerships must list each partner.
        // Listing status is not collected, so the 5% unlisted/high-risk threshold is conservative for companies.
        if ("SOLE_PROPRIETORSHIP".equals(businessType)) return 10_000;
        if ("PARTNERSHIP".equals(businessType)) return 0;
        return 500;
    }

    /** Everything still needed before the file can be submitted, in wizard order. */
    List<Missing> missing(UUID merchantId) {
        KybFileParts parts = new KybFileParts(merchantId);
        List<Missing> out = new ArrayList<>();
        Profile p = parts.profile;
        Map<String, String> required = new LinkedHashMap<>();
        required.put("business_type", p == null ? null : p.businessType());
        required.put("registration_number", p == null ? null : p.registrationNumber());
        required.put("tin", p == null ? null : p.tin());
        required.put("industry", p == null ? null : p.industry());
        required.put("description", p == null ? null : p.description());
        required.put("digital_address", p == null ? null : p.digitalAddress());
        required.put("city", p == null ? null : p.city());
        required.put("region", p == null ? null : p.region());
        Map<String, String> labels = Map.of("business_type", "the type of business", "registration_number",
                "the registration number", "tin", "the tax identification number (TIN)", "industry", "the industry",
                "description", "what the business sells", "digital_address", "the GhanaPost GPS address",
                "city", "the city", "region", "the region");
        required.forEach((k, v) -> { if (v == null || v.isBlank()) out.add(new Missing("profile." + k, "Add " + labels.get(k))); });
        if (p == null || p.expectedMonthlyVolumePesewas() == null) out.add(new Missing("profile.expected_volume", "Add expected monthly sales"));
        if (p == null || p.averageTicketPesewas() == null) out.add(new Missing("profile.average_ticket", "Add the average sale amount"));
        if (p != null && Boolean.TRUE.equals(p.sellsOnline()) && (p.website() == null || p.website().isBlank())) out.add(new Missing("profile.website", "Add the website you sell on"));

        String type = p == null ? null : p.businessType();
        List<Person> people = parts.people;
        int minOwnerBps = "LIMITED_COMPANY".equals(type) ? threshold(type) : 1;
        long owners = people.stream().filter(x -> x.ownershipBps() >= minOwnerBps).count();
        long directors = people.stream().filter(Person::director).count();
        int totalBps = people.stream().mapToInt(Person::ownershipBps).sum();
        if (type != null) {
            switch (type) {
                case "SOLE_PROPRIETORSHIP" -> {
                    if (people.size() != 1 || totalBps != 10_000) out.add(new Missing("people.proprietor", "Add the owner as the one person with 100% ownership"));
                }
                case "PARTNERSHIP" -> {
                    if (owners < 2) out.add(new Missing("people.partners", "Add every partner and their share"));
                }
                default -> {
                    if (directors < 1) out.add(new Missing("people.director", "Add at least one director"));
                    if ("LIMITED_COMPANY".equals(type) && owners < 1 && people.stream().noneMatch(Person::significantControl))
                        out.add(new Missing("people.owners", "Add beneficial owners (5% or more) or people with significant control"));
                }
            }
        }
        for (Person x : people) {
            if (parts.docs.stream().noneMatch(d -> "PERSON_ID".equals(d.documentType()) && x.id().equals(d.personId()) && !"REJECTED".equals(d.status()))) {
                out.add(new Missing("documents.person_id." + x.id(), "Upload an ID for " + x.fullName()));
            }
        }
        if (type != null) {
            List<String> docs = switch (type) {
                case "SOLE_PROPRIETORSHIP" -> List.of("BUSINESS_REGISTRATION_CERTIFICATE");
                case "PARTNERSHIP" -> List.of("BUSINESS_REGISTRATION_CERTIFICATE", "PARTNERSHIP_AGREEMENT");
                default -> List.of("CERTIFICATE_OF_INCORPORATION", "COMPANY_EXTRACT");
            };
            Map<String, String> docLabels = Map.of("BUSINESS_REGISTRATION_CERTIFICATE", "the business registration certificate",
                    "PARTNERSHIP_AGREEMENT", "the partnership agreement", "CERTIFICATE_OF_INCORPORATION",
                    "the certificate of incorporation", "COMPANY_EXTRACT", "the company extract from the Registrar of Companies");
            for (String d : docs) {
                if (parts.docs.stream().noneMatch(x -> d.equals(x.documentType()) && !"REJECTED".equals(x.status()))) {
                    out.add(new Missing("documents." + d.toLowerCase(Locale.ROOT), "Upload " + docLabels.get(d)));
                }
            }
        }
        if (parts.docs.stream().anyMatch(d -> "REJECTED".equals(d.status()))) {
            out.add(new Missing("documents.rejected", "Replace the documents that were not accepted"));
        }
        return out;
    }

    private final class KybFileParts {
        final Profile profile;
        final List<Person> people;
        final List<Document> docs;

        KybFileParts(UUID merchantId) {
            this.profile = db.sql("""
                    SELECT business_type, registration_number, tin, incorporation_date, industry, description, website,
                           digital_address, street_address, city, region, expected_monthly_volume_pesewas,
                           average_ticket_pesewas, sells_online FROM merchant_kyb_profile WHERE merchant_id = ?""")
                    .param(merchantId)
                    .query((rs, n) -> new Profile(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getObject(4, LocalDate.class), rs.getString(5), rs.getString(6), rs.getString(7),
                            rs.getString(8), rs.getString(9), rs.getString(10), rs.getString(11), (Long) rs.getObject(12),
                            (Long) rs.getObject(13), rs.getBoolean(14)))
                    .optional().orElse(null);
            this.people = people(merchantId);
            this.docs = documents(merchantId);
        }
    }

    static String sniff(byte[] b) {
        if (b.length >= 5 && b[0] == '%' && b[1] == 'P' && b[2] == 'D' && b[3] == 'F' && b[4] == '-') return "application/pdf";
        if (b.length >= 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return "image/jpeg";
        if (b.length >= 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G'
                && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A) return "image/png";
        return null;
    }

    static boolean extensionMatchesContentType(String fileName, String contentType) {
        if (fileName == null || contentType == null) return false;
        String lower = fileName.strip().toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot <= 0 || dot == lower.length() - 1) return false;
        String ext = lower.substring(dot);
        return switch (contentType) {
            case "application/pdf" -> ".pdf".equals(ext);
            case "image/jpeg" -> ".jpg".equals(ext) || ".jpeg".equals(ext);
            case "image/png" -> ".png".equals(ext);
            default -> false;
        };
    }

    private static String context(UUID documentId) {
        return "merchant_kyb_document:" + documentId;
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String clean(String v, int max) {
        if (v == null) return null;
        String s = v.strip();
        if (s.isEmpty()) return null;
        if (s.length() > max) throw ApiException.badRequest("field_too_long", "A field is longer than " + max + " characters");
        return s;
    }

    private static String upper(String v) {
        return v == null ? null : v.strip().toUpperCase(Locale.ROOT);
    }
}
