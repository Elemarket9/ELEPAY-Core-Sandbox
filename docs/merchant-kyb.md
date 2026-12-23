# Merchant sign-up and know-your-business (KYB)

## For the business
1. **Create the business.** A signed-in person with no business sees the sign-up page: registered name, trading
   name, what they'll use ELEPAY for, phone and email. They become the owner, and the business is `pending_review`.
2. **Verify it** in five steps, inside the merchant workspace:
   - **Business:** type of business, Registrar of Companies number, GRA TIN (or the Ghana Card PIN for a sole
     proprietor), registration date, industry, and what it sells.
   - **Location and sales:** GhanaPost GPS address, region, city, expected monthly sales, typical sale, and the
     website if it sells online.
   - **People:** a registered business name has one proprietor (100%); list all partners for a partnership. For companies, collect all directors, natural persons with direct or indirect ownership of at least 5%, people with significant control regardless of shares, and Ghanaian politically exposed persons (PEPs) with any interest. The 5% threshold is a conservative ELEPAY intake policy because listing status is not captured. Each person requires identity details and supporting ID. Every person is sanctions- and PEP-screened, and a hit holds activation.
   - **Documents** (PDF, JPEG or PNG up to 5 MB):
     - sole proprietorship: business registration certificate;
     - partnership: certificate and partnership agreement;
     - companies: certificate of incorporation and company extract;
     - plus an ID for every person.
   - **Review:** a checklist of anything still missing. The owner confirms that every owner is listed and the
     information is true, accepts the merchant terms (version `2026-12`), and submits.
3. The file locks once submitted. If staff send it back, it reopens with their note.

## Ownership policy and review

- [Companies Regulations, 2023 (L.I. 2473), reg. 44](https://www.orc.gov.gh/legislation/COMPANIES-REGULATIONS-2023.pdf): unlisted and high-risk companies and foreign PEPs have a 5% threshold; Ghanaian PEPs with any interest are covered; otherwise 20% applies. The [ORC FAQ](https://orc.gov.gh/faq.php) still states a general 10% threshold; do not use it to override the newer regulation. The [ORC business-name registration guidance](https://orc.gov.gh/service-business-registration.php) describes one proprietor. Companies' beneficial ownership reporting is distinct from sole proprietorship and partnership intake.
- This is risk-based intake, not a legal opinion or verification of the actual ownership register. Review direct/indirect interests, control, PEP classification, supporting registry evidence and completeness. Re-review files submitted under the older policy before approving them; approved accounts need risk-based remediation. Ask Ghana counsel/compliance to confirm appropriate thresholds and data minimisation before launch.

## For staff (Ops → Merchants → KYB file)
- Read the file, open each document (ONBOARD duty; every opening is audited), and accept or reject it with a note.
  Nobody can review a document they uploaded.
- Send the file back with a note, or approve or reject the merchant as before.
- **Approving a merchant for the first time needs a submitted file with every document accepted.** This is set by
  `elepay.merchant.kyb.required-for-approval`: on in production, off in the test profile so other tests can
  approve merchants directly.

## Data protection
- Typed personal ID numbers are never stored in plaintext: a keyed hash and the last three characters are retained. A Ghana Card PIN entered as a sole proprietor's TIN is also masked and keyed-hashed. The exact saved mask can round-trip through wizard steps; a changed TIN must be re-entered.
- Existing plaintext Ghana Card TINs are redacted by V151. Their original value cannot be re-hashed in SQL; a new hash is recorded on explicit re-entry. Historical backups and logs must be handled under the data-retention policy.
- Documents are encrypted at rest with their own key purpose (`kyb-document`) and integrity-checked by SHA-256
  when opened. File types are checked from the file's bytes, not its name.
- Only document uploads may send bodies above 2 MB, and never more than 7.2 MB.
- Documents live in Postgres for now. Move them to object storage once volumes grow.
