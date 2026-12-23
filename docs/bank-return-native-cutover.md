# Bank protocol cutover, recalls and settled payout returns

These changes extend Core's existing ISO 20022-shaped domain records, payout reservation/journal
and approved payment routes. They do not introduce a second ledger or touch IPN. No partner
profile, assigned identifiers, credentials, production endpoint or action-code claims are shipped.

## Route policy and migration

V139 stores the approved protocol + profile fingerprint on each route and history entry, and
on each rail intent. Existing V138 ISO 8583 correlations are backfilled. New bank-specific
routes require a distinct maker and checker, and the approval handler revalidates the installed
fingerprints. Route selection matches both the rail and exact approved fingerprint. An explicit
disabled bank route blocks fallback. Existing transactions keep their original rail and
contract, including after a different protocol is approved for new transfers. Do not delete,
rename, repoint or change the configuration of an old adapter while it owns unresolved or
returnable transfers. Stand up a separate immutable rail ID for the new protocol.

Approve a new route through the existing operations payment-route API (channel `bank`, network
the Core institution code; choose the configured new rail ID). The old generic bank route remains
a fallback only where no specific policy exists. Old generic routes pointing to an ISO edge
without an approved fingerprint must be replaced by an approved institution route. New name
enquiries use the selected approved ISO rail, with another approved ISO rail tried only for
availability failures; route policy is independent of mobile-money verification. Public withdrawal and
checkout contracts do not gain ISO fields.

## Financial state machines

* A technical reversal review is permitted only on an unresolved ISO 8583 credit with a
  durable original correlation (V140). POST `/v1/ops/rails/{reference}/technical-reversal-review`
  (finance authorization). This queues **review** only. It does not send 1420/1421, release
  reserved funds, infer non-credit from timeout, or auto-refund. A production SAF worker needs a
  bank-certified reversal, repeat, original-data (DE56), status and conflict-resolution contract;
  ambiguous outcomes must remain held.
* POST `/v1/ops/rails/{reference}/bank-recall` with reason/narrative creates a REQUESTED case
  for a settled payout. A different finance-authorized actor POSTs
  `/v1/ops/rails/{reference}/bank-recall/{caseId}/approve` to send a native camt.056.
  SENT is committed before the send; signed, exact camt.029 evidence can transition to ACCEPTED
  or REJECTED. Recall acceptance is **not** a balance change. A timeout or asynchronous acceptance
  stays SENT for review; this slice has no asynchronous camt.029 receiver nor automated repeat.
  An old ISO 8583 case is recorded for offline resolution; wire recall requires a certified contract.
* POST `/v1/rails/{rail}/callbacks/bank-return` is a dedicated authenticated return evidence path.
  The native adapter expects a JSON object containing `paymentReturn` (signed pacs.004 XML)
  and `statusReport` (separate signed pacs.002 ACSC XML for the exact return ID, amount, currency,
  and institution). Both documents are checked against pinned partner key, schema and header.
  Original payout reference, network reference, institution, route contract, direction and currency
  must match the settled payout. A return ID is scoped to its rail and immutable economic fields.
  A duplicate exact return is a no-op; conflicts fail. V140's PostgreSQL receipt trigger locks the
  original and atomically enforces the cumulative ceiling. Only the returned portion credits the
  existing payout owner's available balance through a balanced journal; full return transitions
  both records to returned. Generic RETURNED events are not authoritative on strict bank rails.
  Receipt, journal, payout counter and outbox must all commit or all roll back.
* Outbound money-moving returns, inbound-settlement returns and live legacy reversal SAF are
  deliberately not enabled by this slice. They require the applicable funding/direction approval,
  partner ICD and reconciliation workflow; do not use recall to emulate an outbound refund.

## Native ISO 20022 transport

Install only after partner contract, risk approval, UAT and license permissions. A slot (`primary`,
optional `secondary`) is installed when its `profile` and secrets are deployed; there is no environment on/off
flag. Route approval is the go-live decision, and operations can pause a slot from the console
(`rails.bank_link.iso20022.<slot>.paused`, maker-checker): no new credit or name enquiry is sent, while status,
returns and recalls continue. `GET /v1/ops/bank-links` lists installed links. Each slot requires:
* `profile`: local reviewed JSON: railId, institution (Core routing code), localMember,
  partnerMember, wrapperNamespace, wrapperName, header, messages, endpoints,
  definitiveNameRejections, definitiveCreditRejections, recallAccepted, recallRejected.
  Each XML spec defines version, namespace, xsdFile, optional templateFile and a map of canonical
  semantic field to unique direct-child path (e.g. amount to an amount element and currency to
  its `/@Ccy` attribute). Header maps sender, recipient, messageId, messageType, createdAt.
  Required operations and semantic mappings are enforced by NativeBankProfile. Outbound documents
  require templates; inbound documents require XSDs. XSDs must be self-contained reviewed local
  schemas; remote imports and arbitrary XPath are denied. The bank profile must agree on the
  actual envelope, BAH, signature placement and canonicalization, field mappings and statuses.
  Test-only schemas are not official bank schemas.
* `tls-keystore`, `tls-keystore-password`, `tls-truststore`, `tls-truststore-password`,
  `tls-pins`: base64 SHA-256 SPKI pins. TLS 1.3, client certificate, normal hostname validation,
  pinned trust, existing approved partner egress rules, no redirects or automatic HTTP retry.
* `signing-alias`, `signing-key-password`, `signing-keystore` (protected PKCS12), or
  `signing-provider` (configured PKCS11 provider/HSM); `partner-signing-certificate` (pinned
  X.509 signing certificate); `correlation-key` (base64 >=32 random bytes, stable).
  Store all secrets outside the repository. XML signature uses a whole-envelope enveloped
  reference, SHA-256, RSA or ECDSA signature and exclusive canonicalization, not untrusted KeyInfo.
  Partner signing certificate expiry is checked for each response.
* `endpoints` are explicit approved HTTPS URLs for acmt023, pacs008, pacs028, camt056. Bank
  member IDs, paths, schema versions and terminal codes are provided by the bank, not by Core.

V141 persists the canonical reference, approved contract, keyed destination fingerprint,
amount/currency and terminal outcome before a credit can leave. No automatic resend; ambiguous
recovery is pinned and queries the original reference after quarantine. Signed status must
match the original IDs, institution, account, amount and currency. Only ACSC and explicitly
allowlisted definitive RJCT reasons are terminal. A local preflight no-send rejection is persisted.
No live bank, operator, VPN or HSM was used by local tests; integration and production certification
remain separate. Native transport currently supports two configured links; scale by extending
configuration and capacity after measurement.
