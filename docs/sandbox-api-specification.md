# ELEPAY Core sandbox API: checkout, allocations and POS split bills

**Base URL:** `https://elepay.elevoratrading.com` · **API prefix:** `/v1` · **Amounts:** integer GHS pesewas (250 = GH₵2.50). This is a simulation environment, not ELEPAY IPN or live processing.

- [Public sandbox OpenAPI JSON](https://elepay.elevoratrading.com/v3/api-docs): an allowlist of supported developer flows, not the internal server schema.
- [Authenticated sandbox API Explorer](https://elepay.elevoratrading.com/developer?view=API%20Explorer)
- [Browser guide and test payment fixtures](sandbox-web-developers.md)
- [Merchant API reference](merchant-api.md) · [Wallet API](wallet-api.md)

## Credentials, retries and errors

- Use a demo merchant owner session for the browser API Explorer. Its response pane shows real sandbox API responses. For a backend integration use an authorized bearer token or a scoped sandbox merchant API key in `X-Elepay-Api-Key`; create one in Developer → API Keys → Test / Sandbox. Do not put keys or signing secrets in frontend code. A publishable key is not a finance or refund credential.
- Use JSON (`Content-Type: application/json`) for JSON writes. Send a unique `Idempotency-Key` on checkout creation, payment, refund and POS split tender. Persist it with your order; on a lost response retry with the **same body and key**. Use a new key for a genuinely different operation.
- Read response bodies as well as HTTP status. A typical error has `status`, `code` and `detail`. 400 means invalid input; 401 means authenticate; 403 means denied; 404 can mean the resource is not visible to the current merchant; 409 means conflict or an already-pending operation; 429 means pause before retrying. Never turn an ambiguous payment into a new charge before querying status.
- When request signing is required, use the active environment's signing configuration and the SDK samples in Developer → SDK Snippets. Signing secrets stay server-side; do not reuse a nonce or reserialize a body after signing it.

## Hosted checkout API

| Operation | HTTP route | Request and result |
| --- | --- | --- |
| Own demo merchant, without key | POST `/v1/public/merchant-codes/{code}/checkouts` | `{"amount":250}` → `reference`, `merchant`, `payUrl`. |
| Merchant checkout, with collect access | POST `/v1/merchants/{merchantId}/checkouts` | `amount` **or** `allocations`, optional `description`, `orderReference`, `expiresInMinutes` (1–10080, default 60), `branchId`, `payerPhone`. Returns `reference`, `status`, `subtotal`, `payUrl`, `expiresAt`, optional `orderReference`. |
| Fetch checkout | GET `/v1/public/checkouts/{reference}` | Read the amount, allocation lines and available methods. |
| Start a payment | POST `/v1/public/checkouts/{reference}/pay` | `{"method":"momo","phone":"0240000000","network":"mtn"}`, `{"method":"card"}`, or `{"method":"ghqr"}`. Follow `redirectUrl` when returned. The card simulator uses fixed approve/decline buttons; there is no PAN or CVV API. |
| Pay with wallet | POST `/v1/checkouts/{reference}/pay/wallet` | Signed-in test customer with sufficient balance; no JSON body. |
| Read payment state | GET `/v1/public/checkouts/{reference}/status` | `reference`, `status`, `method`, `subtotal`, `fee`, `total`, and when applicable `attemptId`, `railStatus`, `redirectUrl`, `message`. Treat only `status=paid` as paid. `status=open` with `railStatus=failed` means the attempt failed, not that the checkout was paid. |
| Read merchant allocation ledger view | GET `/v1/merchants/{merchantId}/transactions` | Rows by checkout reference and line: gross, fees, net, refunded, pending, settled, and status. Read as the entitled merchant. |
| Refund an allocation | POST `/v1/merchants/{merchantId}/checkouts/{reference}/allocations/{line}/refunds` | `{"amount":100,"reason":"Sandbox partial refund"}`; use the actual line number from merchant transaction readback. Requires refund permission. |
| Read aggregate balances | GET `/v1/merchants/{merchantId}/balances` | Separate `pending`, `available`, `reserved`. A paid checkout is not necessarily settled to available, and available is not payout confirmation. |

### Example: two allocation lines, one charge

In **Developer → API Explorer → Create Checkout Session**, copy your Demo Shop UUID from the displayed endpoint. Paste the following JSON with that UUID substituted in both places. Do not also include a top-level `amount`. The maximum is 50 allocation lines; each has a positive amount and `kind` of `sale` or `delivery`.

```json
{
  "description": "Sandbox allocation example",
  "allocations": [
    {"merchantId":"YOUR_DEMO_SHOP_UUID","kind":"sale","amount":375,"description":"Item A"},
    {"merchantId":"YOUR_DEMO_SHOP_UUID","kind":"sale","amount":625,"description":"Item B"}
  ]
}
```

Expected subtotal: `1000` (GH₵10). Open `payUrl` with a separately signed-in test buyer, pay once, then match the two lines and one checkout reference in the merchant's transaction list. Refund one line and check the other hasn't changed. To test **different merchants**, an approved marketplace collector needs active seller relationships; independently self-registered demo shops aren't an approved marketplace. Marketplace delivery confirmation may gate settlement. Do not assume a successful same-merchant split proves cross-merchant settlement.

## Restaurant: splitting what guests owe

POS split bills are **not** checkout allocations. They split one restaurant order into separate guest balances, by even shares, seats, or assigned items.

| Operation | HTTP route |
| --- | --- |
| Read sub-bills and balances | GET `/v1/pos/orders/{orderId}/splits` |
| Even split | POST `/v1/pos/orders/{orderId}/splits/even?count=2` |
| Split assigned seats | POST `/v1/pos/orders/{orderId}/splits/seats` |
| Split item groups | POST `/v1/pos/orders/{orderId}/splits/items` with `{"groups":[{"label":"Guest A","itemIds":["POS_ORDER_ITEM_UUID"]}]}`; include all allocated groups. |
| Pay a particular sub-bill | POST `/v1/pos/orders/{orderId}/splits/{splitKey}/pay` with a unique `Idempotency-Key`, the exact returned split key, and e.g. `{"tenderType":"CASH","amountPesewas":500}`. Cash on a registered till requires its active shift. |
| Read the parent order | GET `/v1/pos/orders/{orderId}` |
| Generate the completed receipt | POST `/v1/pos/orders/{orderId}/receipt` after the parent is paid. |

For browser testing: open a branch till and cashier shift; add products; expand **Split Bill**; build the plan; pay one sub-bill and verify that the parent remains partially paid. Pay the second and verify the paid parent, completed receipt, and the cash shift total. For uneven totals, the actual returned split values win over client arithmetic.

## Events and deeper checks

- For sandbox webhooks use a public HTTPS receiver you control. Verify `Elepay-Signature` against the raw request body and deduplicate `Elepay-Event-Id`. Use `GET /v1/merchants/{merchantId}/events?after={sequence}` for event recovery; a browser callback alone isn't the payment system of record.
- Test happy path, an explicit decline, a duplicate submit, page reload, a one-line refund, and a payment that is still processing. Save the checkout reference, allocation line or split key, status and elapsed time. Do not record secrets, real payment details or personally identifying test data.

## Public Chrome verification (13 December 2026)

- Hosted test card approved and returned a receipt for `4242`; `0002` returned a failure banner without a receipt. Simulated MoMo succeeded with `0240000000` and stayed unpaid with `0240000001`.
- One GH₵10 wallet checkout had two allocations for the same Demo Shop: GH₵3.75 and GH₵6.25. Reopening retained the paid receipt. A GH₵1.25 refund updated only the first line. Transaction rows were pending settlement at verification; cross-merchant delivery and payout were not tested in this run.
- POS even split rounded GH₵33.03 to GH₵16.52 + GH₵16.51. Item and seat splits both charged GH₵25.00 + GH₵8.00, showing GH₵8.00 still due after the first tender. Each completed with a receipt and GH₵0.00 drawer discrepancy.

## Cross-merchant verification in an isolated sandbox (13 December 2026)

This rerun used real Chrome, the Core frontend/backend and PostgreSQL, on an isolated sandbox instance of the same build. An operator approved a test marketplace, two sellers and a delivery partner; all three relationships were invited and accepted through the APIs. It was not a run on the public host.

- A single GH₵75 checkout allocated GH₵40, GH₵25 and GH₵10 to the two sellers and the delivery partner. Wallet, simulated card and simulated MoMo each produced a browser receipt and credited the correct separate pending balances. Reopening the wallet checkout preserved the same receipt. Each participant browser saw only its own line.
- Seller B refunded GH₵5 from its browser. The buyer wallet went from GH₵25 to GH₵30, seller A and delivery were unchanged, and the marketplace commission was adjusted from GH₵3.25 to GH₵3.00. Delivering line A first released only that line; the other proceeds stayed held until their own delivery confirmation.
- Final settled amounts were GH₵37.20 seller A, GH₵18.80 seller B, GH₵10.00 delivery, GH₵3.00 marketplace, and GH₵1.00 Core fees. Together with the GH₵5.00 refund these reconcile to GH₵75.00.
- Seller A requested a GH₵10.00 withdrawal in Chrome. Replaying that request returned the same payout; the simulated rail finished `succeeded` and released the reserve. Seller A's remaining available balance was GH₵27.20. This was not a bank or network payout.

## Cross-merchant Chrome verification on the public Core sandbox (13 December 2026)

A sandbox marketplace, two independent seller accounts, a delivery account and a separate buyer were used. The seller and delivery relationships were invited and accepted through the APIs. The configured fees and settlement delay applied only to the four test merchants.

- Wallet, test card and simulated MoMo each paid a GH₵75 checkout split across both sellers and delivery. Each produced one receipt and the expected pending balances. The wallet receipt persisted after reload. The three participant browser sessions each showed only their own allocation.
- Seller B refunded GH₵5 in its merchant dashboard. The buyer wallet rose from GH₵25 to GH₵30; Seller A and delivery balances were unchanged. Confirming line A released only that line; the other proceeds remained held until their own delivery confirmation. Each participant could see its own settlement entry.
- The wallet checkout reconciled: GH₵37.20 to Seller A, GH₵18.80 to Seller B, GH₵10.00 to delivery, GH₵3.00 to the marketplace, GH₵1.00 in Core fees and GH₵5.00 refunded.
- The hosted payout endpoint rejected a GH₵10.00 simulated MoMo withdrawal during the destination’s normal 24-hour cooling period (`403 destination_cooling_off_active`). No payout was created and no balance was reserved. This confirms the guard on the public host, not terminal payout success. The isolated run above separately verified terminal simulated payout and replay.

## Public sandbox release verification: web routes and workflows (13 December 2026)

- **Availability:** HTTPS, liveness and readiness returned HTTP 200. Core, PostgreSQL and Redis reported healthy on the VPS. OpenAPI 3.1 returned 346 paths and 385 operations; that is an inventory, not a functional pass for all operations.
- **Route coverage:** All 24 advertised tools across Customer, Merchant, Restaurant and Developer returned HTTP 200 in Chrome. This is navigation coverage, not a claim that every feature on each route works. The public site launched all four tracks and accepted password-only signup and subsequent sign-in.
- **Customer and payments:** One-time GH₵100 test credit was not granted again on repeat. The wallet CSV downloaded with funded activity. In addition to the wallet, card and MoMo split results above, simulated GhQR produced a paid receipt on a mobile-width viewport. A bank-app scan was not tested.
- **Restaurant and merchant:** Prior hosted browser runs verified waiter-to-kitchen handoff, POS bill splitting and cash closeout. This pass exercised product creation and stock updating (7 to 10 units), quote conversion and GH₵15 cash invoice recording, customer loyalty purchase and redemption, draft payroll calculation, and accounting readback of the GH₵15 invoice. Invoice cash recording is bookkeeping, not checkout collection. No payroll disbursement was attempted.
- **Developer:** The browser created a publishable test key with collect scope. That exact key was revoked and rechecked through the API. The webhook manager and delivery-log panels loaded. External delivery and replay were not verified without a controlled HTTPS receiver.
- **Original test blocker, fixed in the release below:** Wallet-to-wallet Send Money did not work between default public sandbox accounts. With an exact sandbox-generated recipient number, the normal recipient lookup returned HTTP 400 `invalid_phone`; sandbox wallets use a synthetic prefix rejected by the regular Ghana number validator. Use sandbox-only recipient aliases or scoped fixtures; do not relax production phone validation.
- **Remaining or outside this release:** Hosted terminal MoMo payout awaits the standard destination cooling period. Dispute navigation was checked, not the dispute lifecycle. Airtime, bills, virtual cards, savings, lending, external live rails and physical POS peripherals were not tested. No live money, live customer records, or live provider credentials were used.


### Sandbox wallet recipient aliases

The sandbox wallet form uses authenticated `POST /v1/auth/sandbox/wallet-recipient` with `{"username":"other-tester"}` (an optional leading `@` is accepted). It returns the normal wallet lookup shape and a short-lived confirmation ID only for a verified sandbox recipient. Preview with `POST /v1/wallet/transfers/preview`, then confirm using `POST /v1/wallet/transfers/confirmed` and an `Idempotency-Key`. The payload for both steps is `{"confirmationId":"…","amount":100,"currency":"GHS"}`. Regular phone validation and external rails are unchanged.

**Verified on the public host:** Two newly registered sandbox users completed a GH₵1.00 transfer by username in Chrome. The sender had GH₵99.00 left and the recipient showed a completed incoming GH₵1.00 in their own browser. Existing public test accounts also completed the flow; replaying the same idempotency key did not debit or credit twice. Five sandbox integration tests passed. No live rail or production deployment was involved.
