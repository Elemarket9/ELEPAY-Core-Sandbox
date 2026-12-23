-- Audit 2026-12-20, finding RAIL-2: reconciling a revenue sweep stuck in rail mismatch (release back to revenue, or
-- book as settled) needed only one administrator. It is now a maker-checker request.
ALTER TABLE maker_checker_proposal DROP CONSTRAINT IF EXISTS maker_checker_proposal_action_type_check;
ALTER TABLE maker_checker_proposal ADD CONSTRAINT maker_checker_proposal_action_type_check
    CHECK (action_type IN (
        'LARGE_PAYOUT', 'ESCROW_RELEASE', 'FORCE_SETTLEMENT', 'DISPUTE_RESOLUTION', 'SETTLEMENT_RULE_CHANGE',
        'FEE_SCHEDULE_CHANGE', 'DESTINATION_OPS_VERIFY', 'KILL_SWITCH_CHANGE', 'VELOCITY_CEILING_CHANGE',
        'PHONE_CHANGE', 'CUSTODIAN_CONFIG', 'MODULE_ENABLE', 'MERCHANT_UNFREEZE', 'REVENUE_SWEEP',
        'OPERATING_ACCOUNT_REGISTER', 'KYC_TIER_CHANGE', 'PLATFORM_SETTING_CHANGE', 'PAYMENT_ROUTE_CHANGE',
        'FRAUD_MODEL_CHANGE', 'STAFF_ROLE_GRANT', 'SECURITY_KEY_RESET', 'REVENUE_SWEEP_RECONCILE'
    ));
