# ELEPAY Core public sandbox: web developer guide

**Start at [elepay.elevoratrading.com](https://elepay.elevoratrading.com/).** This is ELEPAY Core, not ELEPAY IPN. No app, email, SMS, or OTP is required for a sandbox tester. Use fictional accounts and orders. **Do not enter real cards, CVVs, MoMo numbers, identities, or customer records.** Nothing here transfers real money.

## Quick checkout test

1. Create two different sandbox accounts: a merchant and a buyer. Use separate browser profiles or windows with distinct browser sessions. Each test signup creates its own Demo Shop, wallet, demo branch, table, menu and kitchen station.
2. In the merchant session, open [Collect](https://elepay.elevoratrading.com/merchant?view=Collect). Enter an amount such as GH₵2.50, create a payment link, and copy the public HTTPS URL. Use a fresh link for each fixture.
3. Open the link with the buyer. It must show the same amount and Demo Shop. For Wallet only, sign into the buyer session, open [Wallet](https://elepay.elevoratrading.com/app), and click **Add GH₵100 test credit** once. Requesting it again will not mint another credit.
4. Choose a method below. An initiated or processing payment is not a success. Look for the final receipt or check the checkout status endpoint.
5. In merchant [Transactions](https://elepay.elevoratrading.com/merchant?view=Transactions), find the same payment reference. For a wallet refund, click **Refund** on that sale, enter the amount and reason, and verify the completed refund in both merchant Transactions and buyer wallet activity.

### Send test credit between wallets

Create two sandbox accounts. Fund the sender once, then open **Wallet → Send Money → ELEPAY wallet**. Enter the other tester's sandbox username (with or without `@`), check the recipient, review the transfer and confirm. Check the debit and credit from separate sessions. The username option is only for sandbox wallet-to-wallet transfers; it is not a MoMo or bank destination.

### Payment fixtures

| Browser method | Fixture | What to verify |
| --- | --- | --- |
| ELEPAY Wallet | GH₵100 one-time test credit in the buyer wallet | Paid receipt, buyer balance reduced by the amount; a full wallet refund restores it. A new, unfunded wallet must be declined. |
| Card | Select **Approve test card ending 4242** on the hosted test page (fixture identifier `4242 4242 4242 4242`) | The authorization page returns to checkout with a paid receipt. |
| Card decline | Select **Decline test card ending 0002** (fixture identifier `4000 0000 0000 0002`) | Returns to checkout without a receipt. Status shows an open checkout and a failed attempt; use a new attempt for a retry. |
| Mobile money | Choose MTN MoMo, use **`0240000000`** | Begins processing, then receives a paid receipt from the simulated rail. No USSD, real prompt, or MoMo PIN. |
| Mobile money decline | Choose MTN MoMo, use **`0240000001`** | Attempt fails and checkout stays unpaid. |
| GhQR | Choose **GhQR** | The sandbox simulator can confirm the charge and generate a receipt. This does not verify scanning or paying from a bank app. |

The hosted card page has fixed buttons, not a card-number field. Never type these fixtures into a live provider page. The MoMo result can take longer than the initial response: wait for the receipt, use **Check Status Now**, or reopen the same link to inspect the existing attempt. Don't create another charge just because confirmation takes time.

## API and browser integration

Start with the [sandbox API specification](sandbox-api-specification.md) for request/response fields, allocation payloads, split bill endpoints, and retry and settlement rules.

- [Interactive API Explorer](https://elepay.elevoratrading.com/developer?view=API%20Explorer), [OpenAPI](https://elepay.elevoratrading.com/v3/api-docs), [merchant endpoints](merchant-api.md), [wallet endpoints](wallet-api.md).
- Use **Developer → API Keys → Test / Sandbox**. Give keys only the scopes they need. Keep secret and signing keys on your backend, never in frontend JavaScript. For a direct browser journey, redirect to the hosted checkout instead of sending a merchant secret to the client.
- Amounts in API bodies are integer pesewas: GH₵2.50 is `250`. Use an `Idempotency-Key` per intended operation; repeat it with the same request only for a retry, never to start a different payment.
- For a public sandbox demo (no merchant key), create a checkout for your own six-digit Demo Shop code:

```bash
BASE=https://elepay.elevoratrading.com
SHOP_CODE=YOUR_DEMO_SHOP_CODE
curl -fsS -X POST "$BASE/v1/public/merchant-codes/$SHOP_CODE/checkouts" \
  -H 'Content-Type: application/json' -d '{"amount":250}'
# Open the returned payUrl in a browser.
# Use the reference from the response to check, not initiate, payment:
curl -fsS "$BASE/v1/public/checkouts/YOUR_CHECKOUT_REFERENCE/status"
```

- For server-driven integrations, use your merchant's authenticated checkout endpoint from the merchant API reference. Use the hosted `payUrl` for approval and check `GET /v1/public/checkouts/{reference}/status` before showing a paid state. On a failed rail attempt, the checkout can be open while `railStatus` is `failed`.
- Webhook testing needs your own reachable HTTPS receiver and scoped sandbox credentials. Register it in **Developer → Webhooks**, send a test event, then inspect **Delivery Logs & Replay**. Validate signatures, deduplicate event IDs and keep secrets out of logs. Local/private endpoints are not accepted by the hosted sandbox.

## Test a restaurant order in separate browser sessions

1. The demo owner opens [Waiter workspace](https://elepay.elevoratrading.com/merchant/waiter), chooses Demo branch and assigns a different tester's username. The waiter opens their assigned **waiter** workspace, selects Demo 1, adds a menu item and sends the ticket.
2. The owner opens [Kitchen](https://elepay.elevoratrading.com/kitchen), selects **Kitchen** and starts the display. Match the table/item and note; mark the ticket **Start → Ready**. The waiter should see Ready, mark Served, and request the bill.
3. In [POS Register](https://elepay.elevoratrading.com/merchant?view=POS%20Register), register and pair a demo terminal **in the same branch**, register or authenticate a dummy cashier, and open a shift. Choose **Dine-In → Demo 1 → Load existing table bill**. Do not create a second cart for the same table. Record exact dummy cash, verify the receipt has the original order reference, then have the waiter choose **Close paid table**.
4. Close the shift with opening float plus cash collected and verify GH₵0.00 discrepancy. Use **Orders & Receipts** and **End of Day** for readback. A closed test table may need marking Available in the floor plan before repeating. On a shared browser, each staff account selects its own kitchen station on first use.

## Scope and reporting

- Operations requires separate authorization. Sandbox access does not grant it.
- No live card networks, MoMo providers, national QR scanning, bank payouts, or real settlement are certified by these tests. Finance screens opening is not a completed settlement, payout, or dispute. Airtime, bill payment, virtual card issuance, savings, lending, and physical peripherals are outside this browser release.
- Report route, checkout/order reference, date and time (UTC), amount, fixture, expected result, observed result and request status. Remove credentials, names, identifiers, and webhook secrets from screenshots or logs. For a browser that looks stale after a release, reload once and sign back in if needed.
