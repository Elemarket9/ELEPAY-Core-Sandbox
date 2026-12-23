# Merchant lending: how it is wired

Lending is off in three independent ways until ELEPAY holds the right licence:
1. the main-admin `lending` switch (and `credit` for underwriting);
2. `lending_config.live_lending_enabled`, which has no API and can only be changed in the database;
3. the loan funding account `system:lending_funding:GHS`, which can't go negative, so it must be prefunded
   with lending capital that is not customer money.

## Journey

| Step | Who | Endpoint |
|---|---|---|
| See products | merchant staff with finance view | `GET /v1/lending/merchants/{id}/loan-products` |
| Apply | business **owner** only, one pending application at a time | `POST …/loan-applications` |
| Underwrite from the merchant's own ELEPAY settlements (up to 90 days) | RISK | `POST /v1/ops/credit/merchants/{id}/underwriting` |
| Approve with verified evidence; the contract is created | RISK | `POST /v1/ops/lending/applications/{id}/approval` |
| Decline with a reason | RISK | `POST …/applications/{id}/decline` |
| Read the terms and schedule, with their SHA-256 | merchant | `GET /v1/lending/merchants/{id}/loans/{contractId}` |
| Accept exactly those terms, which also authorises repayment from sales | business **owner** | `POST …/loans/{contractId}/acceptance` |
| Disburse | FINANCE, **not** the approver, only after acceptance | `POST /v1/ops/lending/contracts/{id}/disbursement` |
| Collect a share of a verified settlement | FINANCE | `POST …/contracts/{id}/repayment-sweeps` |
| Create products | main administrator | `POST /v1/ops/lending/products` |

Applying never approves a loan: the scorecard result always becomes `REVIEW_REQUIRED`. Only products with a sales
sweep are offered, because the sweep is the only repayment method. The seeded working-capital and factoring
products have none.

## Before the first live loan

- **Automatic sweeping.** Repayment is collected when finance runs a sweep against a settlement. It must run
  automatically on every settlement before loans go live.
- **Borrower disclosures.** Under Ghana's Borrowers and Lenders Act, 2020, check the wording and the total-cost
  disclosure on the terms screen with counsel.
- **Unused one-step originate-and-disburse.** `LoanOriginationEngine` is dormant: it creates a contract and
  disburses in one step, so the borrower could never accept first.
- **Consumer credit.** Overdraft, earned-wage access and consumer loans are not wired. They need
  consumer-credit protections and an affordability policy first.
