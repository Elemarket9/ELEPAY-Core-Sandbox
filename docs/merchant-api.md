# ELEPAY merchant and checkout API

Amounts are integer pesewas (GHS). Merchant routes accept an ELEPAY user token or a merchant API key in `X-Elepay-Api-Key`. A caller with no role at a merchant receives 404 for that merchant.

## Roles

| Role | View | Finance view | Collect | Refund | Withdraw | Manage |
| --- | --- | --- | --- | --- | --- | --- |
| owner, admin | yes | yes | yes | yes | yes | yes |
| finance | yes | yes | yes | yes | yes | no |
| cashier (one branch) | own branch | no | own branch | no | no | no |
| API key | yes | yes | yes | yes | no | no |
| operations | read only | read only | no | no | no | no |

## Onboarding

| Endpoint | Purpose |
| --- | --- |
| POST /v1/merchants | Apply as `merchant`, `delivery` or `marketplace`. The applicant becomes owner. Status starts as `pending_review`. |
| GET /v1/ops/merchants, POST /v1/ops/merchants/{id}/review | Operations approve, reject or suspend, and set the agreed fee (`feeBps`, `feeFixed`) and `settlementDelayHours`. |
| POST/GET /v1/merchants/{id}/branches | Branches. |
| PUT/DELETE/GET /v1/merchants/{id}/members/{subject} | Assign `owner`, `admin`, `finance` or `cashier` (cashiers need `branchId`). |
| POST/DELETE/GET /v1/merchants/{id}/settlement-destinations | mobile money or bank destinations. Changes are audited. |
| POST /v1/merchants/{id}/sellers, POST /v1/merchants/{seller}/marketplaces/{id}/accept | A marketplace invites a seller or delivery partner by merchant code; the seller accepts. |
| POST/GET/DELETE /v1/merchants/{id}/api-keys, POST /v1/merchants/{id}/webhooks | Developer access. Webhooks are signed `Elepay-Signature: t=…,v1=hex(HMAC-SHA256(secret, t + "." + body))` and carry `Elepay-Event-Id`. Delivery is at least once; deduplicate by event id. |
| GET /v1/merchants/{id}/balances | Pending, available and reserved balances. |

## Checkout

| Endpoint | Purpose |
| --- | --- |
| POST /v1/merchants/{id}/checkouts | `Idempotency-Key` required. Send `amount` for a single-merchant sale, or `allocations` (`merchantId`, `kind` = `sale`/`delivery`, `amount`, `description`, optional `category`). Allocations to other merchants require an active marketplace relationship. Each allocation's ELEPAY fee comes from that merchant's agreement; on a marketplace checkout each seller `sale` line also carries the marketplace's commission and processing fee from its commission grid (`fees_exceed_amount` if they exceed the price). |
| PUT/GET /v1/merchants/{id}/fee-schedule | Marketplace commission grid: `rules` of `category`, `commissionBps` (0–5000), `commissionMin`, `processingFee` (pesewas), with `*` as the default rule, and `deliveryConfirmDays` (1–60, default 14). Replaces the grid for checkouts created afterwards. Owner or admin only. |
| POST /v1/merchants/{id}/checkouts/{reference}/deliveries | The marketplace confirms delivery of `lines` (all held lines when omitted). Seller and delivery lines of a marketplace checkout settle only after delivery, so commission is earned only on delivered items. A passed delivery deadline is not proof of delivery: unconfirmed lines stay held until the marketplace confirms them or they are refunded. |
| GET /v1/public/checkouts/{reference} | Low-data view: merchant names, lines, subtotal and fee/total for each method. |
| POST /v1/checkouts/{reference}/pay/wallet | Signed-in customer pays from the wallet (`Idempotency-Key`). |
| POST /v1/public/checkouts/{reference}/pay | Guest pays by `momo` (phone, network) or `card` (`Idempotency-Key`). Repeating the request after a dropped connection returns the attempt already in flight; only one charge can be pending per checkout. |
| GET /v1/public/checkouts/{reference}/status | Resume and status under the same reference. |
| GET /v1/public/fees/quote?amount=&method= | Fee and total for any amount, e.g. 500 or 1000 pesewas. |
| POST/GET /v1/merchants/{id}/payment-links, GET /v1/merchants/{id}/qr | Payment links and QR payloads (link or merchant code). |
| POST /v1/public/links/{slug}/checkouts, POST /v1/public/merchant-codes/{code}/checkouts | Start a checkout from a link or merchant code. |
| POST /v1/merchants/{id}/checkouts/{reference}/allocations/{line}/refunds | Partial or full refund of one allocation (`Idempotency-Key`). The allocation's merchant or the collecting marketplace may refund. ELEPAY's fee and the marketplace's commission are returned proportionally (`feeReturned`, `platformFeeReturned`). The final refund returns the remainder. |
| GET /v1/merchants/{id}/checkouts, /checkouts/{reference}, /transactions, /refunds, /settlements, /disputes | Reports. A seller sees only its own allocations of a marketplace checkout. |
| POST /v1/ops/disputes, POST /v1/ops/disputes/{id}/resolve | Hold a disputed amount in the merchant's reserved balance; release it (`merchant_won`) or return it to the customer (`customer_won`). The hold takes the seller's net, the marketplace's commission and ELEPAY's fee in proportion, and the resolution returns exactly those parts. A customer win on mobile money or card is refunded through the original rail automatically. |
| POST /v1/ops/settlements/run | Move due pending proceeds to available, one batch per merchant (`ignoreDelay` for an operator run; it never releases a line still awaiting delivery). Runs every minute by default. |

## Money flow

Payment debits the customer's wallet, or the rail clearing account, once for the total. It credits each allocation's net to the merchant's pending balance, the marketplace's commission and processing fee to the marketplace's pending balance, and ELEPAY's merchant fee to deferred revenue, in one journal transaction; the customer fee goes to revenue. Under BoG Notice BG/GOV/SEC/2026/43, fees move only at settlement: when a line settles, ELEPAY's deferred fee is recognised as revenue. A refund debits the merchant and the marketplace (pending first, then available) and deferred revenue (then revenue) for the returned fees. It credits the customer's wallet, or refunds-in-flight when the payment came through a rail. Settlement moves pending to available. Every movement is a balanced journal transaction linked to the checkout.

## Platform API

| Endpoint | Purpose |
| --- | --- |
| POST /v1/merchants/{id}/api-keys | `label`, `scopes` from `view`, `collect`, `refund`, `withdraw`, `payouts` (default `view`, `collect`, `refund`). The secret is shown once. |
| PUT/DELETE /v1/merchants/{id}/delegations/{platformMerchantId} | A merchant grants or revokes a platform's credentials specific permissions (for example `withdraw`) to act for it. Without a delegation, a platform key receives 404 for that merchant. |
| POST /v1/merchants/{id}/checkouts with `orderReference` | Creates a payment order bound to the platform's order reference (unique per collector). |
| GET /v1/merchants/{id}/orders/{orderReference} | Order status by the platform's reference. |
| POST /v1/merchants/{id}/checkouts/{reference}/cancel | Cancel an unpaid order. An order with a payment in flight must finish or fail first. |
| GET /v1/merchants/{id}/events?after={sequence} | Event recovery: every event concerning the merchant, in order, with stable `eventId`. Use it to fetch webhooks you missed. |
| POST /v1/merchants/{id}/withdrawals | Requires the `withdraw` scope (or an owner, admin or finance user). The destination must be a registered, verified destination of the same merchant. The amount is reserved atomically and the response carries the withdrawal reference and initial status. ELEPAY charges no withdrawal fee. |
| GET /v1/merchants/{id}/withdrawals, GET /v1/merchants/{id}/withdrawals/{reference} | History and status. Signed webhooks report `payout.succeeded`, `payout.failed` and `payout.returned`. |
| POST /v1/merchants/{id}/payout-batches | Requires the `payouts` scope. Paying other parties is separate from withdrawals. |

Settlement destinations are verified through the network's name enquiry when one is connected. Otherwise operations verify them from documents (`POST /v1/ops/merchants/{id}/settlement-destinations/{d}/verify`). A destination the network reports as not found is rejected.

Recurring or off-session payments need a customer mandate that the payment method supports. Mandates are not implemented yet; every payment needs explicit customer approval.

### Dine-in orders and POS inventory

For `POST /v1/pos/orders`, send `tableId` with `orderType: "DINE_IN"` and the order's
existing `Idempotency-Key`. The order and table assignment commit together.
The table must be available and belong to the merchant and branch. An unassigned
table is eligible for an unscoped merchant operator; branch-scoped staff need a
table assigned to their branch. If the table is already occupied, open its active
order or choose another table. Clients no longer need to call the seat endpoint
after creation. Update older POS clients before enabling this backend change.

A paid POS sale with tracked items or configured recipe ingredients uses the one active warehouse for that
branch (or the merchant-wide warehouse for a branchless order). If there is
no active warehouse or more than one eligible for the location, ELEPAY does
not guess or debit another branch. It keeps the payment and opens a
`pos_inventory_location` operations item with the order and quantities to
reconcile. Fix the setup and reconcile the original sale; do not retry the
payment to adjust stock.

## Single-store checkout handoff

Create the checkout on your store server at `POST /v1/merchants/{id}/checkouts`. For a single business use `amount` in pesewas and your own stable `orderReference`, without an allocation list. Persist the idempotency key before the first request and reuse it for retries of the same order payload. Production mutations use HMAC v2 request signing; the Developer dashboard's **Store API examples** show the headers and exact UTF-8 body handling. The API key and signing secret belong only on the store server.

Save the checkout reference and send the shopper to the returned `payUrl`. Core's generic create API does not take a store return or cancel URL. Keep the store's own order-status page accessible and verify the order server-side at `GET /v1/merchants/{id}/orders/{orderReference}`. A browser redirect or receipt screen never authorizes fulfillment.

Register an HTTPS receiver in **Developer → Webhooks** for `checkout.paid`. Verify the signature against the original body and deduplicate by event ID. Check the original checkout reference, paid status, and the order's original subtotal before fulfilling once. The customer's total can include a fee, so don't equate it with the order subtotal. Use the authenticated order lookup and event recovery if delivery is delayed.

### Payout destination and mobile money checkout name previews

Before saving a merchant mobile money or bank destination, an authenticated merchant manager can call
`POST /v1/merchants/{id}/settlement-destinations/account-name-preview` with
`type` (`momo` or `bank`), `network` (mobile money network or bank code), and `accountNumber`.
Send bank account numbers as strings to preserve leading zeros. Only an active merchant can preview a provider-returned name, and only when the complete name matches the merchant's recorded legal name or its founding owner's own name (ignoring case and whitespace), since a business name often differs from its owner's. The founding owner is the person whose account applied for the merchant; their name counts only while they remain an owner, and owners added later never count. Marketplace-managed sellers match the legal name only. The same rule decides whether a saved destination is automatically name-verified. The founding owner's name is the name they signed up with or, once they have passed a live Ghana Card check, the
full name on the national registry (both count). Operations can require the Ghana Card check for owner names with the
console setting **Owner name needs a Ghana Card check** (`merchant.payout.owner_name_requires_id_check`, off by default).

#### Owner identity check (Ghana Card)

A signed-in person checks their own identity with `POST /v1/identity/ghana-card` (`idNumber`, `fullName`,
`dateOfBirth`) and reads the result with `GET /v1/identity`. The response is a status (`verified`, `name_mismatch`,
`mismatched`, `unavailable`, `failed`, `simulated` or `not_started`), the registry name masked, and the card's last three
digits. The card number is never stored or returned, only a keyed hash. A check counts only if every word of the
account's sign-up name appears in the registry name, and the first verified card is the account's: a different card
afterwards is refused (`409 identity_already_verified`) and must be changed through support. Simulated checks never
count. Checks are limited to 5 per hour per person. Until the national ID registry client is connected, checks return
`unavailable`. The name is masked. This preview does not
register, verify, or activate a payout destination. Saving still requires independent verification,
out-of-band confirmation and the cooling-off period. When name matching is required, only an exact
full-name match qualifies for automatic provider verification; similar names require existing manual review.

For an open mobile money checkout, a signed-in payer can call
`POST /v1/checkouts/{reference}/momo-name-preview` with `network` and `phone`.
The number must already be verified on their signed-in account. Guest checkout
can still pay as before, without a name preview. The response is a display-only
status (`verified`, `unconfirmed`, `unavailable`, or `disabled`) and a masked
`registeredName` only for a successful lookup. It does not start a payment.
Previews depend on a registered `NameVerification` provider for the relevant rail. They do not reveal names in guest checkout.
Bank-transfer checkout gives the payer an account to credit; it does not take the payer's bank account number.

#### Connect a lookup service at deployment

A rail with no connection installed does not show a lookup error. To install the optional HTTP connector, set
`ELEPAY_NAME_ENQUIRY_MOMO_URL` and `ELEPAY_NAME_ENQUIRY_MOMO_TOKEN` (or the `_BANK_` pair) via deployment secrets;
there is no environment on/off flag. Whether lookups are used is an operations decision in the console, under
**Account name lookup** (maker-checker): **Mobile money name lookup** and **Bank account name lookup** (on by default
once a connection is installed) and **Paused networks** (codes whose lookups are paused while they misbehave). When a
rail is off or a network is paused, every lookup (checkout, payout destinations, payouts and wallet transfers) behaves
as if no service were connected. Lookups through an approved ISO bank route follow that route's approval instead. Only configure a trusted fixed HTTPS endpoint on Core's existing partner-egress allowlist
(`ELEPAY_PARTNER_EGRESS_HOSTS`); redirects are not followed. Use network-level egress restrictions too. Optional `ELEPAY_NAME_ENQUIRY_TIMEOUT_MS` sets the connect/read timeout and the total caller deadline. Each HTTP rail has a bounded in-flight budget; timeouts do not open a new slot until the original request exits.
A mobile-money and a bank service can be configured independently. Optionally set each connector's
same-prefix `_NETWORKS` to comma-separated network/bank codes; leaving it blank makes that connector rail-wide.
For direct integrations, register a separate custom `NameVerification` bean per operator or bank
with the exact codes returned by its `networks()` method. Configure codes from deployment secrets/configuration,
not vendor-specific constants in Core. Multiple disjoint routes on one rail are supported; duplicate routes or a
rail-wide connector overlapping scoped adapters are rejected at startup. A bank adapter can cover the bank's
authorized account-enquiry service; Core does not presume any specific bank or switch API contract.

The configured service must implement this adapter contract. If a provider's native API differs,
translate the request and response in a provider-specific bridge instead of pasting in its URL.
The connector authenticates using a bearer token and makes a JSON POST. Example bank request:

```json
{"rail":"bank","network":"example-bank-code","account":"00123456"}
```

For a verified match, return HTTP 200 and the same normalized account fields plus the authoritative name:

```json
{"status":"verified","rail":"bank","network":"example-bank-code","account":"00123456","registeredName":"Example Business"}
```

For an authoritative absence, return HTTP 200 with the same account fields, `status: "not_found"`
and no name. For an outage or unsupported lookup, return an unavailable result or a non-200 response.
An unavailable lookup never supplies a substitute name. Lookups use the existing per-IP recipient budget and a shared per-user preview budget. Only a successful merchant name verification may retain a provider name on the saved destination. Name preview is not a payment authorization,
payout release or proof of ownership. Enable credentials only when the provider has authorized the
intended verification use cases.
