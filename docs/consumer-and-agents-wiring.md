# Consumer and agents: what is wired, and what is not

All of these sit behind main-admin module switches (see `docs/staff-roles.md`), which are off in production
until the main administrator turns them on.

## Wired

| Endpoint | Who | Switch |
|---|---|---|
| `GET/POST /v1/savings-goals` | the customer | `growth` + `consumer-wallet` |
| `POST /v1/savings-goals/{id}/deposits` · `/withdrawals` · `/closure` | the customer, with an `Idempotency-Key` | same |
| `GET /v1/bills/catalog/providers` · `/providers/{code}/products` | any signed-in user | `bill-payments` |
| `POST/GET /v1/ops/agents` | ONBOARD to register; ONBOARD, RISK or VIEW_RISK to list | `agent-banking` |
| `POST /v1/ops/agents/{id}/approval` | ONBOARD, and not the person who registered the agent | same |
| `POST /v1/ops/agents/{id}/suspension` | RISK, with a reason | same |

Savings goals move money between the customer's own `available` and `reserved` ledger buckets. The money stays
theirs and counts toward their holding limit. The ledger refuses a deposit the wallet can't cover. A withdrawal
can't exceed what the goal holds, and closing a goal returns everything.

## Fixed while wiring

- Savings goals had no way to take money out, took the customer's balance from the caller, and posted a deposit
  again on every retry.
- New agents were made `ACTIVE` on registration, skipping verification. They now start `PENDING_VERIFICATION`
  and need a second person to approve. Staff never see or set an agent's PIN.
- The bulk airtime engine debited the wallet and marked every item delivered without calling a carrier. It now
  refuses (503 `airtime_provider_not_connected`) unless a carrier is connected for every network in the batch.

## Not wired, and why

- **Buying airtime and paying bills.** No carrier or biller connection exists yet; the clients are placeholders.
  Keep `bill-payments` off in production until one is connected and confirms delivery.
- **Spending categories.** Nothing categorises transactions yet, so the feature would always be empty.
- **Round-up savings.** Nothing calls the sweep on payments yet. Goals are created without exposing round-ups.
- **Agent cash-in, cash-out and commission payouts.** There is no live agent transaction flow, so nothing
  accrues commission. The payout job stays unwired.
- **Card controls.** No cards are issued yet, so there is nothing to control.
