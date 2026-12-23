# ELEPAY USSD

Basic-phone menu: balance, send money with recipient name confirmation, and pay a merchant by code.

```
ELEPAY
1. Balance        -> PIN -> available balance
2. Send money     -> number -> "Send to <verified name> (+233…)" -> amount -> fee/total -> PIN -> receipt
3. Pay merchant   -> 6-digit code -> merchant name -> amount -> fee/total -> PIN -> receipt
0. Exit
```

- The caller is the MSISDN that the verified gateway supplies. The wallet must be active and have a USSD PIN, which customers set in the app or web wallet (`PUT /v1/wallet/ussd-pin`, 4–6 digits, not repeated or sequential). PINs are stored as bcrypt hashes. Three wrong PINs in a row lock USSD for 30 minutes and are audited.
- Sending uses the same lookup, rate limits and single-use confirmation as the apps. The registered name is shown before the PIN is asked.
- Each session run gets its own random id, and idempotency keys derive from that. A repeated gateway request cannot send or pay twice, and a gateway that reuses session ids later cannot be answered with an old receipt. Repeating the same payment under the same session id within the 5-minute idle window still counts as a replay, unless the gateway sent `end` first.
- If the reply to the final money step is lost, repeating that step returns the same receipt. Only the receipt text is kept, for the idle window; balances are never kept. Sessions expire after 5 idle minutes.
- Paying a merchant obeys the Ops checkout switch, and is refused if the total changed after it was shown.
- Every menu fits one 182-character screen: names are cut to one short line, and lists over four entries continue under `98. More`.
- Gateway protocol `generic`: `POST /v1/ussd/generic` with JSON `sessionId`, `msisdn`, `input` and `type` (`start`, `continue` or `end`), signed with `X-Ussd-Timestamp`, `X-Ussd-Nonce` and `X-Ussd-Signature` over the timestamp, nonce and exact body, using the configured `ELEPAY_USSD_GENERIC_SECRET`. The response is `{ "message", "end" }`. The endpoint returns 503 until a secret is configured.

No mobile network operator or USSD aggregator connection is configured yet. A short code and a network-specific gateway adapter are required before customers can dial ELEPAY. All tests use the generic protocol directly.

## Merchant bill Dial to Pay

Use one approved ELEPAY shortcode, with the existing six-digit ELEPAY merchant codes as app-level extensions. No separate carrier shortcode is assigned to each business. Till display uses the root dial code until carrier provisioning confirms the direct-extension format. The signed gateway can pass the digits it received as the optional `extension` field on a start event; using the root menu prompts for the extension instead.

1. On an eligible whole bill, the cashier selects **Dial to pay**. Core opens or reuses the normal POS checkout and gives it one numeric bill code.
2. The caller enters the merchant and bill codes, reviews the merchant, total and fee, and selects a configured mobile money network. They request approval on the phone number used to dial. The USSD menu never asks for a MoMo PIN and no ELEPAY wallet is required.
3. Core uses the existing MoMo checkout attempt, verified rail result and POS confirmation. Opening the bill again reports pending or paid instead of taking a second payment. A disconnected till must reconnect to see the confirmed result.

The merchant callback uses `POST /v1/ussd/merchant-bills` and the existing signed JSON envelope with a **separate secret** from the legacy wallet callback. Set `ELEPAY_USSD_MERCHANT_BILLS_ENABLED`, `ELEPAY_USSD_MERCHANT_SHORT_CODE` and `ELEPAY_USSD_MERCHANT_GATEWAY_SECRET` only after provisioning. Core's USSD module and Ops switches for USSD, POS, ELEPAY tenders, checkout, and MoMo collection must allow initiation. The consumer wallet switch is independent.

Current pilot scope: whole existing POS bills, no customer-entered amount, no split-bill USSD, no receipt-printer changes, and no carrier-specific adapter in this patch. Do not print a public dial format until approved by the NCA and verified on enabled networks.

## Completing the flow (till, printed bill, split bills, direct dial)

- **Till (web and the native restaurant POS):** *Dial to pay* shows the dial code, merchant number and bill code, grouped in fours, and the time the bill stays payable. The till polls the checkout and closes the sale when the payment confirms. Cancelling releases the code.
- **Printed table bill:** in the bill preview, staff can choose *Add a pay-by-phone code*, and the code prints on the bill. Adding items afterwards is refused until the open code is cancelled, so a printed code can't pay for an out-of-date total.
- **Split bills:** each share has its own code (`POST /v1/pos/orders/{id}/digital-checkout/ussd?splitKey=…`). A guest pays only their share; the other shares stay open.
- **Payable window:** issuing a code keeps the bill payable for `checkout.ussd_bill_expiry_minutes` (Ops setting, default 120, 5–1440). A code whose checkout already lapsed is replaced, not reused.
- **Direct dial:** the gateway may pass the codes in the start event's `extension` field or `input`, as `*short*merchant*bill#` or `merchant*bill`, and the caller goes straight to the bill review. Tills show the direct string only when `ELEPAY_USSD_MERCHANT_DIRECT_DIAL_VERIFIED=true`, after every enabled carrier has passed it through in testing.
