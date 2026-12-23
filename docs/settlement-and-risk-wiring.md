# Settlement and risk: what is wired, and what is not

This note records which settlement, reconciliation and risk services are live, and which stay unwired on purpose.

## Wired for finance staff

| Endpoint | Duty | What it does |
|---|---|---|
| `POST /v1/ops/bank-statements` | FINANCE | Upload a SWIFT MT940/MT942 statement from the settlement bank. The statement is refused if it is missing its reference, account, opening or closing balance, or if opening + credits − debits ≠ closing. Reversal marks are handled (`RC` subtracts, `RD` adds). A statement already uploaded (same content hash, or same bank, account, statement and sequence number) gets 409. |
| `GET /v1/ops/bank-statements` | VIEW_FINANCE | The 100 most recent statement batches. |
| `POST /v1/ops/ledger/snapshots` | FINANCE | Take a signed balance snapshot of a ledger account. |
| `GET /v1/ops/ledger/snapshots/{id}/verification` | VIEW_FINANCE | Rebuild the balance from journal entries and check it, and the signature, against the snapshot. |

Uploaded statements are stored as **evidence only** and stay `INGESTED`. The matching engines
(`ComprehensiveFinancialReconciliationService`, `TenWayClearingReconciliationEngine`) write to the ledger and
are not in launch scope. Matching remains the daily reconciliation job's work.

## Kept dormant on purpose

- **`SettlementNettingService`** is permanently excluded (in `DormantModules.CLASSES`). Under Bank of Ghana
  payment-service rules, merchant funds in custody are settled gross to each merchant. Netting one merchant's
  obligations against another's, or against platform fees in the trust account, would blur custody. Fees are
  collected as separate ledger legs.
- **`DisputeChargebackSettlementService`** duplicates the holds that `CheckoutDisputeService` already places on
  the ledger for live disputes. Turning both on would hold the same money twice.
- **Platform rolling reserve** (`RollingReserveScheduleService`). It works, behind the main-admin
  `rolling-reserves` switch, but it shares the merchant `reserved` bucket with payouts in flight, dispute holds
  and marketplace seller reserves. Before any real use it needs its own ledger bucket, a migration for the bucket
  constraint, and coverage in reconciliation. That is follow-up work.

## Reliability helpers that are not in the money path

`AdaptiveOverloadProtectionService`, `BackoffAndJitterRetry`, `DatabaseFailoverRecoveryService`,
`DistributedLockService`, `SynchronousReplicationAndFencingService`, `ScalingSignalService`,
`SloBurnRateAlertService`, `SuccessRateAnomalyDetector` and `rails/SafeFailoverRouter` are building blocks. They
are tested but are not wired into payment, payout or ledger flows. Automatic retry or failover of a money
movement to another rail risks paying twice when the first rail's outcome is unknown. Live flows instead use
idempotency keys, `PartnerCircuitBreaker`, and the unknown-outcome queue reviewed by staff. Wire any of these
only with an explicit design for unknown outcomes.

`TraceContextFilter` and `CellRoutingFilter` register themselves. `RealMoneyCheck` and `NonCustodialSafetyCheck`
run at start-up. Scans that list them as unused are wrong.
