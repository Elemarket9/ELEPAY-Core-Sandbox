# ELEPAY Core Sandbox: browser test coverage

This checklist is for the hosted **Core** sandbox. It does not cover ELEPAY IPN or live funds. Opening a screen is not an end-to-end pass.

| Workflow | Browser entry | Current evidence / blocker |
|---|---|---|
| Tester identity and isolated workspace | Home → choose a track | Verified public signup and fresh-session password login without sending email or SMS, access to the seeded wallet and shop, and rejection of public tester access to Ops. |
| Customer wallet, statements, transfers | Customer → My wallet | Wallet and recent-activity UI load. Finish simulated top-up, transfer, and statement verification using isolated test balances before marking the workflow green. |
| Public checkout | Home → Open your demo checkout | The authenticated tester's merchant code resolves to the public form. An end-to-end simulated receipt and settlement still need verification. |
| Merchant links/QR, transaction list and refunds | Merchant → Collect, Transactions, Refunds | Web views exist. Verify creation, customer payment, refund state and resulting ledger entries on simulated rails. |
| Restaurant service | Restaurant → Waiter workspace, POS, Kitchen | Web POS and KDS exist. This branch adds the branch-scoped browser waiter workspace. Before claiming parity, verify two browser sessions: waiter sends and adds to the order, kitchen marks it ready, register records a cash tender and generates a receipt, waiter closes the table. |
| Merchant inventory, invoices, CRM, payroll and accounting | Merchant → Operations and Finance & Team | Web views exist. Check demo fixture dependencies and complete one representative write/read cycle each. |
| Merchant payouts, settlements, disputes | Merchant → Finance & Team | Pages exist. Enable only isolated synthetic rails and use sandbox destinations; verify complete lifecycles and reconcile balances. |
| Developer | Developer → API Keys, Webhooks, Delivery Logs, API Explorer | Portal renders for a demo shop. Verify issue/revoke scoped test keys, one real sandbox API call, webhook delivery to a controlled HTTPS receiver, and replay. |
| Operations and reconciliation | Restricted Ops portal | Must use separately provisioned operator accounts and existing checks. Browser coverage does not mean granting operations rights to public accounts. |
| Airtime/data, bills, virtual cards, savings | Wallet tabs | The present web tabs are informational placeholders, not executable flows. Implement against their real sandbox APIs or mark unavailable; never fabricate success. |
| Lending/credit, growth, and other dormant services | No complete public UI | Needs a separately scoped sandbox-only test surface and synthetic cases. Leave production controls unchanged. |
| USSD, physical tap and terminal peripherals, real printers | Browser simulation plus device tests | Browser can test the business rules using simulated transport and device events. Physical behavior requires the corresponding terminal, handset or printer. |

Public testers use dummy orders and non-deliverable identifiers only. Manual follow-up should record route, role, fixture, action, expected state and the observed final state.
