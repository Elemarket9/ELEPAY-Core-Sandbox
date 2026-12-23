# Settlement-bank ISO 8583 edge (disabled by default)

ELEPAY Core's ledger, checkout, beneficiary verification and payout reservations remain unchanged.
RAIL = approved `PaymentRoutes` selection. The ISO 20022 semantic boundary contains typed
acmt.023/024 and pacs.008/002/028 records; the existing ISO XML factory is separate.
Those records are not a claim of full ISO 20022 XSD conformance. No ISO 8583 data elements
are added to merchant API contracts or ledger accounts. There is no second payment engine.

## Enablement and bank ICD

Only configure after the license/contract, settlement bank connectivity, risk approval, and
bank UAT. No particular bank, GhIPSS endpoint, assigned channel or action code is assumed.
The current packager is an ASCII data profile with binary or ASCII-hex bitmap and binary-2
or ASCII-4 length prefix. It supports an ASCII three-character tag + three-digit length private
field format. BCD, EBCDIC, arbitrary binary fields, other TLV schemes, tertiary bitmaps and
SOAP/REST transport are not implemented. If the ICD requires them, extend and certify the codec.
The fixed DE semantics (4,7,11,12,24,33,37,39,48,49,103) and padded decimal amount must also be
confirmed. This implementation rejects unsupported wire formats instead of guessing.

A link is installed when its profile and secrets are deployed: set all of the following per `primary` and,
optionally, `secondary`. There is no environment on/off flag. Approving a bank route
(`/v1/ops/payment-routes`, maker-checker) is the go-live decision. Each link can be paused from the ops console
(**Bank links → Pause ISO 8583 primary/secondary link**, `rails.bank_link.iso8583.<slot>.paused`, maker-checker):
a paused link sends no new credit or name enquiry (payouts stay queued and are sent on resume, never on another
route), while status queries continue so in-flight transfers still reconcile. `GET /v1/ops/bank-links` shows each
installed link, its pause, whether a session is open, and how many credits still await a final bank answer:

* `elepay.iso8583.<slot>.profile`: deployment-controlled JSON file, containing
  `railId` (unique immutable route identifier), `institutions` (Core bank code -> wire code),
  `currency`, `numericCurrency`, `fields` (DE -> length, lengthDigits, numeric),
  `hexBitmap`, `framing` (BINARY_2 or ASCII_4), `maxFrame`,
  `enquiry`, `credit`, `status`, `signOn`, `echo`
  (each: requestMti, responseMti, function, constants DE -> string, approved and rejected action codes),
  `nameTag`, `narrationTag`, and `requestTags`. The synthetic test-only BankFixture demonstrates
  structure; none of its values is a bank contract. Network operations must not require an RRN.
  The credit and status responses must echo the destination institution, account, currency,
  amount and exact request STAN, RRN, MTI and function. Do not enable a profile whose bank omits these.
* `host`, `port`, `keystore`, `keystore-password`, `truststore`, `truststore-password`,
  `pins` (comma-separated base64 SHA-256 SPKI digests), `correlation-key` (base64 >=32 random bytes).
  Store credentials securely outside source control. Use existing scoped partner egress host
  allowlist and approved private CIDRs for VPN endpoints; do not turn off general SSRF protections.
* `max-in-flight` (default 16, bounded 1–1000). Financial work is additionally limited to two
  concurrent operations per route to protect the database connection pool. A credit waits up to
  two seconds for a slot; if the link is still full, nothing is sent or recorded and Core puts the
  payout back in its queue to resend with the same reference (it is not failed). Measure and tune
  this before scale; the current implementation is not a throughput certification.

Production sockets require TLS 1.3, client certificate and pinned server identity over a network
path provisioned by the settlement bank. No VPN is created by the application. Every connection
signs on before business traffic. A heartbeat runs every 30 seconds on an active link; the link
is discarded on a failed echo or timed-out business exchange and signs on again before the next
request. Use an approved bank payout route pointing at the configured rail ID. The bank name verifier follows the approved institution-specific route. An explicit disabled
route blocks selection; the verified name must come from the approved ISO rail.

## Failure, correlation and reconciliation

* V138 persists the original Core reference, route, STAN, RRN, GHS amount, and keyed HMACs of
  the route contract, request and destination before the first credit send. No additional raw customer account/name
  is stored. Trace allocation is monotonic in PostgreSQL; the six-digit STAN wraps, while a
  12-character base36 RRN never repeats within the database's lifetime. This RRN convention
  must be accepted by the bank; DE37 may not be the bank's actual GIP SessionId. Do not truncate
  a partner Session ID. A profile requiring another mapping needs an explicit correlation extension.
* A local format or destination rejection creates a durable no-send tombstone before returning a
  rejection; a conflicting claim remains UNKNOWN. A request the correlation table cannot hold (bad
  reference, non-GHS currency, non-positive amount) is rejected before transmission without a row,
  unless a credit already exists under that reference, in which case it reconciles. No path returns
  UNKNOWN without a row, because no status query could ever settle it. A full link is not a rejection. The strict edge only sends after the
  Core transaction has committed.
* Same-reference credits never go to the wire twice, including concurrent calls and retries after
  an application crash. Query/replay routes stay pinned to the original rail ID. A changed endpoint, key or profile cannot read the original correlation as authoritative. Do not repoint
  an existing ID, change its key/profile or delete correlations while unresolved or replayable
  payments remain. Keep the trace sequence/correlations across database recovery and failover.
* Timeouts, disconnects, unknown response codes and mismatched replies become UNKNOWN/PENDING.
  Core's existing scheduled status worker reconciles using pacs.028 and the original RRN,
  with a 90-second quarantine before the first edge status request is allowed.
  Only bank-certified terminal rejection codes (not timeout, generic not-found or retryable
  codes) may be included in `status.rejected` or `credit.rejected`. Terminal outcomes require
  exact bound evidence; a late/unmatched frame is discarded and recovered through status query.
  Never auto-refund or resubmit a potentially delivered credit on another route.
* V139–V141 add per-institution protocol pinning, native ISO 20022 transport, recall review and
  authenticated settled payout returns. Live legacy reversal dispatch remains gated on the actual
  bank ICD. See [bank return and cutover controls](bank-return-native-cutover.md).

## Lab

`docker compose -f docker-compose-iso8583-test.yml up --build` starts a test-only, loopback-published
fictional binary-framed switch on 9583. Synthetic account 1234567890 verifies; 1234567891
records a credit but returns 911, 1234567892 records a credit and delays the reply 35 seconds.
Status query for a recorded credit returns the original amount/currency/account.
It uses no real institution or credentials. This raw TCP lab is deliberately not trusted by the
production mTLS connector. JUnit exercises the test-only connector and isolated loopback peer;
production mTLS and partner VPN require separate deployment/UAT checks. The fixture is not part
of the production image and its in-memory transaction history is not durable.
