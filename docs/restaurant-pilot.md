# ELEPAY restaurant pilot: from application to first shift

The pilot is for POS and kitchen software. Restaurant owners control their own
business, restaurant staff use their existing workspaces, and ELEPAY Ops handles
the queue. Existing merchants are not automatically put into the pilot.

| Who | Entry point | What they do |
| --- | --- | --- |
| Restaurant owner | `/restaurant-manager/apply` | Sign in or create an account, enter the business details, submit and check application status. |
| ELEPAY onboarding staff | `/ops/restaurant-pilot` | Copy the application link for the owner, review pending applications, and send the owner the setup link after approval. |
| Approved owner or restaurant admin | `/restaurant-manager` or the restaurant-specific setup link | Add the first branch and menu items, invite waiters, set up tables, pair the kitchen display, and configure the register. Use Today, Orders & receipts, and Closeout for daily operations. |
| Waiter, cashier, kitchen operator | Existing waiter workspace, POS register/app or paired kitchen display | Run the shift without accessing the owner's dashboard. |

## Team oversight

The owner or restaurant admin can use **Team** to check workspace accounts by
role and branch, outstanding waiter invitations, registered POS cashiers and
supervisors, and today's cashier shifts. Kitchen displays are managed by paired
device and are not an individual staff attendance record. A cashier badge is
separate from a merchant sign-in account; neither a badge number nor a PIN is
returned by the cashier roster. Staff registrations, waiter invites/revocation,
and kitchen device pairing still use their existing screens. This is not a
payroll, scheduling, cash-removal approval or bank-withdrawal feature.

## First test shift

1. Check a branch, a menu item, a table, a waiter, a kitchen station/display,
   and a terminal with an authenticated cashier.
2. Submit a test order as the waiter; confirm the expected kitchen display sees
   it and the kitchen can mark it ready.
3. Close the same order at the register; check the amount and receipt. In an
   isolated rehearsal use synthetic cash or a test external-payment reference.
4. Verify the POS shift close and owner’s day totals. Have the onboarding
   officer record the first shift check and its note in the pilot queue under
   Approved. This is an audited staff attestation, not an automatic audit of
   the order or of funds.

## Boundaries

- Pilot intake creates a pending merchant with the applicant as owner, reuses
  the existing screening and independent Ops approval, and does not grant
  staff memberships or bypass existing authorization. The application
  endpoint `POST /v1/merchants/restaurant-pilot` requires an idempotency key.
- A newly submitted pilot merchant starts non-custodial. Approval does not
  change the payment mode or grant payout access. Use cash or the restaurant’s
  own payment arrangements; ELEPAY does not collect or hold pilot funds.
- The setup link is navigation, not a credential. The account must already
  have owner/admin membership for that restaurant and the merchant must be
  approved before the workspace opens. The existing service and branch
  checks still apply to every workflow.
